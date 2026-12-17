package cocoon.host.emulators;

import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import cocoon.host.storage.WinDocumentsProvider;
import cocoon.host.storage.WinStorage;
import cocoon.rt.HostDirs;
import cocoon.rt.WinPaths;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * Emulators on Windows, in place of the Android emulator apps Cocoon launches.
 *
 * Cocoon's platform catalogue names Android apps (info.cemu.cemu, dev.eden.eden_emulator, ...)
 * and the intent each one is started with. Here each of those packages is "installed" in the
 * package manager when the matching Windows emulator is on this PC, so Cocoon offers it exactly
 * as it would on a device, and the launch intent it sends is carried out by starting the
 * Windows program with the game file.
 *
 * The emulators are listed in {@code <data>\emulators.json}. It is written on first start from
 * the emulators found on this PC (see known-emulators.json) and can be edited: set "exe" to
 * where an emulator is, or change its command line. Delete the file to search again.
 */
public final class WindowsEmulators {
    /** One Windows emulator and the Android packages it stands in for. */
    public record Emulator(String id, String name, Path exe, List<String> args, List<String> packages) {}

    private final Map<String, Emulator> byPackage = new LinkedHashMap<>();

    private WindowsEmulators(List<Emulator> emulators) {
        for (Emulator e : emulators) for (String p : e.packages()) byPackage.putIfAbsent(p, e);
    }

    public static Path configFile() { return HostDirs.data().resolve("emulators.json"); }

    /** Reads emulators.json (searching this PC and writing it first if it does not exist). */
    public static WindowsEmulators load() {
        try {
            Path cfg = configFile();
            if (!Files.exists(cfg)) writeDetected(cfg);
            JSONObject doc = new JSONObject(Files.readString(cfg, StandardCharsets.UTF_8));
            if (findMissing(doc)) Files.writeString(cfg, doc.toString(2), StandardCharsets.UTF_8);
            JSONArray arr = doc.getJSONArray("emulators");
            List<Emulator> found = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String exe = o.optString("exe", "");
                if (exe.isEmpty()) continue;
                Path p = Path.of(exe);
                if (!Files.isRegularFile(p)) {
                    System.out.println("[emulators] " + o.optString("name") + ": " + exe + " not found");
                    continue;
                }
                found.add(new Emulator(o.getString("id"), o.optString("name", o.getString("id")), p,
                        strings(o.getJSONArray("args")), strings(o.getJSONArray("packages"))));
                System.out.println("[emulators] " + o.optString("name") + " = " + p);
            }
            return new WindowsEmulators(found);
        } catch (IOException | JSONException e) {
            System.out.println("[emulators] could not read " + configFile() + ": " + e);
            return new WindowsEmulators(List.of());
        }
    }

    // ---- Finding emulators on this PC -------------------------------------------------------

    private static JSONObject known() throws IOException, JSONException {
        try (InputStream in = WindowsEmulators.class.getResourceAsStream("known-emulators.json")) {
            if (in == null) throw new IOException("known-emulators.json missing from the host");
            return new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static void writeDetected(Path cfg) throws IOException, JSONException {
        JSONObject known = known();
        JSONArray list = known.getJSONArray("emulators");
        Map<String, String> wanted = new LinkedHashMap<>();   // lower-case exe name -> first emulator id wanting it
        for (int i = 0; i < list.length(); i++) {
            JSONArray names = list.getJSONObject(i).getJSONArray("exe");
            for (int j = 0; j < names.length(); j++) wanted.putIfAbsent(names.getString(j).toLowerCase(Locale.ROOT), "");
        }
        Map<String, Path> found = search(wanted.keySet());
        JSONArray out = new JSONArray();
        for (int i = 0; i < list.length(); i++) {
            JSONObject k = list.getJSONObject(i);
            String exe = "";
            JSONArray names = k.getJSONArray("exe");
            for (int j = 0; j < names.length() && exe.isEmpty(); j++) {
                Path p = found.get(names.getString(j).toLowerCase(Locale.ROOT));
                if (p != null) exe = p.toString();
            }
            JSONObject e = new JSONObject();
            e.put("id", k.getString("id"));
            e.put("name", k.getString("name"));
            e.put("exe", exe);
            e.put("args", k.getJSONArray("args"));
            e.put("packages", k.getJSONArray("packages"));
            out.put(e);
        }
        JSONObject doc = new JSONObject();
        doc.put("format", 1);
        doc.put("comment", "Windows emulators Cocoon can launch. exe: the emulator program (empty: not on this PC). "
                + "args: its command line; {rom} is the game file, {core} the RetroArch core. packages: the Android "
                + "apps in Cocoon's catalogue it stands in for. Delete this file to search the PC again.");
        doc.put("emulators", out);
        Files.createDirectories(cfg.getParent());
        Files.writeString(cfg, doc.toString(2), StandardCharsets.UTF_8);
        System.out.println("[emulators] searched this PC, wrote " + cfg);
    }

    /**
     * Emulators installed after emulators.json was written: entries with no exe (or whose exe
     * is gone) are searched for again, and emulators the host learned about since are added.
     * An exe the user set by hand is kept while it exists. Returns true if doc changed.
     */
    private static boolean findMissing(JSONObject doc) throws IOException, JSONException {
        JSONArray list = known().getJSONArray("emulators");
        JSONArray have = doc.getJSONArray("emulators");
        Map<String, JSONObject> byId = new LinkedHashMap<>();
        for (int i = 0; i < have.length(); i++) byId.put(have.getJSONObject(i).getString("id"), have.getJSONObject(i));
        boolean changed = false;
        for (int i = 0; i < list.length(); i++) {
            JSONObject k = list.getJSONObject(i);
            if (byId.containsKey(k.getString("id"))) continue;
            JSONObject e = new JSONObject();
            e.put("id", k.getString("id")); e.put("name", k.getString("name")); e.put("exe", "");
            e.put("args", k.getJSONArray("args")); e.put("packages", k.getJSONArray("packages"));
            have.put(e); byId.put(k.getString("id"), e); changed = true;
        }
        Map<String, List<String>> exeNames = new LinkedHashMap<>();   // emulator id -> exe names (lower case)
        Set<String> wanted = new java.util.HashSet<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject k = list.getJSONObject(i);
            JSONObject e = byId.get(k.getString("id"));
            String exe = e.optString("exe", "");
            if (!exe.isEmpty() && Files.isRegularFile(Path.of(exe))) continue;
            List<String> names = new ArrayList<>();
            for (String n : strings(k.getJSONArray("exe"))) names.add(n.toLowerCase(Locale.ROOT));
            exeNames.put(k.getString("id"), names);
            wanted.addAll(names);
        }
        if (wanted.isEmpty()) return changed;
        long t0 = System.nanoTime();
        Map<String, Path> found = search(wanted);
        System.out.println("[emulators] looked for " + exeNames.size() + " missing emulators in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        for (Map.Entry<String, List<String>> m : exeNames.entrySet()) {
            for (String n : m.getValue()) {
                Path p = found.get(n);
                if (p == null) continue;
                byId.get(m.getKey()).put("exe", p.toString());
                System.out.println("[emulators] found " + byId.get(m.getKey()).optString("name") + " = " + p);
                changed = true;
                break;
            }
        }
        return changed;
    }

    /** Looks for the given exe names (lower case) in the usual places programs are kept. */
    private static Map<String, Path> search(Set<String> names) {
        String home = System.getProperty("user.home");
        String local = System.getenv("LOCALAPPDATA"), roaming = System.getenv("APPDATA");
        Map<Path, Integer> roots = new LinkedHashMap<>();
        for (String pf : new String[] {System.getenv("ProgramFiles"), System.getenv("ProgramFiles(x86)")}) if (pf != null) roots.put(Path.of(pf), 3);
        if (local != null) { roots.put(Path.of(local, "Programs"), 3); roots.put(Path.of(local), 2); }
        if (roaming != null) roots.put(Path.of(roaming), 2);
        for (String d : new String[] {"Downloads", "Desktop", "Documents", "Games", "Emulators", "scoop/apps", "OneDrive/Documents", "OneDrive/Desktop"}) {
            roots.put(Path.of(home, d), 4);
        }
        for (File drive : File.listRoots()) {
            roots.put(drive.toPath().resolve("Emulators"), 4);
            roots.put(drive.toPath().resolve("Games"), 3);
        }
        Path data = HostDirs.data();
        Map<String, Path> found = new LinkedHashMap<>();
        for (Map.Entry<Path, Integer> r : roots.entrySet()) {
            if (!Files.isDirectory(r.getKey())) continue;
            try {
                Files.walkFileTree(r.getKey(), EnumSet.noneOf(java.nio.file.FileVisitOption.class), r.getValue(), new SimpleFileVisitor<>() {
                    @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                        String n = dir.getFileName() == null ? "" : dir.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (dir.startsWith(data) || n.equals("node_modules") || n.equals(".git") || n.equals("windowsapps")) return FileVisitResult.SKIP_SUBTREE;
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        String n = f.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (a.isRegularFile() && names.contains(n)) found.putIfAbsent(n, f.toAbsolutePath());
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
                });
            } catch (IOException e) {
                // unreadable folder: skip it
            }
        }
        return found;
    }

    // ---- The package manager's view ---------------------------------------------------------

    /**
     * Installs each emulator's Android packages, with the activities Cocoon's catalogue starts
     * in them, so Cocoon sees the emulator as installed (getPackageInfo, launch intents).
     */
    public void install(Context app) {
        if (byPackage.isEmpty()) return;
        ShadowPackageManager spm = shadowOf(app.getPackageManager());
        Map<String, Set<String>> activities = catalogueActivities(app);
        Map<Emulator, BitmapDrawable> icons = new LinkedHashMap<>();
        Set<Emulator> listed = new LinkedHashSet<>();
        for (Map.Entry<String, Emulator> en : byPackage.entrySet()) {
            String pkg = en.getKey();
            Emulator emu = en.getValue();
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = pkg;
            ai.enabled = true;
            ai.nonLocalizedLabel = emu.name();
            ai.sourceDir = ai.publicSourceDir = emu.exe().toString();
            ai.dataDir = HostDirs.appData(pkg).toString();
            BitmapDrawable icon = icons.computeIfAbsent(emu, e -> exeIcon(app, e.exe()));
            // ApplicationInfo.loadIcon (what Cocoon's app list uses) resolves ai.icon through the
            // package manager's drawables, so the exe icon is registered under a resource id too.
            if (icon != null) ai.icon = ICON_RES;
            PackageInfo pi = new PackageInfo();
            pi.packageName = pkg;
            pi.versionName = emu.name() + " for Windows";
            pi.applicationInfo = ai;
            spm.installPackage(pi);
            Set<String> acts = activities.getOrDefault(pkg, new LinkedHashSet<>());
            if (acts.isEmpty()) acts.add(pkg + ".MainActivity");
            // One app-list entry per Windows emulator: only its first package is launchable;
            // the other names it answers to are installed so games for them still launch.
            boolean first = listed.add(emu);
            for (String a : acts) {
                ComponentName cn = new ComponentName(pkg, a);
                spm.addActivityIfNotPresent(cn);
                if (first) {
                    IntentFilter launcher = new IntentFilter(Intent.ACTION_MAIN);
                    launcher.addCategory(Intent.CATEGORY_LAUNCHER);
                    spm.addIntentFilterForActivity(cn, launcher);
                    first = false;
                }
            }
            if (icon != null) {
                spm.setApplicationIcon(pkg, icon);
                spm.addDrawableResolution(pkg, ICON_RES, icon);
            }
        }
        List<String> entries = new ArrayList<>();
        for (android.content.pm.ResolveInfo ri : app.getPackageManager().queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
            if (!byPackage.containsKey(ri.activityInfo.packageName)) continue;
            android.graphics.drawable.Drawable d = ri.activityInfo.applicationInfo.loadIcon(app.getPackageManager());
            entries.add(ri.activityInfo.packageName + (d instanceof BitmapDrawable bd && bd.getBitmap().getWidth() > 1
                    ? " (exe icon " + bd.getBitmap().getWidth() + "px)" : " (default icon)"));
        }
        System.out.println("[emulators] app list: " + entries);
        System.out.println("[emulators] installed " + byPackage.size() + " Android packages for " + new LinkedHashSet<>(byPackage.values()).size() + " Windows emulators");
    }

    /** Resource id the exe icon is registered under in each emulator package. */
    private static final int ICON_RES = 0x7f080001;

    private static final Pattern COMPONENT = Pattern.compile("-n\\s+([\\w.]+)/([\\w.$]+)");

    /** Activities the catalogue's launch commands name, by package (installed catalogue first). */
    private static Map<String, Set<String>> catalogueActivities(Context app) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        List<String> texts = new ArrayList<>();
        File updated = new File(app.getFilesDir(), "platform_catalogue/android.json");
        try {
            if (updated.isFile()) texts.add(Files.readString(updated.toPath(), StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
        try (InputStream in = app.getAssets().open("platform_catalogue/android.json")) {
            texts.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
        for (String t : texts) {
            Matcher m = COMPONENT.matcher(t.replace("\\n", "\n"));
            while (m.find()) {
                String pkg = m.group(1), cls = m.group(2);
                out.computeIfAbsent(pkg, k -> new LinkedHashSet<>()).add(cls.startsWith(".") ? pkg + cls : cls);
            }
        }
        return out;
    }

    /** The program's Windows icon, as the app icon. */
    private static BitmapDrawable exeIcon(Context app, Path exe) {
        try {
            if (java.awt.GraphicsEnvironment.isHeadless()) return null;
            // Largest size the exe has; the JDK throws when a size is missing (e.g. Cemu has no 256).
            javax.swing.Icon ic = null;
            for (int size : new int[]{256, 128, 96, 64, 48, 32}) {
                try {
                    ic = javax.swing.filechooser.FileSystemView.getFileSystemView().getSystemIcon(exe.toFile(), size, size);
                    if (ic != null && ic.getIconWidth() > 0) break;
                } catch (RuntimeException missingSize) {
                    ic = null;
                }
            }
            if (ic == null || ic.getIconWidth() <= 0) return null;
            int w = ic.getIconWidth(), h = ic.getIconHeight();
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            java.awt.Graphics2D g = img.createGraphics();
            ic.paintIcon(null, g, 0, 0);
            g.dispose();
            int[] px = img.getRGB(0, 0, w, h, null, 0, w);
            return new BitmapDrawable(app.getResources(), Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888));
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- Launching ----------------------------------------------------------------------------

    /** The Windows emulator an intent is for, or null. */
    public Emulator emulatorFor(Intent intent) {
        String pkg = intent.getComponent() != null ? intent.getComponent().getPackageName() : intent.getPackage();
        return pkg == null ? null : byPackage.get(pkg);
    }

    /** Extras emulators read the game from (Cocoon's catalogue), most specific first. */
    private static final String[] ROM_EXTRAS = {"ROM", "bootPath", "AutoStartFile", "uri", "rom_uri", "GamePath", "LaunchPath",
            "rom_path", "com.epsxe.ePSXe.isoName", "FILEPATH", "PATH"};

    /**
     * Starts the Windows emulator for an intent Cocoon sent to an Android emulator: with the
     * game file for a game launch, without one when the app itself is opened. Returns the
     * running program, or null if the intent names a game file that cannot be found.
     */
    public Process launch(Context app, Intent intent) throws IOException {
        Emulator emu = emulatorFor(intent);
        if (emu == null) return null;
        String rom = null;
        if (intent.getData() != null) rom = windowsPath(app, intent.getData().toString());
        Bundle ex = intent.getExtras();
        for (int i = 0; rom == null && ex != null && i < ROM_EXTRAS.length; i++) {
            Object v = ex.get(ROM_EXTRAS[i]);
            if (v != null) rom = windowsPath(app, v.toString());
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(emu.exe().toString());
        if (rom == null) {
            if (hasGameReference(intent)) {
                System.out.println("[emulators] " + emu.name() + ": game file not found for " + intent + " extras=" + (ex == null ? "{}" : ex.keySet()));
                return null;
            }
            // No game: the app itself was opened (launcher intent), as from Cocoon's app list.
            System.out.println("[emulators] open " + emu.name() + ": " + cmd);
            return new ProcessBuilder(cmd).directory(emu.exe().getParent().toFile())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        }
        String core = "";
        if (ex != null && ex.get("LIBRETRO") != null) {
            String lib = new File(ex.get("LIBRETRO").toString().replace('\\', '/')).getName();
            core = lib.replaceFirst("_libretro_android\\.so$", "").replaceFirst("_libretro\\.so$", "");
        }
        for (String a : emu.args()) cmd.add(a.replace("{rom}", rom).replace("{core}", core));
        System.out.println("[emulators] start " + emu.name() + ": " + cmd);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(emu.exe().getParent().toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
        return pb.start();
    }

    /** True if the intent names a game (data or a ROM extra), found or not. */
    private static boolean hasGameReference(Intent intent) {
        if (intent.getData() != null) return true;
        Bundle ex = intent.getExtras();
        if (ex == null) return false;
        for (String k : ROM_EXTRAS) if (ex.get(k) != null) return true;
        return false;
    }

    /**
     * The Windows file for a game reference in a launch intent: a document URI on the
     * device's storage, a file: URI, an Android path or a Windows path. Null if none of these
     * or the file does not exist.
     */
    static String windowsPath(Context app, String ref) {
        if (ref == null || ref.isBlank()) return null;
        File f = null;
        try {
            if (ref.startsWith("content://")) {
                Uri u = Uri.parse(ref);
                if (WinDocumentsProvider.AUTHORITY.equals(u.getAuthority()) && DocumentsContract.isDocumentUri(app, u)) {
                    f = WinStorage.fileFor(DocumentsContract.getDocumentId(u));
                } else if (WinDocumentsProvider.AUTHORITY.equals(u.getAuthority())) {
                    f = WinStorage.fileFor(DocumentsContract.getTreeDocumentId(u));
                }
            } else if (ref.startsWith("file:")) {
                String path = Uri.parse(ref).getPath();
                if (path != null) f = new File(WinPaths.map(path));
            } else {
                f = new File(WinPaths.map(ref));
            }
        } catch (RuntimeException e) {
            return null;
        }
        return f != null && f.exists() ? f.getAbsolutePath() : null;
    }

    private static List<String> strings(JSONArray a) throws JSONException {
        List<String> out = new ArrayList<>(a.length());
        for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        return out;
    }
}
