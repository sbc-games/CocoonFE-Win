package cocoon.host;

import org.junit.runners.model.FrameworkMethod;
import org.junit.runners.model.InitializationError;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.internal.AndroidSandbox;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;
import org.robolectric.internal.bytecode.Sandbox;

/**
 * Runtime configuration for running Cocoon's translated bytecode.
 *
 * Robolectric normally leaves kotlin.* to the host JVM. Cocoon ships its own
 * (R8-minified) Kotlin runtime that is tightly linked with the app's classes, so it
 * must live in the same sandbox class loader as the rest of the app.
 */
public class CocoonRunner extends RobolectricTestRunner {
    public CocoonRunner(Class<?> testClass) throws InitializationError { super(testClass); }

    @Override
    protected InstrumentationConfiguration createClassLoaderConfig(FrameworkMethod method) {
        InstrumentationConfiguration.Builder b =
                new InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method));
        b.packagesToNotAcquire.removeIf(p -> p.startsWith("kotlin"));
        b.classesToNotAcquire.removeIf(c -> c.startsWith("kotlin"));
        // The media engine and FFmpeg (native libraries) live once in the host JVM, outside the
        // sandbox; the Android-facing shadows call into them.
        b.doNotAcquirePackage("cocoon.media");
        b.doNotAcquirePackage("org.bytedeco");
        return b.build();
    }

    /**
     * Like a real device, install the manifest's content providers (androidx.startup's
     * InitializationProvider, FileProvider, ...) after attachBaseContext and before
     * Application.onCreate.
     */
    @Override
    protected void beforeTest(Sandbox sandbox, FrameworkMethod method, java.lang.reflect.Method bootstrapped)
            throws Throwable {
        Object env = ((AndroidSandbox) sandbox).getTestEnvironment();
        env.getClass().getMethod("setInstallContentProviders", boolean.class).invoke(env, true);
        // Device storage must be in place before the app starts (Application.onCreate reads it).
        java.nio.file.Path storage = cocoon.host.storage.WinStorage.init();
        DeviceFiles.prepareBeforeBoot();
        Class<?> se = sandbox.getRobolectricClassLoader().loadClass("org.robolectric.shadows.ShadowEnvironment");
        se.getMethod("setExternalStorageDirectory", java.nio.file.Path.class).invoke(null, storage);
        se.getMethod("setExternalStorageState", String.class).invoke(null, "mounted");
        super.beforeTest(sandbox, method, bootstrapped);
    }
}
