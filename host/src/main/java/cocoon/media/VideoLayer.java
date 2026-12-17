package cocoon.media;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/**
 * The content of one window-system surface (a SurfaceView's buffer queue, as SurfaceFlinger
 * sees it): producers queue frames with a presentation time, the compositor shows the newest
 * frame that is due. Pixels are BGRA bytes (ARGB_8888 bitmap memory on x86).
 */
public final class VideoLayer {
    /** The display clock: the host's real monotonic time (never Robolectric's simulated clock). */
    public static long now() { return System.nanoTime(); }

    public static final class Frame {
        public final ByteBuffer px;
        public final int w, h;
        long timeNs;
        Frame(int w, int h) { this.w = w; this.h = h; px = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder()); }
    }

    /** Size the compositor shows this layer at, in pixels (producers convert to it); 0 = unknown. */
    public volatile int wantW, wantH;
    private final ArrayDeque<Frame> queue = new ArrayDeque<>(), free = new ArrayDeque<>();
    private volatile long queued;

    /** A frame buffer of w x h to fill and {@link #post}. */
    public synchronized Frame obtain(int w, int h) {
        for (var it = free.iterator(); it.hasNext(); ) {
            Frame f = it.next();
            if (f.w == w && f.h == h) { it.remove(); return f; }
        }
        if (free.size() > 4) free.poll();
        return new Frame(w, h);
    }

    /** Queues a frame to show at timeNs (on the runtime's clock); older pending frames beyond a few are dropped. */
    public synchronized void post(Frame f, long timeNs) {
        f.timeNs = timeNs;
        queue.add(f);
        while (queue.size() > 6) free.add(queue.poll());
        queued++;
    }

    public long queuedCount() { return queued; }

    /** Compositor: the newest frame due at nowNs, or null if none is due. Give it back with {@link #recycle}. */
    public synchronized Frame take(long nowNs) {
        Frame due = null;
        while (!queue.isEmpty() && queue.peek().timeNs <= nowNs) {
            if (due != null) free.add(due);
            due = queue.poll();
        }
        return due;
    }

    public synchronized boolean hasDue(long nowNs) { return !queue.isEmpty() && queue.peek().timeNs <= nowNs; }

    public synchronized void recycle(Frame f) { if (f != null) free.add(f); }

    public synchronized void clear() { free.addAll(queue); queue.clear(); }
}
