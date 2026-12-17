package cocoon.host;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import java.io.FileOutputStream;
import org.robolectric.shadows.ShadowLooper;

/** Debug output: view tree, accessibility text (covers Compose), and a hardware-path capture. */
final class Diagnostics {
    private Diagnostics() {}

    static void dump(Activity a, String name) throws Exception {
        if (a == null) return;
        View decor = a.getWindow().getDecorView();
        System.out.println("[dump] activity " + a.getClass().getName());
        tree(decor, 0);
        Bitmap hw = Bitmap.createBitmap(decor.getWidth(), decor.getHeight(), Bitmap.Config.ARGB_8888);
        int[] res = {-1};
        PixelCopy.request(a.getWindow(), hw, r -> res[0] = r, new Handler(Looper.getMainLooper()));
        ShadowLooper.idleMainLooper();
        new java.io.File("build/frames").mkdirs();
        try (FileOutputStream fo = new FileOutputStream("build/frames/" + name + "_hw.png")) {
            hw.compress(Bitmap.CompressFormat.PNG, 100, fo);
        }
        System.out.println("[dump] pixelcopy=" + res[0] + " -> build/frames/" + name + "_hw.png");
    }

    private static void tree(View v, int d) {
        String pad = "  ".repeat(d);
        System.out.println("[dump] " + pad + v.getClass().getName() + " " + v.getWidth() + "x" + v.getHeight()
                + " vis=" + v.getVisibility() + " a=" + v.getAlpha());
        AccessibilityNodeProvider p = v.getAccessibilityNodeProvider();
        if (p != null) {
            AccessibilityNodeInfo root = p.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
            if (root != null) semantics(p, root, d + 1, 0);
        }
        if (v instanceof ViewGroup g) for (int i = 0; i < g.getChildCount(); i++) tree(g.getChildAt(i), d + 1);
    }

    private static void semantics(AccessibilityNodeProvider p, AccessibilityNodeInfo n, int d, int depth) {
        if (depth > 40) return;
        CharSequence t = n.getText() != null ? n.getText() : n.getContentDescription();
        android.graphics.Rect r = new android.graphics.Rect();
        n.getBoundsInScreen(r);
        if (t != null || n.isClickable())
            System.out.println("[dump] " + "  ".repeat(d) + "• " + (t == null ? "" : '"' + t.toString() + '"')
                    + (n.isClickable() ? " [clickable]" : "") + " " + r.toShortString());
        for (int i = 0; i < n.getChildCount(); i++) {
            long id = childId(n, i);
            AccessibilityNodeInfo c = p.createAccessibilityNodeInfo((int) id);
            if (c != null) semantics(p, c, d, depth + 1);
        }
    }

    private static long childId(AccessibilityNodeInfo n, int i) {
        try {
            var m = AccessibilityNodeInfo.class.getMethod("getChildId", int.class);
            long id = (long) m.invoke(n, i);
            return (int) id;   // virtual descendant id lives in the low bits
        } catch (ReflectiveOperationException e) { return -1; }
    }
}
