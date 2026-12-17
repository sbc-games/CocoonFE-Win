package cocoon.host.shadows;

import android.os.ParcelFileDescriptor;
import cocoon.rt.WinPaths;
import java.io.File;
import java.io.FileNotFoundException;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

/**
 * The framework opens file: URIs itself (ContentResolver.openInputStream/openAssetFileDescriptor
 * call ParcelFileDescriptor.open(new File(uri.getPath()))). Those paths are Android paths
 * (/storage/emulated/0/...); they are placed on Windows the same way as the app's own file calls.
 */
@Implements(ParcelFileDescriptor.class)
public class HostParcelFileDescriptor extends ShadowParcelFileDescriptor {
    @Implementation
    protected static ParcelFileDescriptor open(File file, int mode) throws FileNotFoundException {
        return ShadowParcelFileDescriptor.open(new File(WinPaths.map(file.getPath())), mode);
    }
}
