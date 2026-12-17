package cocoon.host.storage;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.DosFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The device's external-storage documents provider ({@code com.android.externalstorage.documents},
 * what Android's Files app serves), backed by the Windows file system. Document ids follow
 * {@link WinStorage}: {@code primary:C/Users/me/Games} is {@code C:\Users\me\Games}.
 */
public final class WinDocumentsProvider extends DocumentsProvider {
    public static final String AUTHORITY = "com.android.externalstorage.documents";

    private static final String[] ROOT_COLUMNS = {
        Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_DOCUMENT_ID,
        Root.COLUMN_AVAILABLE_BYTES, Root.COLUMN_CAPACITY_BYTES,
    };
    private static final String[] DOC_COLUMNS = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE,
    };

    @Override public boolean onCreate() { return true; }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : ROOT_COLUMNS);
        File root = WinStorage.root().toFile();
        c.newRow()
                .add(Root.COLUMN_ROOT_ID, WinStorage.VOLUME)
                .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD)
                .add(Root.COLUMN_TITLE, "This PC")
                .add(Root.COLUMN_DOCUMENT_ID, WinStorage.VOLUME + ":")
                .add(Root.COLUMN_AVAILABLE_BYTES, root.getUsableSpace())
                .add(Root.COLUMN_CAPACITY_BYTES, root.getTotalSpace());
        return c;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DOC_COLUMNS);
        File f = file(documentId);
        if (!f.exists()) throw new FileNotFoundException("Missing file for " + documentId + " at " + f);
        addRow(c, documentId, f);
        return c;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DOC_COLUMNS);
        File parent = file(parentDocumentId);
        boolean atRoot = parent.toPath().toAbsolutePath().normalize().equals(WinStorage.root());
        if (atRoot) {
            for (File drive : File.listRoots()) addRow(c, WinStorage.docIdFor(drive), drive);
        }
        File[] kids = parent.listFiles();
        if (kids == null) return c;
        Arrays.sort(kids, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        for (File k : kids) {
            if (atRoot && WinStorage.isLink(k)) continue;     // drive junctions, listed above
            if (hiddenSystem(k)) continue;                    // $Recycle.Bin, legacy profile junctions
            if (k.toPath().toAbsolutePath().normalize().equals(WinStorage.root())) continue; // no loops
            addRow(c, WinStorage.docIdFor(k), k);
        }
        return c;
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        File f = file(documentId);
        int m = ParcelFileDescriptor.parseMode(mode);
        if ((m & ParcelFileDescriptor.MODE_CREATE) != 0 && f.getParentFile() != null) f.getParentFile().mkdirs();
        if (f.isDirectory()) throw new FileNotFoundException(documentId + " is a directory");
        return ParcelFileDescriptor.open(f, m);
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName)
            throws FileNotFoundException {
        File parent = file(parentDocumentId);
        if (!parent.isDirectory()) throw new IllegalArgumentException("Parent is not a directory: " + parentDocumentId);
        boolean dir = Document.MIME_TYPE_DIR.equals(mimeType);
        String name = safeName(displayName);
        if (!dir) name = withExtension(name, mimeType);
        File f = unique(parent, name, dir);
        try {
            if (dir ? !f.mkdir() : !f.createNewFile()) throw new IOException("create failed");
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create " + f + ": " + e.getMessage());
        }
        return WinStorage.docIdFor(f);
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        File f = file(documentId);
        if (!f.exists()) throw new FileNotFoundException(documentId);
        if (!deleteTree(f)) throw new IllegalStateException("Failed to delete " + f);
    }

    @Override
    public void removeDocument(String documentId, String parentDocumentId) throws FileNotFoundException {
        deleteDocument(documentId);
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        File f = file(documentId);
        File target = new File(f.getParentFile(), safeName(displayName));
        if (target.getName().equals(f.getName())) return null;
        if (target.exists() && !target.getName().equalsIgnoreCase(f.getName())) {
            throw new IllegalStateException("Already exists: " + target);
        }
        try {
            Files.move(f.toPath(), target.toPath());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to rename " + f + ": " + e.getMessage());
        }
        return WinStorage.docIdFor(target);
    }

    @Override
    public String moveDocument(String sourceDocumentId, String sourceParentDocumentId, String targetParentDocumentId)
            throws FileNotFoundException {
        File src = file(sourceDocumentId);
        File dst = unique(file(targetParentDocumentId), src.getName(), src.isDirectory());
        try {
            Files.move(src.toPath(), dst.toPath());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to move " + src + ": " + e.getMessage());
        }
        return WinStorage.docIdFor(dst);
    }

    @Override
    public String copyDocument(String sourceDocumentId, String targetParentDocumentId) throws FileNotFoundException {
        File src = file(sourceDocumentId);
        File dst = unique(file(targetParentDocumentId), src.getName(), src.isDirectory());
        try {
            copyTree(src, dst);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to copy " + src + ": " + e.getMessage());
        }
        return WinStorage.docIdFor(dst);
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        String p = norm(parentDocumentId), d = norm(documentId);
        if (p.endsWith(":")) return d.startsWith(p);
        return d.equals(p) || d.startsWith(p + "/");
    }

    @Override
    public String getDocumentType(String documentId) throws FileNotFoundException {
        File f = file(documentId);
        if (!f.exists()) throw new FileNotFoundException(documentId);
        return mime(f);
    }

    @Override
    public DocumentsContract.Path findDocumentPath(String parentDocumentId, String childDocumentId)
            throws FileNotFoundException {
        String parent = parentDocumentId != null ? parentDocumentId : WinStorage.VOLUME + ":";
        if (!isChildDocument(parent, childDocumentId)) throw new FileNotFoundException(childDocumentId + " is not under " + parent);
        List<String> ids = new ArrayList<>();
        String id = norm(childDocumentId);
        String stop = norm(parent);
        while (true) {
            ids.add(0, id);
            if (id.equals(stop) || id.endsWith(":")) break;
            int slash = id.lastIndexOf('/');
            id = slash < 0 ? id.substring(0, id.indexOf(':') + 1) : id.substring(0, slash);
        }
        return new DocumentsContract.Path(parentDocumentId == null ? WinStorage.VOLUME : null, ids);
    }

    // ---- helpers ----

    private static String norm(String docId) {
        String s = docId.replace('\\', '/');
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        int colon = s.indexOf(':');
        // Windows paths are case-insensitive: compare document ids the same way.
        return colon < 0 ? s.toLowerCase(Locale.ROOT) : s.substring(0, colon + 1).toLowerCase(Locale.ROOT) + s.substring(colon + 1).toLowerCase(Locale.ROOT);
    }

    private static File file(String documentId) throws FileNotFoundException {
        File f = WinStorage.fileFor(documentId);
        if (f == null) throw new FileNotFoundException("Unknown volume in " + documentId);
        return f;
    }

    private void addRow(MatrixCursor c, String docId, File f) {
        boolean dir = f.isDirectory();
        boolean driveRoot = f.getParentFile() == null;
        String name = driveRoot ? "Local Disk (" + f.getPath().substring(0, 2) + ")" : f.getName();
        if (f.toPath().toAbsolutePath().normalize().equals(WinStorage.root())) name = "This PC";
        int flags = 0;
        if (dir) flags |= Document.FLAG_DIR_SUPPORTS_CREATE;
        else flags |= Document.FLAG_SUPPORTS_WRITE;
        if (!driveRoot) flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME
                | Document.FLAG_SUPPORTS_MOVE | Document.FLAG_SUPPORTS_COPY | Document.FLAG_SUPPORTS_REMOVE;
        c.newRow()
                .add(Document.COLUMN_DOCUMENT_ID, docId)
                .add(Document.COLUMN_MIME_TYPE, mime(f))
                .add(Document.COLUMN_DISPLAY_NAME, name)
                .add(Document.COLUMN_LAST_MODIFIED, f.lastModified())
                .add(Document.COLUMN_FLAGS, flags)
                .add(Document.COLUMN_SIZE, dir ? null : f.length());
    }

    static String mime(File f) {
        if (f.isDirectory()) return Document.MIME_TYPE_DIR;
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        if (dot < 0) return "application/octet-stream";
        String ext = n.substring(dot + 1).toLowerCase(Locale.ROOT);
        String t = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (t == null) t = URLConnection.guessContentTypeFromName(n);
        return t != null ? t : "application/octet-stream";
    }

    private static String withExtension(String name, String mimeType) {
        if (mimeType == null || name.contains(".")) return name;
        String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType);
        return ext != null ? name + "." + ext : name;
    }

    private static boolean hiddenSystem(File f) {
        try {
            DosFileAttributes a = Files.readAttributes(f.toPath(), DosFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return a.isHidden() && a.isSystem();
        } catch (IOException e) {
            return false;
        }
    }

    /** Windows rejects these in names; Android allows most of them. */
    private static String safeName(String n) {
        String s = n == null ? "" : n.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s.isEmpty() ? "untitled" : s;
    }

    /** "name", then "name (1)", "name (2)", ... like Android's providers. */
    private static File unique(File parent, String name, boolean dir) {
        File f = new File(parent, name);
        if (!f.exists()) return f;
        int dot = dir ? -1 : name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            f = new File(parent, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
    }

    private static boolean deleteTree(File f) {
        if (f.isDirectory() && !WinStorage.isLink(f)) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) if (!deleteTree(k)) return false;
        }
        return f.delete();
    }

    private static void copyTree(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            Files.createDirectories(dst.toPath());
            File[] kids = src.listFiles();
            if (kids != null) for (File k : kids) copyTree(k, new File(dst, k.getName()));
        } else {
            Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
        }
    }
}
