package il.moti.audiowa;

/**
 * Optional clean-ups applied to the mono PCM before it is compressed:
 * <ul>
 * <li><b>Boost</b> – raises a quiet recording to a normal speaking level. Works like slowly turning up
 * a volume knob (the gain follows the average speech level over several seconds, so it never "pumps"),
 * and a limiter makes sure loud moments are never pushed past full scale, so nothing is clipped.</li>
 * <li><b>Shorten pauses</b> – a pause longer than {@link #KEEP_PAUSE_SEC} is cut down to that length.</li>
 * </ul>
 * Plain Java – no Android classes – so it can be tested on a computer.
 */
public class Enhancer {

    public interface Out {
        void write(short[] pcm, int n) throws Exception;
    }

    /** Speech is raised towards this RMS level (about -18 dBFS – a normal, comfortable loudness). */
    static final double TARGET_RMS = 4100;
    /** Never boost by more than this (x6 = +15.6 dB), so background noise is not blown up. */
    static final double MAX_GAIN = 6.0;
    /** Loudest sample allowed after boosting (about -0.3 dBFS). */
    static final double CEILING = 31700;
    /** Pauses are shortened to this length. */
    static final double KEEP_PAUSE_SEC = 0.7;

    private final boolean boost, shortenPauses;
    private final Out out;
    private final int block;
    private final short[] buf;
    private int bufN;

    private double speechRms = 0;   // running average loudness of speech blocks
    private double gain = 1;        // slow "volume knob"
    private double lastApplied = 1; // gain used at the end of the previous block
    private int silentBlocks = 0;
    private final int keepBlocks;
    private long written;
    /** Last dropped pause blocks (60 ms), put back just before speech resumes. */
    private final short[][] ring;
    private final int[] ringLen = new int[3];
    private int ringPos, ringCount;

    public Enhancer(int sampleRate, boolean boost, boolean shortenPauses, Out out) {
        this.boost = boost;
        this.shortenPauses = shortenPauses;
        this.out = out;
        this.block = Math.max(1, sampleRate / 50); // 20 ms blocks
        this.buf = new short[block];
        this.keepBlocks = (int) Math.round(KEEP_PAUSE_SEC * 50);
        this.ring = new short[3][block];
    }

    public boolean active() {
        return boost || shortenPauses;
    }

    /** Samples actually written out (after pauses were shortened). */
    public long written() {
        return written;
    }

    public void write(short[] pcm, int n) throws Exception {
        if (!active()) {
            out.write(pcm, n);
            written += n;
            return;
        }
        int off = 0;
        while (n > 0) {
            int c = Math.min(n, block - bufN);
            System.arraycopy(pcm, off, buf, bufN, c);
            bufN += c;
            off += c;
            n -= c;
            if (bufN == block) {
                processBlock(bufN);
                bufN = 0;
            }
        }
    }

    public void finish() throws Exception {
        if (bufN > 0) processBlock(bufN);
        bufN = 0;
    }

    private void processBlock(int n) throws Exception {
        double sum = 0;
        int peak = 0;
        for (int i = 0; i < n; i++) {
            int v = buf[i];
            sum += (double) v * v;
            int a = Math.abs(v);
            if (a > peak) peak = a;
        }
        double rms = Math.sqrt(sum / n);

        // Track the speech level: blocks clearly above the quiet parts count as speech.
        boolean speech;
        if (speechRms == 0) {
            speech = rms > 300;              // first speech-like block starts the estimate
            if (speech) speechRms = rms;
        } else {
            speech = rms > speechRms * 0.3;
            if (speech) speechRms += (rms - speechRms) * 0.01; // ~2 s of speech to adapt
        }
        boolean silent = speechRms > 0 && rms < speechRms * 0.1 && rms < 1200;

        if (boost) {
            if (speech && speechRms > 0) {
                double want = Math.max(1, Math.min(MAX_GAIN, TARGET_RMS / speechRms));
                gain += (want - gain) * 0.01; // slow knob: no pumping
            }
            double g = gain;
            if (peak > 0) g = Math.min(g, CEILING / peak); // limiter: this block can't go past full scale
            // Glide from the previous block's gain to this one, so there is no click.
            double start = Math.min(lastApplied, peak > 0 ? CEILING / peak : lastApplied);
            for (int i = 0; i < n; i++) {
                double gi = start + (g - start) * (i + 1) / n;
                int v = (int) Math.round(buf[i] * gi);
                buf[i] = (short) Math.max(-32767, Math.min(32767, v));
            }
            lastApplied = g;
        }

        if (shortenPauses) {
            silentBlocks = silent ? silentBlocks + 1 : 0;
            if (silentBlocks > keepBlocks) {
                // Drop the rest of a long pause, but remember the last few blocks:
                // a soft start of the next word may be in them.
                short[] slot = ring[ringPos];
                System.arraycopy(buf, 0, slot, 0, n);
                ringLen[ringPos] = n;
                ringPos = (ringPos + 1) % ring.length;
                if (ringCount < ring.length) ringCount++;
                return;
            }
            if (ringCount > 0) {
                for (int k = 0; k < ringCount; k++) {
                    int idx = (ringPos - ringCount + k + ring.length) % ring.length;
                    out.write(ring[idx], ringLen[idx]);
                    written += ringLen[idx];
                }
                ringCount = 0;
            }
        }
        out.write(buf, n);
        written += n;
    }
}
