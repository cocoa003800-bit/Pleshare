package dev.local.sharebridge.core;

/**
 * Synthesizes the two transfer sounds as 16-bit mono PCM: a music-box motif when this phone finishes
 * sending, and a rising celesta chime when a file arrives. Pure Java, no audio assets.
 */
public final class Chime {
    private Chime() {}

    public static final int RATE = 44100;
    // partial sets: {frequency ratio, gain, decay scale}
    private static final double[][] CELESTA = {{1, 1, 1}, {2, 0.18, 0.5}, {4, 0.05, 0.3}};
    private static final double[][] MUSICBOX = {{1, 1, 1}, {3, 0.12, 0.25}, {5.4, 0.05, 0.15}};
    private static final double[][] PURE = {{1, 1, 1}, {2, 0.08, 0.4}};

    private static final double C7 = 2093.00, E7 = 2637.02, G7 = 3135.96, C8 = 4186.01;

    /** One tone. Pitch may glide f0→f1; optional soft attack and vibrato. */
    private static final class Tone {
        double f0, f1, glide, start, dur, tau, gain = 1, attack = 0.002, vibRate, vibDepth;
        double[][] partials;

        Tone gain(double g) { gain = g; return this; }

        Tone attack(double a) { attack = a; return this; }

        Tone vibrato(double rate, double depth) { vibRate = rate; vibDepth = depth; return this; }
    }

    private static Tone t(double f, double start, double dur, double tau, double[][] p) {
        return g(f, f, 0, start, dur, tau, p);
    }

    private static Tone g(double f0, double f1, double glide, double start, double dur, double tau, double[][] p) {
        Tone t = new Tone();
        t.f0 = f0;
        t.f1 = f1;
        t.glide = glide;
        t.start = start;
        t.dur = dur;
        t.tau = tau;
        t.partials = p;
        return t;
    }

    /** Evenly spaced notes: a run/roll at a given step (seconds per note). */
    private static Tone[] run(double[] freqs, double start, double step, double dur, double tau, double[][] p,
                              double gainFrom, double gainTo) {
        Tone[] out = new Tone[freqs.length];
        for (int i = 0; i < freqs.length; i++) {
            double k = freqs.length == 1 ? 1 : i / (double) (freqs.length - 1);
            out[i] = t(freqs[i], start + i * step, dur, tau, p).gain(gainFrom + (gainTo - gainFrom) * k);
        }
        return out;
    }

    private static Tone[] cat(Object... parts) {
        java.util.List<Tone> l = new java.util.ArrayList<>();
        for (Object o : parts) {
            if (o instanceof Tone) l.add((Tone) o);
            else for (Tone t : (Tone[]) o) l.add(t);
        }
        return l.toArray(new Tone[0]);
    }

    // ------------------------------------------------------------------ the two sounds the app uses

    private static Tone[] musicboxSent() {
        return run(new double[] {E7, E7, E7, E7}, 0, 0.045, 0.16, 0.07, MUSICBOX, 1.0, 0.45);
    }

    private static Tone[] musicboxReceived(double at) {
        return new Tone[] {t(G7, at, 0.20, 0.09, MUSICBOX), t(E7, at + 0.15, 0.12, 0.07, MUSICBOX),
                t(C7, at + 0.22, 0.36, 0.14, MUSICBOX)};
    }

    /** Played when this phone finished sending: music-box tremolo flowing into its little motif. */
    public static short[] sent() { return render(cat(musicboxSent(), musicboxReceived(0.20))); }

    /** Rising celesta fifth with a faint octave shimmer: bright, short, clearly different from the send motif. */
    private static Tone[] arrivalReceived() {
        return new Tone[] {
                t(C7, 0, 0.18, 0.08, CELESTA).gain(0.80),
                t(G7, 0.095, 0.42, 0.17, CELESTA),
                t(C8, 0.10, 0.30, 0.10, PURE).gain(0.18).attack(0.012)};
    }

    /** Played when a file from another device arrived. */
    public static short[] received() { return render(arrivalReceived()); }

    private static short[] render(Tone... tones) {
        double peak = 0.55;
        double end = 0;
        for (Tone t : tones) end = Math.max(end, t.start + t.dur);
        double[] taps = {0.027, 0.049, 0.083, 0.121};
        double[] gains = {0.24, 0.15, 0.09, 0.05};
        int n = (int) ((end + taps[taps.length - 1] + 0.01) * RATE);
        double[] dry = new double[n];
        for (Tone t : tones) {
            int s0 = (int) (t.start * RATE);
            int len = (int) (t.dur * RATE);
            double phase = 0;
            for (int i = 0; i < len && s0 + i < n; i++) {
                double time = i / (double) RATE;
                double f = t.glide > 0 && time < t.glide ? t.f0 * Math.pow(t.f1 / t.f0, time / t.glide) : t.f1;
                if (t.vibDepth > 0) f *= 1 + t.vibDepth * Math.sin(2 * Math.PI * t.vibRate * time);
                phase += 2 * Math.PI * f / RATE;
                double attack = t.attack <= 0.002 ? Math.min(1, time / 0.002)
                        : Math.sin(Math.min(1, time / t.attack) * Math.PI / 2); // soft swell
                double release = Math.min(1, (len - i) / (0.015 * RATE));
                double v = 0;
                for (double[] p : t.partials) {
                    double decayStart = Math.max(0, time - t.attack * 0.5);
                    v += p[1] * Math.sin(phase * p[0]) * Math.exp(-decayStart / (t.tau * p[2]));
                }
                dry[s0 + i] += v * attack * release * t.gain;
            }
        }
        double[] wet = dry.clone();
        for (int k = 0; k < taps.length; k++) {
            int d = (int) (taps[k] * RATE);
            for (int i = d; i < n; i++) wet[i] += dry[i - d] * gains[k];
        }
        double max = 1e-9;
        for (double v : wet) max = Math.max(max, Math.abs(v));
        short[] pcm = new short[n];
        for (int i = 0; i < n; i++) {
            double v = Math.tanh(wet[i] / max * peak * 1.15) / Math.tanh(1.15); // gentle soft-clip
            pcm[i] = (short) Math.round(Math.max(-1, Math.min(1, v)) * 32767);
        }
        return pcm;
    }
}
