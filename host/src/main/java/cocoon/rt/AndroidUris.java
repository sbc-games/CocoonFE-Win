package cocoon.rt;

import android.net.Uri;
import java.io.File;

/** android.net.Uri helpers for translated app code (they need the Android runtime). */
public final class AndroidUris {
    private AndroidUris() {}

    /**
     * Uri.fromFile(): Android builds file://&lt;absolute path&gt;. A Windows absolute path
     * (C:\...) would put the drive where the URI's authority goes, so the URI carries the
     * Android form of the path instead, as on a device: file:///storage/emulated/0/...
     */
    public static Uri fromFile(File file) {
        return new Uri.Builder().scheme("file").authority("").path(WinPaths.unmap(file.getAbsolutePath())).build();
    }
}
