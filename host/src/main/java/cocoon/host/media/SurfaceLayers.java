package cocoon.host.media;

import android.view.Surface;
import cocoon.media.VideoLayer;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** Which window-system layer each surface feeds (SurfaceView surfaces). */
public final class SurfaceLayers {
    private static final Map<Surface, VideoLayer> LAYERS = Collections.synchronizedMap(new WeakHashMap<>());

    private SurfaceLayers() {}

    public static void register(Surface s, VideoLayer l) { LAYERS.put(s, l); }
    public static void unregister(Surface s) { VideoLayer l = LAYERS.remove(s); if (l != null) l.clear(); }
    public static VideoLayer get(Surface s) { return s == null ? null : LAYERS.get(s); }
}
