package cocoon.host;

import android.content.Context;
import cocoon.rt.HostDirs;
import cocoon.rt.WinPaths;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Files the Android system itself provides, written into the device root (HostDirs.deviceRoot). */
final class DeviceFiles {
    private DeviceFiles() {}

    /** Before the app starts: per-boot identity. Each launch of the host is a boot. */
    static void prepareBeforeBoot() throws IOException {
        Path bootId = HostDirs.deviceRoot().resolve("proc/sys/kernel/random/boot_id");
        Files.createDirectories(bootId.getParent());
        Files.writeString(bootId, UUID.randomUUID() + "\n");
        repairFileUris();
    }

    private static final Pattern WINDOWS_FILE_URI = Pattern.compile("file://([A-Za-z]:[\\\\/][^<\"]*)");

    /**
     * Earlier builds of the port let the app see Windows paths, so it saved file: URIs such as
     * file://C:\...\storage\emulated\0/C/Users/... in its settings. The drive letter sits where
     * a URI's authority goes, so they never load (wallpapers). Rewrites them to the URIs the app
     * makes now, with the Android path: file:///storage/emulated/0/C/Users/...
     */
    private static void repairFileUris() throws IOException {
        Path apps = HostDirs.data().resolve("app");
        if (!Files.isDirectory(apps)) return;
        try (DirectoryStream<Path> pkgs = Files.newDirectoryStream(apps)) {
            for (Path pkg : pkgs) {
                Path prefs = pkg.resolve("shared_prefs");
                if (!Files.isDirectory(prefs)) continue;
                try (DirectoryStream<Path> xmls = Files.newDirectoryStream(prefs, "*.xml")) {
                    for (Path xml : xmls) {
                        String s = Files.readString(xml);
                        Matcher m = WINDOWS_FILE_URI.matcher(s);
                        if (!m.find()) continue;
                        String fixed = m.reset().replaceAll(r -> Matcher.quoteReplacement("file://" + WinPaths.unmap(r.group(1))));
                        Files.writeString(xml, fixed);
                        System.out.println("[storage] repaired file: URIs in " + xml.getFileName());
                    }
                }
            }
        }
    }

    /**
     * After the app exists. ART writes the app's reference profile
     * (/data/misc/profiles/ref/&lt;pkg&gt;/primary.prof) when it compiles the app with its
     * baseline profile. Here the JVM compiles the app's code as it runs, so there is no
     * separate compile step: the profile is in place from the start.
     */
    static void prepareAfterBoot(Context app) {
        Path ref = HostDirs.deviceRoot().resolve("data/misc/profiles/ref").resolve(app.getPackageName()).resolve("primary.prof");
        if (Files.exists(ref)) return;
        try (InputStream in = app.getAssets().open("dexopt/baseline.prof")) {
            Files.createDirectories(ref.getParent());
            Files.write(ref, in.readAllBytes());
        } catch (IOException e) {
            // No baseline profile in this APK: nothing to install.
        }
    }
}
