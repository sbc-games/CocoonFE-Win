package cocoon.host.shadows;

import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.media.ImageReader;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowSurfaceView;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;
import static org.robolectric.util.reflector.Reflector.reflector;

/**
 * SurfaceView with the window-system side a device provides: before the surface exists,
 * getHolder().getSurface() is a not-yet-valid Surface (never null); once the view is laid
 * out in a window, {@link SurfaceManager} creates a real surface (an ImageReader's) and
 * delivers surfaceCreated / surfaceChanged / surfaceDestroyed like SurfaceFlinger would.
 */
@Implements(SurfaceView.class)
public class HostSurfaceView extends ShadowSurfaceView {
    @RealObject SurfaceView real;
    private final Holder holder = new Holder();

    @Implementation
    protected SurfaceHolder getHolder() { return holder; }

    public SurfaceView view() { return real; }
    public Holder holder() { return holder; }

    /** The surface's layer in the compositor (video and other producers draw into it). */
    public cocoon.media.VideoLayer layer() { return holder.layer; }

    // A SurfaceView punches a hole in its window where the surface shows through (the surface is
    // composited below the window). SurfaceView does this itself once the window system tells it
    // its first frame is drawn; here the window system is the host, so the hole is made here.
    private static final android.graphics.Paint CLEAR = new android.graphics.Paint();
    static { CLEAR.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR)); }

    private void punch(Canvas c) {
        if (holder.created()) c.drawRect(0, 0, real.getWidth(), real.getHeight(), CLEAR);
    }

    @Implementation
    protected void draw(Canvas canvas) {
        punch(canvas);
        reflector(SurfaceViewReflector.class, real).draw(canvas);
    }

    @Implementation
    protected void dispatchDraw(Canvas canvas) {
        if (real.willNotDraw()) punch(canvas);
        reflector(SurfaceViewReflector.class, real).dispatchDraw(canvas);
    }

    @ForType(SurfaceView.class)
    interface SurfaceViewReflector {
        @Direct void draw(Canvas canvas);
        @Direct void dispatchDraw(Canvas canvas);
    }

    public static final class Holder implements SurfaceHolder {
        final List<Callback> callbacks = new CopyOnWriteArrayList<>();
        private Surface surface = newInvalidSurface();
        private ImageReader reader;
        private final Rect frame = new Rect();
        private int format = PixelFormat.RGBA_8888;
        final cocoon.media.VideoLayer layer = new cocoon.media.VideoLayer();

        private static Surface newInvalidSurface() {
            try {
                var c = Surface.class.getDeclaredConstructor();
                c.setAccessible(true);
                return c.newInstance();   // same as the framework's own `new Surface()`
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        public boolean created() { return reader != null; }
        public ImageReader reader() { return reader; }

        /** Window system: the surface now exists with this size. */
        public void create(int w, int h) {
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
            surface = reader.getSurface();
            cocoon.host.media.SurfaceLayers.register(surface, layer);
            frame.set(0, 0, w, h);
            for (Callback cb : callbacks) cb.surfaceCreated(this);
            for (Callback cb : callbacks) cb.surfaceChanged(this, format, w, h);
        }

        /** Window system: the surface is going away. */
        public void destroy() {
            if (reader == null) return;
            for (Callback cb : callbacks) cb.surfaceDestroyed(this);
            cocoon.host.media.SurfaceLayers.unregister(surface);
            reader.close();
            reader = null;
            surface = newInvalidSurface();
        }

        @Override public void addCallback(Callback cb) { if (!callbacks.contains(cb)) callbacks.add(cb); }
        @Override public void removeCallback(Callback cb) { callbacks.remove(cb); }
        @Override public boolean isCreating() { return false; }
        @Override public void setType(int type) {}
        @Override public void setFixedSize(int w, int h) {}
        @Override public void setSizeFromLayout() {}
        @Override public void setFormat(int format) { this.format = format; }
        @Override public void setKeepScreenOn(boolean on) {}
        @Override public Canvas lockCanvas() { return created() ? surface.lockCanvas(null) : null; }
        @Override public Canvas lockCanvas(Rect dirty) { return created() ? surface.lockCanvas(dirty) : null; }
        @Override public void unlockCanvasAndPost(Canvas canvas) { surface.unlockCanvasAndPost(canvas); }
        @Override public Rect getSurfaceFrame() { return frame; }
        @Override public Surface getSurface() { return surface; }
    }
}
