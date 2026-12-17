package cocoon.host.shadows;

import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.shadow.api.Shadow;

/**
 * The window-system half of SurfaceView: creates a surface for each SurfaceView that is
 * attached, shown and laid out, and destroys it when the view goes away or is resized.
 */
public final class SurfaceManager {
    private final List<HostSurfaceView> live = new ArrayList<>();

    public void sync(View root) {
        List<HostSurfaceView> seen = new ArrayList<>();
        if (root != null) collect(root, seen);
        for (HostSurfaceView s : seen) {
            SurfaceView v = s.view();
            var h = s.holder();
            boolean shown = v.isAttachedToWindow() && v.isShown() && v.getWidth() > 0 && v.getHeight() > 0;
            if (shown && h.created() && (h.getSurfaceFrame().width() != v.getWidth() || h.getSurfaceFrame().height() != v.getHeight())) {
                h.destroy();
            }
            if (shown && !h.created()) {
                System.out.println("[surface] create " + v.getWidth() + "x" + v.getHeight());
                h.create(v.getWidth(), v.getHeight());
                live.add(s);
            } else if (!shown && h.created()) {
                System.out.println("[surface] destroy");
                h.destroy();
            }
        }
        for (var it = live.iterator(); it.hasNext(); ) {
            HostSurfaceView s = it.next();
            if (!seen.contains(s)) { s.holder().destroy(); it.remove(); }
        }
    }

    public List<HostSurfaceView> live() { return live; }

    private static void collect(View v, List<HostSurfaceView> out) {
        if (v instanceof SurfaceView sv) out.add(Shadow.extract(sv));
        if (v instanceof ViewGroup g) for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
    }
}
