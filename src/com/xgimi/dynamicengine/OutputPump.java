package com.xgimi.dynamicengine;

/**
 * Owns all laser + LUT writes on a separate thread so slow hardware writes never delay frame capture.
 * Only the newest frame is written. Between frames it asks the interpolator for in-between steps.
 * Pure Java so ordering can be unit tested.
 */
final class OutputPump {
    static final long MIN_STEP_GAP_MS = 20L;

    static final class Frame {
        final char[] lut;
        final int laser;
        final boolean skipTrim;
        final ConfigStore.Settings cfg;
        final boolean interpolate;

        Frame(char[] lut, int laser, boolean skipTrim, ConfigStore.Settings cfg, boolean interpolate) {
            this.lut = lut;
            this.laser = laser;
            this.skipTrim = skipTrim;
            this.cfg = cfg;
            this.interpolate = interpolate;
        }
    }

    interface Sink { void write(Frame f); }

    /** Returns the next in-between frame, or null once nothing is left to do until a new frame arrives. */
    interface Interpolator { Frame next(Frame last); }

    private final Sink sink;
    private final Interpolator interpolator;
    private final Object state = new Object();
    private final Object io = new Object();
    private final Thread thread;
    private Frame pending;
    private Frame last;
    private long generation;
    private volatile boolean closed;
    private volatile Throwable error;

    OutputPump(Sink sink, Interpolator interpolator) {
        this.sink = sink;
        this.interpolator = interpolator;
        this.thread = new Thread(this::run, "DynEngineOutput");
    }

    void start() { thread.start(); }

    /** Queues a frame, replacing any frame that has not been written yet. */
    void submit(Frame f) {
        synchronized (state) {
            pending = f;
            state.notifyAll();
        }
    }

    /** Drops queued work, waits for a write in progress, then runs the action with no other writes possible. */
    void runExclusive(Runnable action) {
        synchronized (state) {
            generation++;
            pending = null;
            last = null;
        }
        synchronized (io) {
            if (!closed) action.run();
        }
    }

    /** Rethrows a failure from the output thread on the caller's thread. */
    void throwIfFailed() {
        Throwable t = error;
        if (t != null) throw new IllegalStateException("Output thread failed: " + t, t);
    }

    /** Stops all writes. Once this returns, a write in progress has finished and no new one can start. */
    void close() {
        closed = true;
        synchronized (state) { state.notifyAll(); }
        synchronized (io) { pending = null; }
    }

    private void run() {
        try {
            while (!closed) {
                Frame f;
                Frame base = null;
                long gen;
                synchronized (state) {
                    while (!closed && pending == null && (last == null || !last.interpolate)) state.wait();
                    if (!closed && pending == null) state.wait(MIN_STEP_GAP_MS);
                    if (closed) return;
                    gen = generation;
                    f = pending;
                    pending = null;
                    if (f != null) last = f;
                    else base = last;
                }
                if (f == null) {
                    if (base == null || !base.interpolate) continue;
                    f = interpolator.next(base);
                    if (f == null) {
                        synchronized (state) { if (last == base) last = null; }
                        continue;
                    }
                }
                synchronized (io) {
                    boolean current;
                    synchronized (state) { current = (gen == generation); }
                    if (!closed && current) sink.write(f);
                }
            }
        } catch (InterruptedException ignored) {
            // Only used for shutdown
        } catch (Throwable t) {
            error = t;
        }
    }
}