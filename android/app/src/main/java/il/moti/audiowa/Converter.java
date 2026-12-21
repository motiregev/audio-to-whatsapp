package il.moti.audiowa;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Converts any audio Android can decode (Ogg/Opus, Ogg/Vorbis, MP3, WAV, AMR, M4A...)
 * into mono AAC .m4a files that WhatsApp sends as audio, each under the 16 MB limit.
 * Bitrate is chosen from the duration so the file is as good as possible while still fitting;
 * very long recordings are split into parts.
 */
public class Converter {

    /** WhatsApp limit is 16 MB; aim lower to leave room for container overhead. */
    static final long TARGET_BYTES = 15L * 1024 * 1024;
    /** Hard safety limit: if a part ever reaches this size we close it and start a new one. */
    static final long HARD_LIMIT_BYTES = (long) (15.6 * 1024 * 1024);
    static final int MAX_BITRATE = 64000;
    /** Lowest bitrate for one file (speech stays fully intelligible); longer recordings are split. */
    static final int MIN_BITRATE = 16000;
    /** Below this bitrate HE-AAC (much better than plain AAC at low rates) is used. */
    static final int HE_AAC_BELOW = 24000;

    public interface Listener {
        void onProgress(float fraction);
    }

    public static class Result {
        public final List<File> files = new ArrayList<>();
        public int bitrate;
        public long durationMs;
        /** What kind of file the source was, e.g. "Ogg/Opus" or "MP3". */
        public String format = "";
        /** Length of the result (shorter than the original when pauses were shortened). */
        public long outputMs;
        /** True when the file was already fine for WhatsApp and was sent as it is. */
        public boolean copied;
    }

    private final Context ctx;
    private final boolean boost, shortenPauses;
    /** Very long recordings: one file (sent as a WhatsApp document) instead of splitting into parts. */
    private boolean oneFile;

    public Converter oneFile(boolean on) {
        oneFile = on;
        return this;
    }
    private volatile boolean cancelled;

    public Converter(Context ctx, boolean boost, boolean shortenPauses) {
        this.ctx = ctx;
        this.boost = boost;
        this.shortenPauses = shortenPauses;
    }

    public void cancel() {
        cancelled = true;
    }

    /**
     * Detects the file type by itself. Ogg/Opus (what most recording apps make) is decoded inside
     * the app, which is much faster; every other format Android knows (MP3, M4A/AAC, WAV, AMR,
     * FLAC, Ogg/Vorbis, the sound of a video...) goes through Android's own decoder.
     */
    public Result convert(Uri src, File outDir, String baseName, Listener listener) throws Exception {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND);
        if (!boost && !shortenPauses) {
            Result asIs = copyIfAlreadyFine(src, outDir, baseName);
            if (asIs != null) return asIs;
        }
        OggOpusReader opus = null;
        try {
            opus = OggOpusReader.open(ctx.getContentResolver().openInputStream(src));
        } catch (Exception ignored) {
        }
        if (opus != null) {
            try {
                return convertOpus(opus, src, outDir, baseName, listener);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                // Something in the fast path failed: do it again with Android's decoder.
            } finally {
                opus.close();
            }
        }
        return convertWithMediaCodec(src, outDir, baseName, listener);
    }

    /**
     * If the file is already MP3 or M4A (audio only) and under the WhatsApp limit, there is nothing
     * to convert: it is copied as it is, which takes a moment.
     */
    private Result copyIfAlreadyFine(Uri src, File outDir, String baseName) {
        try {
            long size = -1;
            try (android.content.res.AssetFileDescriptor fd = ctx.getContentResolver().openAssetFileDescriptor(src, "r")) {
                if (fd != null) size = fd.getLength();
            } catch (Exception ignored) { }
            if (size <= 0 || size > TARGET_BYTES) return null;
            byte[] head = new byte[12];
            try (java.io.InputStream in = ctx.getContentResolver().openInputStream(src)) {
                int got = 0, r;
                while (got < 12 && (r = in.read(head, got, 12 - got)) > 0) got += r;
                if (got < 12) return null;
            }
            boolean mp3 = (head[0] == 'I' && head[1] == 'D' && head[2] == '3')
                    || ((head[0] & 0xff) == 0xff && (head[1] & 0xe0) == 0xe0);
            boolean mp4 = head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p';
            if (!mp3 && !mp4) return null;
            // Make sure Android sees exactly one track and it is MP3 / AAC audio (not a video).
            MediaExtractor ex = new MediaExtractor();
            String mime;
            long durationUs;
            try {
                ex.setDataSource(ctx, src, null);
                if (ex.getTrackCount() != 1) return null;
                MediaFormat f = ex.getTrackFormat(0);
                mime = f.getString(MediaFormat.KEY_MIME);
                durationUs = f.containsKey(MediaFormat.KEY_DURATION) ? f.getLong(MediaFormat.KEY_DURATION) : 0;
            } finally {
                ex.release();
            }
            if (mp3 && !"audio/mpeg".equals(mime)) return null;
            if (mp4 && !"audio/mp4a-latm".equals(mime)) return null;
            File dest = new File(outDir, baseName + (mp3 ? ".mp3" : ".m4a"));
            try (java.io.InputStream in = ctx.getContentResolver().openInputStream(src);
                 java.io.OutputStream out = new java.io.FileOutputStream(dest)) {
                byte[] buf = new byte[1 << 16];
                int r;
                while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
            }
            Result res = new Result();
            res.files.add(dest);
            res.copied = true;
            res.format = mp3 ? "MP3" : "AAC/M4A";
            res.durationMs = durationUs / 1000;
            res.outputMs = res.durationMs;
            res.bitrate = durationUs > 0 ? (int) (dest.length() * 8 * 1000000L / durationUs) : 0;
            return res;
        } catch (Exception e) {
            return null;
        }
    }

    /** How the output is made: bitrate, sample rate, AAC type and how many parts. */
    static class Plan {
        int parts = 1, bitrate, outRate;
        boolean heAac;
        long partSamples;
    }

    /** Bitrate for a recording too long to fit 16 MB, when it is kept as one file (sent as a document). */
    static final int ONE_FILE_BITRATE = 24000;

    Plan plan(long durationUs, boolean opusRates) {
        double durSec = durationUs / 1e6;
        Plan p = new Plan();
        int bitrate = (int) (TARGET_BYTES * 8 / durSec * 0.95);
        if (bitrate < MIN_BITRATE && oneFile) {
            bitrate = ONE_FILE_BITRATE; // bigger than 16 MB: WhatsApp gets it as a document
        } else if (bitrate < MIN_BITRATE) {
            p.parts = (int) Math.ceil(durSec * MIN_BITRATE / (TARGET_BYTES * 8 * 0.95));
            bitrate = (int) (TARGET_BYTES * 8 / (durSec / p.parts) * 0.95);
        }
        p.bitrate = Math.min(bitrate, MAX_BITRATE);
        // Opus decodes straight to 48/24 kHz, so those rates need no resampling.
        if (opusRates) p.outRate = p.bitrate >= 48000 ? 48000 : 24000;
        else p.outRate = p.bitrate >= 48000 ? 44100 : 22050;
        p.heAac = p.bitrate < HE_AAC_BELOW;
        p.partSamples = p.parts == 1 ? Long.MAX_VALUE : (long) Math.ceil(durSec / p.parts * p.outRate);
        return p;
    }

    private long probeDuration(Uri src) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(ctx, src, null);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/") && f.containsKey(MediaFormat.KEY_DURATION)) {
                    long d = f.getLong(MediaFormat.KEY_DURATION);
                    if (d > 0) return d;
                }
            }
        } catch (Exception ignored) {
        } finally {
            ex.release();
        }
        long d = durationFromRetriever(src) * 1000L;
        return d > 0 ? d : 3L * 3600 * 1000000; // unknown: assume long; the size guard splits if needed
    }

    /** Fast path: Ogg/Opus decoded in the app with the Concentus decoder (no round trips to Android's media service). */
    private Result convertOpus(OggOpusReader r, Uri src, File outDir, String baseName, Listener listener) throws Exception {
        long durationUs = probeDuration(src);
        Plan p = plan(durationUs, true);
        Result result = new Result();
        result.bitrate = p.bitrate;
        result.durationMs = durationUs / 1000;
        result.format = "Ogg/Opus";

        org.concentus.OpusDecoder dec = new org.concentus.OpusDecoder(p.outRate, r.channels);
        PartSink sink = new PartSink(outDir, baseName, p.parts, p.partSamples, p.outRate, p.bitrate, p.heAac, result.files, !oneFile);
        Enhancer en = new Enhancer(p.outRate, boost, shortenPauses, sink::write);
        short[] pcm = new short[5760 * r.channels];
        short[] mono = new short[5760];
        int skip = (int) ((long) r.preSkip * p.outRate / 48000);
        float gain = r.gainQ8 == 0 ? 1f : (float) Math.pow(10, r.gainQ8 / (20.0 * 256));
        double total48 = durationUs / 1e6 * 48000;
        float lastProgress = -1;
        int good = 0, bad = 0;
        long decoded = 0;
        try {
            int n;
            while ((n = r.nextPacket()) >= 0) {
                if (cancelled) throw new InterruptedException("בוטל");
                if (n == 0) continue;
                int s;
                try {
                    s = dec.decode(r.packet, 0, n, pcm, 0, 5760, false);
                    good++;
                } catch (Exception e) {
                    if (++bad > 50 && bad > good) throw new java.io.IOException("opus decode failed");
                    continue; // one damaged packet: skip it
                }
                int k = 0;
                for (int i = 0; i < s; i++) {
                    int v = r.channels == 2 ? (pcm[2 * i] + pcm[2 * i + 1]) / 2 : pcm[i];
                    if (gain != 1f) v = Math.max(-32768, Math.min(32767, (int) (v * gain)));
                    mono[k++] = (short) v;
                }
                int start = Math.min(skip, k);
                skip -= start;
                if (k - start > 0) {
                    if (start > 0) System.arraycopy(mono, start, mono, 0, k - start);
                    en.write(mono, k - start);
                    decoded += k - start;
                }
                float prog = (float) Math.min(0.99, r.granule / total48);
                if (listener != null && prog - lastProgress >= 0.005f) {
                    lastProgress = prog;
                    listener.onProgress(prog);
                }
            }
            if (decoded == 0) throw new java.io.IOException("no audio decoded");
            en.finish();
            sink.finish();
        } catch (Exception e) {
            sink.abort();
            throw e;
        }
        result.outputMs = en.written() * 1000L / p.outRate;
        if (listener != null) listener.onProgress(1f);
        return result;
    }

    /** Any other format: Android's MediaExtractor + MediaCodec decoder. */
    private Result convertWithMediaCodec(Uri src, File outDir, String baseName, Listener listener) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        ex.setDataSource(ctx, src, null);
        int track = -1;
        MediaFormat inFmt = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String m = f.getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith("audio/")) {
                track = i;
                inFmt = f;
                break;
            }
        }
        if (track < 0) {
            ex.release();
            throw new Exception("לא נמצא שמע בקובץ");
        }
        ex.selectTrack(track);

        long durationUs = inFmt.containsKey(MediaFormat.KEY_DURATION) ? inFmt.getLong(MediaFormat.KEY_DURATION) : 0;
        if (durationUs <= 0) durationUs = durationFromRetriever(src) * 1000L;
        if (durationUs <= 0) durationUs = 3L * 3600 * 1000000; // unknown: assume long; the size guard splits if needed

        Plan plan = plan(durationUs, false);
        int parts = plan.parts, bitrate = plan.bitrate, outRate = plan.outRate;
        boolean heAac = plan.heAac;
        long partSamples = plan.partSamples;

        Result result = new Result();
        result.bitrate = bitrate;
        result.durationMs = durationUs / 1000;

        String mime = inFmt.getString(MediaFormat.KEY_MIME);
        result.format = formatName(mime);
        MediaCodec dec = MediaCodec.createDecoderByType(mime);
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND);
        MediaFormat fastFmt = new MediaFormat(inFmt);
        fastFmt.setInteger(MediaFormat.KEY_PRIORITY, 1);              // not real-time: run as fast as possible
        fastFmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
        try {
            dec.configure(fastFmt, null, null, 0);
        } catch (Exception e) {
            dec.release();
            dec = MediaCodec.createDecoderByType(mime);
            dec.configure(inFmt, null, null, 0);
        }
        dec.start();

        int inRate = inFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
        int channels = inFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
        int pcmEncoding = AudioFormat.ENCODING_PCM_16BIT;
        Resampler rs = new Resampler(inRate, outRate);
        PartSink sink = new PartSink(outDir, baseName, parts, partSamples, outRate, bitrate, heAac, result.files, !oneFile);
        Enhancer en = new Enhancer(outRate, boost, shortenPauses, sink::write);

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inEos = false, outEos = false;
        short[] mono = new short[0];
        float lastProgress = -1;
        try {
            while (!outEos) {
                if (cancelled) throw new InterruptedException("בוטל");
                // Feed every free input buffer without waiting, then drain every ready output.
                // (Waiting on each buffer made long recordings very slow.)
                boolean moved = false;
                while (!inEos) {
                    int i = dec.dequeueInputBuffer(0);
                    if (i < 0) break;
                    moved = true;
                    {
                        ByteBuffer b = dec.getInputBuffer(i);
                        int size = ex.readSampleData(b, 0);
                        if (size < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inEos = true;
                        } else {
                            long t = ex.getSampleTime();
                            dec.queueInputBuffer(i, 0, size, Math.max(0, t), 0);
                            float p = Math.min(0.99f, (float) (t / (double) durationUs));
                            if (listener != null && p - lastProgress >= 0.005f) {
                                lastProgress = p;
                                listener.onProgress(p);
                            }
                            ex.advance();
                        }
                    }
                }
                while (!outEos) {
                int o = dec.dequeueOutputBuffer(info, moved ? 0 : 5000);
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                moved = true;
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    rs = new Resampler(inRate, outRate);
                } else if (o >= 0) {
                    if (info.size > 0) {
                        ByteBuffer ob = dec.getOutputBuffer(o);
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        ob.order(ByteOrder.nativeOrder());
                        int frames;
                        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                            FloatBuffer fb = ob.slice().order(ByteOrder.nativeOrder()).asFloatBuffer();
                            frames = fb.remaining() / channels;
                            if (mono.length < frames) mono = new short[frames];
                            for (int f = 0; f < frames; f++) {
                                float s = 0;
                                for (int c = 0; c < channels; c++) s += fb.get();
                                s /= channels;
                                int v = (int) (s * 32767f);
                                mono[f] = (short) Math.max(-32768, Math.min(32767, v));
                            }
                        } else {
                            ShortBuffer sb = ob.slice().order(ByteOrder.nativeOrder()).asShortBuffer();
                            frames = sb.remaining() / channels;
                            if (mono.length < frames) mono = new short[frames];
                            for (int f = 0; f < frames; f++) {
                                int s = 0;
                                for (int c = 0; c < channels; c++) s += sb.get();
                                mono[f] = (short) (s / channels);
                            }
                        }
                        short[] out = rs.process(mono, frames);
                        en.write(out, rs.outCount);
                    }
                    dec.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true;
                }
                }
            }
            en.finish();
            sink.finish();
        } catch (Exception e) {
            sink.abort();
            throw e;
        } finally {
            try { dec.stop(); } catch (Exception ignored) { }
            dec.release();
            ex.release();
        }
        result.outputMs = en.written() * 1000L / outRate;
        if (listener != null) listener.onProgress(1f);
        return result;
    }

    static String formatName(String mime) {
        if (mime == null) return "";
        switch (mime) {
            case "audio/mpeg": return "MP3";
            case "audio/mp4a-latm": return "AAC/M4A";
            case "audio/opus": return "Opus";
            case "audio/vorbis": return "Ogg/Vorbis";
            case "audio/raw": return "WAV";
            case "audio/flac": return "FLAC";
            case "audio/3gpp": return "AMR";
            case "audio/amr-wb": return "AMR-WB";
            case "audio/ac3": return "AC3";
            default: return mime.replace("audio/", "").toUpperCase(java.util.Locale.US);
        }
    }

    private long durationFromRetriever(Uri src) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(ctx, src);
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : Long.parseLong(d);
        } catch (Exception e) {
            return 0;
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    /** Linear-interpolation resampler for a mono 16-bit stream, keeping state between chunks. */
    static class Resampler {
        final int inRate, outRate;
        final double step;
        double pos = 0;
        short prev = 0;
        short[] buf = new short[0];
        int outCount;

        Resampler(int inRate, int outRate) {
            this.inRate = inRate;
            this.outRate = outRate;
            this.step = inRate / (double) outRate;
        }

        short[] process(short[] in, int n) {
            if (inRate == outRate) {
                outCount = n;
                return in;
            }
            int need = (int) ((n + 2) / step) + 2;
            if (buf.length < need) buf = new short[need];
            int k = 0;
            while (pos < n - 1) {
                int i = (int) Math.floor(pos);
                double frac = pos - i;
                int a = i < 0 ? prev : in[i];
                int b = in[i + 1];
                buf[k++] = (short) Math.round(a + (b - a) * frac);
                pos += step;
            }
            if (n > 0) {
                pos -= n;
                prev = in[n - 1];
            }
            outCount = k;
            return buf;
        }
    }

    /** Writes PCM into one or more AAC .m4a files. */
    static class PartSink {
        final File dir;
        final String base;
        final int parts;
        final long partSamples;
        final int rate, bitrate;
        final boolean heAac;
        final boolean sizeGuard;
        final List<File> files;
        AacWriter cur;
        int index = 0;

        PartSink(File dir, String base, int parts, long partSamples, int rate, int bitrate, boolean heAac, List<File> files, boolean sizeGuard) {
            this.sizeGuard = sizeGuard;
            this.heAac = heAac;
            this.dir = dir;
            this.base = base;
            this.parts = parts;
            this.partSamples = partSamples;
            this.rate = rate;
            this.bitrate = bitrate;
            this.files = files;
        }

        /**
         * Decoding and encoding run at the same time on two threads: this thread collects the decoder's
         * small chunks into big blocks and hands them over a queue to the encoder thread.
         */
        private static final short[] END = new short[0];
        private final java.util.concurrent.ArrayBlockingQueue<short[]> queue = new java.util.concurrent.ArrayBlockingQueue<>(24);
        private final java.util.concurrent.ArrayBlockingQueue<short[]> free = new java.util.concurrent.ArrayBlockingQueue<>(32);
        private volatile Exception encError;
        private volatile boolean stop;
        private Thread encThread;
        short[] pending = new short[16384];
        int pendingN = 0;

        private void startEncoder() {
            encThread = new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND);
                try {
                    while (true) {
                        short[] b = queue.take();
                        if (b == END) break;
                        if (!stop) writeNow(b, b.length == 16384 ? 16384 : b.length);
                        if (b.length == 16384) free.offer(b);
                    }
                    if (cur != null) {
                        cur.finish();
                        cur = null;
                    }
                } catch (Exception e) {
                    encError = e;
                    stop = true;
                    queue.clear();
                }
            }, "aac-encoder");
            encThread.start();
        }

        void write(short[] pcm, int n) throws Exception {
            if (encError != null) throw encError;
            int off = 0;
            while (n > 0) {
                int cnt = Math.min(n, pending.length - pendingN);
                System.arraycopy(pcm, off, pending, pendingN, cnt);
                pendingN += cnt;
                off += cnt;
                n -= cnt;
                if (pendingN == pending.length) flush();
            }
        }

        private void flush() throws Exception {
            if (pendingN == 0) return;
            if (encThread == null) startEncoder();
            short[] block = pendingN == pending.length ? pending : java.util.Arrays.copyOf(pending, pendingN);
            while (!queue.offer(block, 200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (encError != null) throw encError;
            }
            short[] next = free.poll();
            pending = next != null ? next : new short[16384];
            pendingN = 0;
        }

        private void endEncoder() throws Exception {
            if (encThread == null) return;
            while (encThread.isAlive() && !queue.offer(END, 200, java.util.concurrent.TimeUnit.MILLISECONDS)) { }
            encThread.join();
            encThread = null;
        }

        private void writeNow(short[] pcm, int n) throws Exception {
            int off = 0;
            while (n > 0) {
                if (cur == null) open();
                long room = partSamples - cur.samples;
                int cnt = (int) Math.min(room, n);
                cur.write(pcm, off, cnt);
                off += cnt;
                n -= cnt;
                if (cur.samples >= partSamples || (sizeGuard && cur.bytes >= HARD_LIMIT_BYTES)) {
                    cur.finish();
                    cur = null;
                }
            }
        }

        private void open() throws Exception {
            index++;
            String name = parts == 1 && index == 1 ? base + ".m4a" : base + " - חלק " + index + ".m4a";
            File f = new File(dir, name);
            files.add(f);
            cur = new AacWriter(f, rate, bitrate, heAac);
        }

        void finish() throws Exception {
            flush();
            endEncoder();
            if (encError != null) throw encError;
            // If the size guard split a file that was planned as one, give the first part a part name too.
            if (files.size() > 1 && parts == 1) {
                File first = files.get(0);
                File renamed = new File(dir, base + " - חלק 1.m4a");
                if (first.renameTo(renamed)) files.set(0, renamed);
            }
        }

        void abort() {
            stop = true;
            queue.clear();
            try { endEncoder(); } catch (Exception ignored) { }
            if (cur != null) {
                try { cur.finish(); } catch (Exception ignored) { }
                cur = null;
            }
            for (File f : files) f.delete();
            files.clear();
        }
    }

    /** MediaCodec AAC-LC mono encoder feeding an MP4 muxer. */
    static class AacWriter {
        final MediaCodec enc;
        final MediaMuxer muxer;
        final int rate;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int track = -1;
        boolean muxStarted;
        long samples;
        long bytes;

        AacWriter(File out, int rate, int bitrate, boolean heAac) throws Exception {
            this.rate = rate;
            MediaCodec c = null;
            if (heAac) {
                try {
                    c = createEncoder(rate, bitrate, MediaCodecInfo.CodecProfileLevel.AACObjectHE);
                } catch (Exception e) {
                    c = null; // phone has no HE-AAC encoder: fall back to plain AAC
                }
            }
            if (c == null) c = createEncoder(rate, bitrate, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            enc = c;
            muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        }

        private static MediaCodec createEncoder(int rate, int bitrate, int profile) throws Exception {
            try {
                return createEncoder(rate, bitrate, profile, true);
            } catch (Exception e) {
                return createEncoder(rate, bitrate, profile, false);
            }
        }

        private static MediaCodec createEncoder(int rate, int bitrate, int profile, boolean fast) throws Exception {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
            if (fast) {
                f.setInteger(MediaFormat.KEY_PRIORITY, 1);
                f.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
            }
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, profile);
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            try {
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                c.start();
            } catch (Exception e) {
                c.release();
                throw e;
            }
            return c;
        }

        void write(short[] pcm, int off, int n) throws Exception {
            while (n > 0) {
                int i = enc.dequeueInputBuffer(0);
                if (i < 0) {
                    drain(false);
                    i = enc.dequeueInputBuffer(5000);
                }
                if (i >= 0) {
                    ByteBuffer ib = enc.getInputBuffer(i);
                    ib.clear();
                    ib.order(ByteOrder.nativeOrder());
                    int cnt = Math.min(n, ib.remaining() / 2);
                    ib.asShortBuffer().put(pcm, off, cnt);
                    long pts = samples * 1000000L / rate;
                    enc.queueInputBuffer(i, 0, cnt * 2, pts, 0);
                    samples += cnt;
                    off += cnt;
                    n -= cnt;
                }
                drain(false);
            }
        }

        private void drain(boolean untilEos) {
            while (true) {
                int o = enc.dequeueOutputBuffer(info, untilEos ? 10000 : 0);
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!untilEos) return;
                } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(enc.getOutputFormat());
                    muxer.start();
                    muxStarted = true;
                } else if (o >= 0) {
                    ByteBuffer ob = enc.getOutputBuffer(o);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!config && info.size > 0 && muxStarted) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        muxer.writeSampleData(track, ob, info);
                        bytes += info.size;
                    }
                    enc.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                }
            }
        }

        void finish() throws Exception {
            try {
                int i;
                do {
                    i = enc.dequeueInputBuffer(10000);
                    if (i < 0) drain(false);
                } while (i < 0);
                long pts = samples * 1000000L / rate;
                enc.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                drain(true);
            } finally {
                try { enc.stop(); } catch (Exception ignored) { }
                enc.release();
                if (muxStarted) {
                    try { muxer.stop(); } catch (Exception ignored) { }
                }
                muxer.release();
            }
        }
    }
}
