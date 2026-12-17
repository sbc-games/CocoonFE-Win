package cocoon.host.shadows;

import android.content.ContentResolver;
import android.content.Intent;
import android.content.UriPermission;
import android.net.Uri;
import cocoon.rt.HostDirs;
import cocoon.rt.WinPaths;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowContentResolver;

/**
 * Persisted URI permissions (ContentResolver.takePersistableUriPermission) survive restarts,
 * as on a device, where the system keeps them in /data/system/urigrants.xml. Here they are in
 * the device root's data/system/urigrants.txt, one "flags uri" line each.
 *
 * file: URIs carry Android paths (file:///storage/emulated/0/...); the framework opens them
 * with new FileInputStream(uri.getPath()), so they are placed on Windows here.
 */
@Implements(ContentResolver.class)
public class HostContentResolver extends ShadowContentResolver {
    private static boolean loaded;

    private static Path file() { return HostDirs.deviceRoot().resolve("data/system/urigrants.txt"); }

    private void load() {
        if (loaded) return;
        loaded = true;
        try {
            if (!Files.exists(file())) return;
            for (String line : Files.readAllLines(file(), StandardCharsets.UTF_8)) {
                int sp = line.indexOf(' ');
                if (sp <= 0) continue;
                super.takePersistableUriPermission(Uri.parse(line.substring(sp + 1).trim()), Integer.parseInt(line.substring(0, sp)));
            }
        } catch (IOException | RuntimeException e) {
            System.out.println("[storage] could not read " + file() + ": " + e);
        }
    }

    private void save() {
        List<String> lines = new ArrayList<>();
        for (UriPermission p : super.getPersistedUriPermissions()) {
            int flags = (p.isReadPermission() ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                    | (p.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
            lines.add(flags + " " + p.getUri());
        }
        try {
            Files.createDirectories(file().getParent());
            Files.write(file(), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("[storage] could not write " + file() + ": " + e);
        }
    }

    @Implementation
    @Override
    protected List<UriPermission> getPersistedUriPermissions() {
        load();
        return super.getPersistedUriPermissions();
    }

    @Implementation
    @Override
    protected void takePersistableUriPermission(Uri uri, int modeFlags) {
        load();
        super.takePersistableUriPermission(uri, modeFlags);
        save();
    }

    @Implementation
    @Override
    protected void releasePersistableUriPermission(Uri uri, int modeFlags) {
        load();
        super.releasePersistableUriPermission(uri, modeFlags);
        save();
    }

    private static boolean isFile(Uri uri) { return uri != null && ContentResolver.SCHEME_FILE.equals(uri.getScheme()) && uri.getPath() != null; }

    @Implementation
    @Override
    protected InputStream openInputStream(Uri uri) throws FileNotFoundException {
        if (isFile(uri)) return new FileInputStream(WinPaths.map(uri.getPath()));
        return super.openInputStream(uri);
    }

    @Implementation
    @Override
    protected OutputStream openOutputStream(Uri uri) throws FileNotFoundException {
        if (isFile(uri)) return new FileOutputStream(WinPaths.map(uri.getPath()));
        return super.openOutputStream(uri);
    }

    @Implementation
    @Override
    protected OutputStream openOutputStream(Uri uri, String mode) throws FileNotFoundException {
        if (isFile(uri)) return new FileOutputStream(WinPaths.map(uri.getPath()), mode.contains("a"));
        return super.openOutputStream(uri, mode);
    }
}
