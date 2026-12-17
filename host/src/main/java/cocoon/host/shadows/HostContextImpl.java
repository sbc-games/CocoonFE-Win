package cocoon.host.shadows;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.content.Context;
import cocoon.rt.HostDirs;
import java.io.File;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowContextImpl;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

/**
 * The app's private storage (/data/user/0/&lt;package&gt;: shared preferences, databases, files,
 * cache) lives in a fixed folder on Windows ({@link HostDirs#appData}) instead of the
 * runtime's per-run temporary folder, so it survives restarts like on a device.
 */
@Implements(className = "android.app.ContextImpl")
public class HostContextImpl extends ShadowContextImpl {
    @RealObject private Context self;

    private boolean isApp() {
        String pkg = self.getPackageName();
        return pkg != null && !pkg.equals("android");
    }

    @Implementation
    protected File getDataDir() {
        if (!isApp()) return reflector(ContextImplReflector.class, self).getDataDir();
        File d = HostDirs.appData(self.getPackageName()).toFile();
        d.mkdirs();
        return d;
    }

    @Implementation
    @Override
    public File getDatabasePath(String name) {
        if (!isApp() || new File(name).isAbsolute()) return super.getDatabasePath(name);
        File dir = new File(getDataDir(), "databases");
        dir.mkdirs();
        return new File(dir, name);
    }

    @ForType(className = "android.app.ContextImpl")
    interface ContextImplReflector {
        @Direct File getDataDir();
    }
}
