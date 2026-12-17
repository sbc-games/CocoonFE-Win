package cocoon.rt;

import java.nio.file.Path;

/**
 * Where the device's state lives on Windows. Everything is under one folder,
 * {@code -Dcocoon.data} (default {@code data} in the working directory):
 *
 * <pre>
 *   app\&lt;package&gt;        the app's private data (/data/user/0/&lt;package&gt;): settings, databases, files
 *   storage\emulated\0     shared storage (/storage/emulated/0, /sdcard); C, D, ... link to the drives
 *   root\                  the rest of the device file system (/data/misc, /proc, ...)
 * </pre>
 *
 * Plain Java: used both inside the Android runtime and by the launcher before it starts.
 */
public final class HostDirs {
    private HostDirs() {}

    public static Path data() { return Path.of(System.getProperty("cocoon.data", "data")).toAbsolutePath().normalize(); }
    public static Path appData(String pkg) { return data().resolve("app").resolve(pkg); }
    public static Path storage() { return data().resolve("storage").resolve("emulated").resolve("0"); }
    public static Path deviceRoot() { return data().resolve("root"); }
}
