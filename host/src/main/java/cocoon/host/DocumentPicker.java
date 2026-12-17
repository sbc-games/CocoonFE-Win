package cocoon.host;

import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import cocoon.host.storage.WinDocumentsProvider;
import cocoon.host.storage.WinStorage;
import java.io.File;
import java.io.IOException;
import java.util.Set;

/**
 * The system document picker (what DocumentsUI does on a device) as a Windows dialog.
 * Handles ACTION_OPEN_DOCUMENT_TREE / OPEN_DOCUMENT / GET_CONTENT / CREATE_DOCUMENT and answers
 * with content URIs of {@link WinDocumentsProvider}, granted and persistable like on a device.
 *
 * With no window (headless), -Dcocoon.pick=C:\path[;C:\other] answers instead (empty = cancel).
 */
final class DocumentPicker {
    private static final Set<String> ACTIONS = Set.of(Intent.ACTION_OPEN_DOCUMENT_TREE, Intent.ACTION_OPEN_DOCUMENT,
            Intent.ACTION_GET_CONTENT, Intent.ACTION_CREATE_DOCUMENT);

    private final HostWindow window;
    private boolean open;
    private File lastDir = new File(System.getProperty("user.home"));

    DocumentPicker(HostWindow window) { this.window = window; }

    static boolean handles(Intent i) { return i.getAction() != null && ACTIONS.contains(i.getAction()); }

    void request(Intent intent, Activity requester) {
        if (open) { System.out.println("[picker] already open"); return; }
        if (requester == null) { System.out.println("[picker] no activity to answer"); return; }
        String action = intent.getAction();
        int mode = Intent.ACTION_OPEN_DOCUMENT_TREE.equals(action) ? HostWindow.PICK_FOLDER
                : Intent.ACTION_CREATE_DOCUMENT.equals(action) ? HostWindow.PICK_SAVE : HostWindow.PICK_OPEN;
        boolean multiple = intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
        String title = switch (mode) {
            case HostWindow.PICK_FOLDER -> "Choose a folder for Cocoon";
            case HostWindow.PICK_SAVE -> "Save as";
            default -> "Open";
        };
        File initial = initialDir(intent);
        String suggested = intent.getStringExtra(Intent.EXTRA_TITLE);
        open = true;
        System.out.println("[picker] " + action + " from " + requester.getClass().getSimpleName() + ", start in " + initial);
        java.util.function.Consumer<File[]> done = files -> CocoonSession.mainQueue.add(() -> {
            open = false;
            deliver(intent, requester, files);
        });
        if (window == null) {
            String pick = System.getProperty("cocoon.pick", "");
            File[] files = pick.isBlank() ? null
                    : java.util.Arrays.stream(pick.split(";")).map(String::trim).map(File::new).toArray(File[]::new);
            done.accept(files);
            return;
        }
        window.choose(mode, initial, title, suggested, multiple, done);
    }

    private File initialDir(Intent intent) {
        Uri initial = intent.getParcelableExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri.class);
        if (initial != null && WinDocumentsProvider.AUTHORITY.equals(initial.getAuthority())) {
            try {
                String id = DocumentsContract.isTreeUri(initial) && !initial.getPath().contains("/document/")
                        ? DocumentsContract.getTreeDocumentId(initial) : DocumentsContract.getDocumentId(initial);
                File f = WinStorage.fileFor(id);
                while (f != null && !f.isDirectory()) f = f.getParentFile();
                if (f != null) return f;
            } catch (RuntimeException ignored) {}
        }
        return lastDir;
    }

    private void deliver(Intent request, Activity requester, File[] files) {
        if (requester.isDestroyed()) return;
        if (files == null || files.length == 0 || files[0] == null) {
            System.out.println("[picker] cancelled");
            shadowOf(requester).receiveResult(request, Activity.RESULT_CANCELED, null);
            return;
        }
        String action = request.getAction();
        Intent data = new Intent();
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
        try {
            if (Intent.ACTION_OPEN_DOCUMENT_TREE.equals(action)) {
                File dir = files[0];
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
                lastDir = dir;
                data.setData(DocumentsContract.buildTreeDocumentUri(WinDocumentsProvider.AUTHORITY, WinStorage.docIdFor(dir)));
                flags |= Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
            } else if (Intent.ACTION_CREATE_DOCUMENT.equals(action)) {
                File f = files[0];
                if (f.getParentFile() != null) f.getParentFile().mkdirs();
                if (!f.exists() && !f.createNewFile()) throw new IOException("cannot create " + f);
                lastDir = f.getParentFile();
                data.setData(DocumentsContract.buildDocumentUri(WinDocumentsProvider.AUTHORITY, WinStorage.docIdFor(f)));
            } else {
                ClipData clip = null;
                for (File f : files) {
                    Uri u = DocumentsContract.buildDocumentUri(WinDocumentsProvider.AUTHORITY, WinStorage.docIdFor(f));
                    if (data.getData() == null) data.setData(u);
                    if (clip == null) clip = ClipData.newRawUri(null, u); else clip.addItem(new ClipData.Item(u));
                }
                if (files.length > 1) data.setClipData(clip);
                lastDir = files[0].getParentFile();
            }
        } catch (IOException | IllegalArgumentException e) {
            System.out.println("[picker] " + e.getMessage());
            shadowOf(requester).receiveResult(request, Activity.RESULT_CANCELED, null);
            return;
        }
        data.addFlags(flags);
        System.out.println("[picker] " + files[0] + " -> " + data.getData());
        shadowOf(requester).receiveResult(request, Activity.RESULT_OK, data);
    }
}
