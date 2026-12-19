package com.dialoguelens.capture;

/** Exact PCM-frame statistics. This class has no Android dependency. */
final class SignalStats {
    private long frames;
    private long sumSquares;
    private int peak;

    void add(short[] samples, int offset, int count) {
        if (offset < 0 || count < 0 || offset > samples.length - count) {
            throw new IndexOutOfBoundsException("Invalid PCM range");
        }
        for (int i = offset; i < offset + count; i++) {
            int value = samples[i];
            peak = Math.max(peak, Math.abs(value));
            sumSquares += (long) value * value;
        }
        frames += count;
    }

    void reset() { frames = 0; sumSquares = 0; peak = 0; }
    long frames() { return frames; }
    long sumSquares() { return sumSquares; }
    int peak() { return peak; }
    double rms() { return frames == 0 ? 0.0 : Math.sqrt((double) sumSquares / frames) / 32768.0; }
    boolean hasSignal() { return peak != 0; }
}
