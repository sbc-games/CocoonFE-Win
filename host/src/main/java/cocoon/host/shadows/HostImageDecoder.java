package cocoon.host.shadows;

import android.content.res.AssetManager;
import android.graphics.ImageDecoder;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * android.graphics.ImageDecoder on the Windows native graphics runtime.
 *
 * The Windows build of the native runtime binds ImageDecoder's natives to the framework class
 * itself; Robolectric's default shadow sends them to a helper class that is not bound there
 * (UnsatisfiedLinkError). This shadow lets every native call through to the bound code.
 *
 * Decoding from a file descriptor is not supported by that code on Windows; it can decode from
 * memory. Sources backed by a file (files, file: and content: URIs: what Coil uses for
 * wallpapers and artwork) read the descriptor's bytes and decode those: the same image.
 */
@Implements(value = ImageDecoder.class, minSdk = 28, callNativeMethodsByDefault = true, isInAndroidSdk = false)
public class HostImageDecoder {
    private static volatile Method fromBytes;

    @Implementation(minSdk = 28)
    protected static ImageDecoder nCreate(FileDescriptor fd, long length, boolean preferAnimation, ImageDecoder.Source src)
            throws IOException {
        // Not closed: the source owns the descriptor. Reads from its current position, like the native code.
        FileInputStream in = new FileInputStream(fd);
        byte[] data = length >= 0 && length <= Integer.MAX_VALUE ? in.readNBytes((int) length) : in.readAllBytes();
        return fromBytes(data, preferAnimation, src);
    }

    /**
     * Images in the APK's resources and assets: the runtime's assets are not native asset
     * handles, so their bytes are decoded from memory (as Robolectric's own shadow does).
     */
    @Implementation(minSdk = 31)
    protected static ImageDecoder createFromAsset(AssetManager.AssetInputStream ais, boolean preferAnimation, ImageDecoder.Source src)
            throws IOException {
        return fromBytes(ais.readAllBytes(), preferAnimation, src);
    }

    @Implementation(minSdk = 28, maxSdk = 30)
    protected static ImageDecoder createFromAsset(AssetManager.AssetInputStream ais, ImageDecoder.Source src) throws IOException {
        return fromBytes(ais.readAllBytes(), false, src);
    }

    private static ImageDecoder fromBytes(byte[] data, boolean preferAnimation, ImageDecoder.Source src) throws IOException {
        try {
            Method m = fromBytes;
            if (m == null) {
                m = ImageDecoder.class.getDeclaredMethod("nCreate", byte[].class, int.class, int.class, boolean.class, ImageDecoder.Source.class);
                m.setAccessible(true);
                fromBytes = m;
            }
            return (ImageDecoder) m.invoke(null, data, 0, data.length, preferAnimation, src);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof IOException io) throw io;
            if (e.getCause() instanceof RuntimeException re) throw re;
            throw new IOException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IOException(e);
        }
    }
}
