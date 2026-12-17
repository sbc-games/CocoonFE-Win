package cocoon.host.storage;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;

/**
 * Android shared storage on the Windows file system.
 *
 * Android's primary shared storage ({@code /storage/emulated/0}, the "primary" volume) is the
 * folder {@code <data>/storage/emulated/0}. Inside it, {@code C}, {@code D}, ... are directory
 * junctions to the Windows drives, so one path means the same file both through the Storage
 * Access Framework and through plain file I/O:
 *
 * <pre>
 *   SAF document id   primary:C/Users/me/Games
 *   Android path      /storage/emulated/0/C/Users/me/Games   (Environment.getExternalStorageDirectory() + "/C/...")
 *   Windows path      C:\Users\me\Games
 * </pre>
 *
 * Other top-level names ({@code Download}, {@code Android/data/...}) are ordinary folders in
 * the storage root, the way they are on a device.
 */
public final class WinStorage {
    public static final String VOLUME = "primary";

    private WinStorage() {}

    /** Creates the storage root and one junction per Windows drive. Returns the root. */
    public static synchronized Path init() throws IOException {
        Path root = root();
        Files.createDirectories(root);
        for (File drive : File.listRoots()) {
            String letter = drive.getPath().substring(0, 1).toUpperCase(Locale.ROOT);
            Path link = root.resolve(letter);
            if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), letter + ":\\")
                        .redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes());
                if (p.waitFor() != 0) System.out.println("[storage] junction " + letter + ": failed: " + out.trim());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        System.out.println("[storage] /storage/emulated/0 = " + root);
        return root;
    }

    public static Path root() { return cocoon.rt.HostDirs.storage(); }

    private static boolean isDriveSegment(String s) {
        return s.length() == 1 && Character.isLetter(s.charAt(0));
    }

    /** Windows file for a document id ({@code primary:<path>}), or null if not on this volume. */
    public static File fileFor(String docId) {
        int colon = docId.indexOf(':');
        String vol = colon < 0 ? docId : docId.substring(0, colon);
        if (!VOLUME.equalsIgnoreCase(vol)) return null;
        String rel = colon < 0 ? "" : docId.substring(colon + 1);
        rel = rel.replace('\\', '/');
        while (rel.startsWith("/")) rel = rel.substring(1);
        while (rel.endsWith("/")) rel = rel.substring(0, rel.length() - 1);
        if (rel.isEmpty()) return root().toFile();
        int slash = rel.indexOf('/');
        String first = slash < 0 ? rel : rel.substring(0, slash);
        if (isDriveSegment(first)) {
            String rest = slash < 0 ? "" : rel.substring(slash + 1).replace('/', '\\');
            return new File(first.toUpperCase(Locale.ROOT) + ":\\" + rest);
        }
        return root().resolve(rel.replace('/', File.separatorChar)).toFile();
    }

    /** Document id for a Windows file or folder (any drive, or inside the storage root). */
    public static String docIdFor(File f) {
        Path p = f.toPath().toAbsolutePath().normalize();
        Path root = root();
        if (p.startsWith(root)) {
            String rel = root.relativize(p).toString().replace('\\', '/');
            if (!rel.isEmpty()) {
                int slash = rel.indexOf('/');
                String first = slash < 0 ? rel : rel.substring(0, slash);
                if (isDriveSegment(first)) rel = first.toUpperCase(Locale.ROOT) + rel.substring(first.length());
            }
            return VOLUME + ":" + rel;
        }
        String s = p.toString();
        if (s.length() >= 2 && s.charAt(1) == ':') {
            String rest = s.substring(2).replace('\\', '/');
            while (rest.startsWith("/")) rest = rest.substring(1);
            while (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
            return VOLUME + ":" + Character.toUpperCase(s.charAt(0)) + (rest.isEmpty() ? "" : "/" + rest);
        }
        throw new IllegalArgumentException("not a local Windows path: " + f);
    }

    /** True for junctions/symlinks; listings skip them so a walk never loops through a drive link. */
    static boolean isLink(File f) {
        try {
            BasicFileAttributes a = Files.readAttributes(f.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isSymbolicLink() || a.isOther();
        } catch (IOException e) {
            return false;
        }
    }
}
