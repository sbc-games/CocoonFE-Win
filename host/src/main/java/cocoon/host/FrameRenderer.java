package cocoon.host;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Picture;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewParent;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Draws the top window's view tree into a persistent frame bitmap, the way Android's
 * software renderer (ViewRootImpl.drawSoftware) does, plus parallel rasterization:
 *
 *  1. Dirty region: ViewRootImpl accumulates invalidated areas in mDirty. Its own draw pass
 *     returns early here (the window has no display surface), so the area is never consumed.
 *     We read it, repaint only that area, and clear it.
 *  2. The view tree draws once into a Picture (a Skia display list), clipped to the dirty area.
 *  3. The Picture is replayed into horizontal bands of the frame on a thread pool. Skia
 *     pictures are immutable, so replay is thread-safe; each band has its own Canvas and clip.
 *  4. The frame can be smaller than the window's layout size (fw x fh vs w x h): the app still
 *     lays out at device size, and the vector display list is rasterized at the size the
 *     Windows window actually shows, so no pixels are drawn only to be scaled away.
 *  5. Surfaces (SurfaceView video) are layers below the window, as SurfaceFlinger composes
 *     them: each frame starts with the surface layers, and the window is drawn over them in an
 *     offscreen layer, so the holes SurfaceViews punch in the window show the video.
 */
final class FrameRenderer implements AutoCloseable {
    private final int w, h;
    /** Raster (frame) size and scale from device to frame pixels. */
    final int fw, fh;
    private final float sx, sy;
    final Bitmap frame;
    private final int bands;
    private final Canvas[] bandCanvas;
    private final ExecutorService pool;
    private Field dirtyField;
    private Object dirtyOwner;
    private boolean parallel = true;
    /** A surface shown below the window: its latest frame and where it is, in frame pixels. */
    static final class Underlay {
        int frames;
        Bitmap bmp;
        final Rect dst = new Rect(), clip = new Rect();
        boolean visible;
    }

    private static final android.graphics.Paint FILTER = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
    private Picture lastPicture;
    private List<Underlay> under = List.of();

    /** Area repainted by the last render, in frame pixels; empty if nothing. */
    final Rect lastDirty = new Rect();
    double lastDirtyFraction, lastRecordMs, lastRasterMs;

    FrameRenderer(int w, int h, int fw, int fh) {
        this.w = w; this.h = h; this.fw = fw; this.fh = fh;
        sx = fw / (float) w; sy = fh / (float) h;
        frame = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888);
        frame.eraseColor(Color.BLACK);
        int threads = Math.max(1, Math.min(12, Runtime.getRuntime().availableProcessors() - 2));
        bands = threads * 2;   // more bands than threads balances uneven content
        bandCanvas = new Canvas[bands];
        for (int i = 0; i < bands; i++) bandCanvas[i] = new Canvas(frame);
        pool = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "cocoon-raster");
            t.setDaemon(true);
            return t;
        });
        System.out.println("[render] layout " + w + "x" + h + ", raster " + fw + "x" + fh + ", " + threads + " raster threads, " + bands + " bands");
    }

    /**
     * Repaints what changed in {@code decor}'s window. {@code full} forces a whole-frame repaint
     * (new window, first frame). Returns false if nothing needed painting.
     */
    boolean render(View decor, boolean full) throws Exception { return render(decor, full, List.of(), true); }

    /**
     * With surface layers: the whole frame is composed (layers, then the window over them).
     * {@code uiChanged} false reuses the window's last display list (only a layer changed).
     */
    boolean render(View decor, boolean full, List<Underlay> layers, boolean uiChanged) throws Exception {
        boolean any = false;
        for (Underlay u : layers) any |= u.visible && u.bmp != null;
        if (!any) {
            under = List.of();
            if (lastPicture != null) full = true;   // the video area must be repainted too
        } else {
            under = layers;
            long t0 = System.nanoTime();
            if (uiChanged || lastPicture == null) {
                takeDirty(decor);
                Picture pic = new Picture();
                decor.draw(pic.beginRecording(w, h));
                pic.endRecording();
                lastPicture = pic;
            }
            long t1 = System.nanoTime();
            lastRecordMs = (t1 - t0) / 1e6;
            lastDirty.set(0, 0, fw, fh);
            lastDirtyFraction = 1;
            try { return raster(lastPicture, new Rect(0, 0, fw, fh)); } finally { lastRasterMs = (System.nanoTime() - t1) / 1e6; }
        }
        lastPicture = null;
        Rect dirty = takeDirty(decor);
        if (full) dirty.set(0, 0, w, h);
        if (!dirty.intersect(0, 0, w, h)) { lastDirty.setEmpty(); lastDirtyFraction = 0; return false; }
        lastDirtyFraction = (double) dirty.width() * dirty.height() / ((double) w * h);
        // Same area in frame pixels, rounded outwards.
        Rect fd = new Rect((int) Math.floor(dirty.left * sx), (int) Math.floor(dirty.top * sy),
                (int) Math.ceil(dirty.right * sx), (int) Math.ceil(dirty.bottom * sy));
        fd.intersect(0, 0, fw, fh);
        lastDirty.set(fd);

        long t0 = System.nanoTime();
        Picture pic = new Picture();
        Canvas rec = pic.beginRecording(w, h);
        rec.clipRect(dirty);
        decor.draw(rec);
        pic.endRecording();
        long t1 = System.nanoTime();
        lastRecordMs = (t1 - t0) / 1e6;
        try { return raster(pic, fd); } finally { lastRasterMs = (System.nanoTime() - t1) / 1e6; }
    }

    /** Replays {@code pic} into the frame area {@code dirty} (frame pixels). */
    private boolean raster(Picture pic, Rect dirty) throws Exception {
        if (!parallel) { replay(pic, frameCanvas(), dirty); return true; }
        int bandH = (fh + bands - 1) / bands;
        List<Future<?>> jobs = new ArrayList<>(bands);
        for (int i = 0; i < bands; i++) {
            Rect band = new Rect(0, i * bandH, fw, Math.min(fh, (i + 1) * bandH));
            if (!band.intersect(dirty)) continue;
            Canvas c = bandCanvas[i];
            jobs.add(pool.submit(() -> { replay(pic, c, band); return null; }));
        }
        try {
            for (Future<?> f : jobs) f.get();
        } catch (java.util.concurrent.ExecutionException e) {
            // A display list that can't replay off the main thread: fall back to one thread.
            System.out.println("[render] parallel replay failed, using one thread: " + e.getCause());
            parallel = false;
            replay(pic, frameCanvas(), dirty);
        }
        return true;
    }

    private Canvas mainCanvas;
    private Canvas frameCanvas() { return mainCanvas != null ? mainCanvas : (mainCanvas = new Canvas(frame)); }

    private void replay(Picture pic, Canvas c, Rect clip) {
        int save = c.save();
        c.clipRect(clip);
        c.drawColor(Color.BLACK, PorterDuff.Mode.SRC);
        List<Underlay> layers = under;
        if (!layers.isEmpty()) {
            for (Underlay u : layers) {
                if (!u.visible || u.bmp == null) continue;
                int s2 = c.save();
                c.clipRect(u.clip);
                c.drawBitmap(u.bmp, null, u.dst, FILTER);
                c.restoreToCount(s2);
            }
            c.saveLayer(clip.left, clip.top, clip.right, clip.bottom, null);
        }
        if (sx != 1f || sy != 1f) c.scale(sx, sy);
        c.drawPicture(pic);
        c.restoreToCount(save);
    }

    /** Device (layout) pixels to frame pixels. */
    void toFrame(Rect r) {
        r.set((int) Math.floor(r.left * sx), (int) Math.floor(r.top * sy), (int) Math.ceil(r.right * sx), (int) Math.ceil(r.bottom * sy));
    }

    /** Reads and clears ViewRootImpl.mDirty; whole window if it can't be read. */
    private Rect takeDirty(View decor) {
        ViewParent root = decor.getParent();
        Rect out = new Rect();
        try {
            if (root != dirtyOwner) {
                dirtyOwner = root;
                dirtyField = null;
                if (root != null) {
                    Field f = root.getClass().getDeclaredField("mDirty");
                    f.setAccessible(true);
                    dirtyField = f;
                }
                out.set(0, 0, w, h);   // new window: paint everything once
            }
            if (dirtyField != null) {
                Rect d = (Rect) dirtyField.get(root);
                out.union(d);
                d.setEmpty();
                return out;
            }
        } catch (ReflectiveOperationException e) {
            System.out.println("[render] no dirty region (" + e + "), repainting whole frames");
        }
        out.set(0, 0, w, h);
        return out;
    }

    @Override public void close() { pool.shutdownNow(); }
}
