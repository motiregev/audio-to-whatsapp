package il.moti.audiowa;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/**
 * Minimal reader for Ogg/Opus files (.ogg / .opus): returns the raw Opus packets one by one,
 * so they can be decoded inside the app instead of through Android's media service.
 * Plain Java – no Android classes – so it can be tested on a computer.
 */
public class OggOpusReader implements Closeable {

    public int channels;
    /** Samples (at 48 kHz) to drop from the start, from the OpusHead header. */
    public int preSkip;
    /** Output gain from the header, in 1/256 dB. */
    public int gainQ8;
    /** Granule position (48 kHz samples) of the last page read – used for progress. */
    public long granule;

    public byte[] packet = new byte[8192];

    private final InputStream in;
    private final byte[] header = new byte[27];
    private final int[] lacing = new int[255];
    private byte[] body = new byte[65025];
    private int nseg, segIdx, bodyPos;
    private long serial = -1;

    private OggOpusReader(InputStream in) {
        this.in = in instanceof BufferedInputStream ? in : new BufferedInputStream(in, 1 << 16);
    }

    /** Opens the stream as Ogg/Opus, or returns null (and closes it) if it isn't one this reader supports. */
    public static OggOpusReader open(InputStream raw) throws IOException {
        OggOpusReader r = new OggOpusReader(raw);
        try {
            if (!r.readPage()) throw new IOException("not ogg");
            int n = r.nextPacket();
            if (n < 19 || !startsWith(r.packet, "OpusHead")) throw new IOException("not opus");
            r.channels = r.packet[9] & 0xff;
            r.preSkip = (r.packet[10] & 0xff) | ((r.packet[11] & 0xff) << 8);
            r.gainQ8 = (short) ((r.packet[16] & 0xff) | ((r.packet[17] & 0xff) << 8));
            int mapping = r.packet[18] & 0xff;
            if (r.channels < 1 || r.channels > 2 || mapping > 1) throw new IOException("multistream opus");
            n = r.nextPacket(); // OpusTags
            if (n < 8 || !startsWith(r.packet, "OpusTags")) throw new IOException("no OpusTags");
            return r;
        } catch (IOException e) {
            r.close();
            return null;
        }
    }

    private static boolean startsWith(byte[] b, String s) {
        for (int i = 0; i < s.length(); i++) if (b[i] != s.charAt(i)) return false;
        return true;
    }

    /** Reads the next Opus packet into {@link #packet}; returns its length, or -1 at the end of the file. */
    public int nextPacket() throws IOException {
        int len = 0;
        while (true) {
            if (segIdx >= nseg) {
                if (!readPage()) return len > 0 ? len : -1;
                continue;
            }
            int l = lacing[segIdx++];
            if (len + l > packet.length) {
                byte[] bigger = new byte[Math.max(packet.length * 2, len + l)];
                System.arraycopy(packet, 0, bigger, 0, len);
                packet = bigger;
            }
            System.arraycopy(body, bodyPos, packet, len, l);
            bodyPos += l;
            len += l;
            if (l < 255) return len;
        }
    }

    private boolean readPage() throws IOException {
        while (true) {
            try {
                readFully(header, 27);
            } catch (EOFException e) {
                return false;
            }
            if (header[0] != 'O' || header[1] != 'g' || header[2] != 'g' || header[3] != 'S')
                throw new IOException("bad ogg page");
            long gr = 0;
            for (int i = 13; i >= 6; i--) gr = (gr << 8) | (header[i] & 0xff);
            long ser = (header[14] & 0xffL) | ((header[15] & 0xffL) << 8) | ((header[16] & 0xffL) << 16) | ((header[17] & 0xffL) << 24);
            int segs = header[26] & 0xff;
            byte[] lace = new byte[segs];
            try {
                readFully(lace, segs);
            } catch (EOFException e) {
                return false; // cut-off last page
            }
            int bodyLen = 0;
            for (int i = 0; i < segs; i++) {
                lacing[i] = lace[i] & 0xff;
                bodyLen += lacing[i];
            }
            if (body.length < bodyLen) body = new byte[bodyLen];
            try {
                readFully(body, bodyLen);
            } catch (EOFException e) {
                return false; // cut-off last page
            }
            if (serial == -1) serial = ser;
            if (ser != serial) continue; // another logical stream: ignore
            if (gr != -1) granule = gr;
            nseg = segs;
            segIdx = 0;
            bodyPos = 0;
            return true;
        }
    }

    private void readFully(byte[] b, int n) throws IOException {
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
    }

    @Override
    public void close() {
        try { in.close(); } catch (IOException ignored) { }
    }
}
