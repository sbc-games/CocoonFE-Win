package cocoon.rt;

import java.io.File;

/**
 * Windows file-system support for translated app code. The translator routes the path
 * arguments of the app's file API calls through these methods.
 */
public final class WinPaths {
    private WinPaths() {}

    private static volatile String deviceRoot;    // Android "/" on Windows, no trailing separator
    private static volatile String[] storagePrefixes;
    private static volatile String storage;
    private static volatile String appRoot;      // parent of the apps' private data folders
    /** Apps' private data: /data/user/0/<pkg>, /data/data/<pkg>, /data/user_de/0/<pkg>. */
    private static final String[] APP_PREFIXES = {"/data/user_de/0/", "/data/user/0/", "/data/data/"};

    private static void init() {
        storage = strip(HostDirs.storage().toString());
        storagePrefixes = new String[] {"/storage/emulated/0", "/storage/self/primary", "/mnt/user/0/primary", "/mnt/sdcard", "/sdcard"};
        appRoot = strip(HostDirs.data().resolve("app").toString());
        deviceRoot = strip(HostDirs.deviceRoot().toString());
    }

    /**
     * Path argument of a file API. An Android absolute path ({@code /data/...}) has no drive;
     * on Windows it would mean the root of the current drive. It is placed in the device's
     * folders instead. A relative path is relative to "/", the working directory of an
     * Android app's process. Windows paths are returned unchanged.
     */
    public static String map(String p) {
        if (p == null || p.isEmpty()) return p;
        if (deviceRoot == null) init();
        String root = deviceRoot;
        char c0 = p.charAt(0);
        if (p.length() > 1 && p.charAt(1) == ':') return p;                    // Windows drive path
        if (c0 == '\\' && p.length() > 1 && p.charAt(1) == '\\') return p;   // UNC \\server\share
        // An Android process's working directory is "/": a relative path starts there.
        String u = (c0 == '/' || c0 == '\\' ? "" : "/") + p.replace('\\', '/');
        while (u.startsWith("//")) u = u.substring(1);
        // "/C:/Users/x" (a file: URI's path for a Windows file) is the Windows path C:\Users\x.
        if (u.length() >= 3 && Character.isLetter(u.charAt(1)) && u.charAt(2) == ':' && (u.length() == 3 || u.charAt(3) == '/')) {
            return u.charAt(1) + ":" + (u.length() == 3 ? "\\" : u.substring(3).replace('/', File.separatorChar));
        }
        for (String pre : storagePrefixes) {
            if (u.equals(pre) || u.startsWith(pre + "/")) {
                String rest = u.substring(pre.length());
                // /storage/emulated/0/C/... is drive C: (the storage root links each drive).
                if (rest.length() >= 2 && Character.isLetter(rest.charAt(1)) && (rest.length() == 2 || rest.charAt(2) == '/')) {
                    char d = Character.toUpperCase(rest.charAt(1));
                    if (new File(d + ":\\").exists()) return d + ":" + (rest.length() == 2 ? "\\" : rest.substring(2).replace('/', File.separatorChar));
                }
                return storage + rest.replace('/', File.separatorChar);
            }
        }
        for (String pre : APP_PREFIXES) {
            if (u.startsWith(pre) && u.length() > pre.length()) {
                String rest = u.substring(pre.length());
                int slash = rest.indexOf('/');
                String pkg = slash < 0 ? rest : rest.substring(0, slash);
                String tail = slash < 0 ? "" : rest.substring(slash);
                return strip(HostDirs.appData(pkg).toString()) + tail.replace('/', File.separatorChar);
            }
        }
        return root + u.replace('/', File.separatorChar);
    }

    /**
     * The Android form of a Windows path, which is what the app sees (File.getPath() and
     * friends): the device folders become /storage/emulated/0, /data/user/0/&lt;pkg&gt; and /,
     * and any other drive path C:\x becomes /storage/emulated/0/C/x (the drive link in shared
     * storage). map() turns each of these back into the same Windows file. Text that is not
     * an absolute Windows drive path is returned unchanged.
     */
    public static String unmap(String p) {
        if (p == null || p.length() < 3) return p;
        char c0 = p.charAt(0);
        if (!Character.isLetter(c0) || p.charAt(1) != ':' || (p.charAt(2) != '\\' && p.charAt(2) != '/')) return p;
        if (deviceRoot == null) init();
        String w = p.replace('/', '\\');
        String r;
        if ((r = under(w, storage)) != null) return "/storage/emulated/0" + r;
        if ((r = under(w, appRoot)) != null) return "/data/user/0" + r;
        if ((r = under(w, deviceRoot)) != null) return r.isEmpty() ? "/" : r;
        String rest = w.substring(2).replace('\\', '/');
        if (rest.equals("/")) rest = "";
        return "/storage/emulated/0/" + Character.toUpperCase(c0) + rest;
    }

    /** Text of an object as the app sees it: a File gives the Android form of its path. */
    public static String str(Object o) {
        if (o instanceof File f) return unmap(f.getPath());
        return String.valueOf(o);
    }

    /** "\\rest" with forward slashes ("" for base itself) if w is base or inside it, else null. */
    private static String under(String w, String base) {
        int n = base.length();
        if (!w.regionMatches(true, 0, base, 0, n)) return null;
        if (w.length() == n) return "";
        if (w.charAt(n) != '\\') return null;
        return w.substring(n).replace('\\', '/');
    }

    /**
     * Child argument of {@code new File(parent, child)}. Android (Unix) nests an absolute
     * child under the parent; on Windows an absolute child starts with a drive letter, which
     * would make the joined path invalid. Dropping the drive restores Android's result.
     */
    public static String child(String child) {
        if (child != null && child.length() >= 2 && child.charAt(1) == ':' && Character.isLetter(child.charAt(0))) {
            return child.substring(2);
        }
        return child;
    }

    private static String strip(String s) {
        while (s.length() > 3 && (s.endsWith("\\") || s.endsWith("/"))) s = s.substring(0, s.length() - 1);
        return s;
    }
}
