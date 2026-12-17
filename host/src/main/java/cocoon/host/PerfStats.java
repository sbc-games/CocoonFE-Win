package cocoon.host;

/**
 * Rolling one-second performance counters for the debug overlay (F3) and the log.
 *
 *   fps      frames shown in the window per second
 *   app fps  frames the app drew per second (ViewRootImpl draw passes)
 *   frame    time for one host loop step (Android work + render + present), avg / max
 *   android  running the Android main thread (input, animations, Compose, layout)
 *   render   drawing the frame: record (the app's draw code, main thread) + raster (parallel)
 *   present  copying the changed pixels to the window
 *   repainted  average share of the frame repainted (dirty area)
 */
final class PerfStats {
    record Snapshot(double fps, double appFps, double frameAvg, double frameMax,
                    double android, double render, double present, double speed, double dirty, double record, double raster) {}

    private long windowStart = System.nanoTime();
    private int frames, appFrames, steps;
    /** The last frame shown was a motion frame (rastered smaller while animating). */
    volatile boolean motion;
    private double frameSum, frameMax, androidSum, renderSum, presentSum, dirtySum, recordSum, rasterSum, androidTimeMs, realTimeMs;
    private volatile Snapshot last = new Snapshot(0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0);

    void step(double frameMs, double androidMs, double androidAdvancedMs) {
        steps++;
        frameSum += frameMs;
        frameMax = Math.max(frameMax, frameMs);
        androidSum += androidMs;
        androidTimeMs += androidAdvancedMs;
        roll();
    }

    void rendered(double renderMs, double presentMs, double dirtyFraction, double recordMs, double rasterMs) {
        frames++; renderSum += renderMs; presentSum += presentMs; dirtySum += dirtyFraction; recordSum += recordMs; rasterSum += rasterMs;
    }

    void appFrame() { appFrames++; }

    Snapshot snapshot() { return last; }

    private void roll() {
        long now = System.nanoTime();
        double sec = (now - windowStart) / 1e9;
        if (sec < 1.0) return;
        realTimeMs = sec * 1000;
        last = new Snapshot(frames / sec, appFrames / sec, frameSum / Math.max(1, steps), frameMax,
                androidSum / Math.max(1, steps), renderSum / Math.max(1, frames),
                presentSum / Math.max(1, frames), androidTimeMs / realTimeMs, dirtySum / Math.max(1, frames),
                recordSum / Math.max(1, frames), rasterSum / Math.max(1, frames));
        windowStart = now;
        frames = appFrames = steps = 0;
        frameSum = frameMax = androidSum = renderSum = presentSum = dirtySum = recordSum = rasterSum = androidTimeMs = 0;
    }

    static String format(Snapshot s) {
        return String.format("fps %.0f | app fps %.0f | frame %.1f ms (max %.0f) | android %.1f ms | render %.1f ms (record %.1f, raster %.1f) | present %.1f ms | repainted %.0f%% | speed %.0f%%",
                s.fps(), s.appFps(), s.frameAvg(), s.frameMax(), s.android(), s.render(), s.record(), s.raster(), s.present(), s.dirty() * 100, s.speed() * 100);
    }
}
