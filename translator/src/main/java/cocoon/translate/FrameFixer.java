package cocoon.translate;

import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;
import org.objectweb.asm.*;

/**
 * Rewrites every class in the translated app jar with freshly computed StackMapTable
 * frames so the HotSpot verifier accepts it. Method bodies, names and constants are
 * carried over unchanged; only verifier metadata (frames, max stack/locals) is rebuilt.
 *
 * Usage: FrameFixer <in.jar> <out.jar> <android.jar> [report.txt]
 */
public final class FrameFixer {
    record Info(String superName, String[] interfaces, boolean isInterface) {}
    static final Map<String, byte[]> app = new HashMap<>();
    static final Map<String, Info> hierarchy = new ConcurrentHashMap<>();
    static ZipFile androidJar;
    static FileSystem jrt;

    public static void main(String[] a) throws Exception {
        try (ZipFile in = new ZipFile(a[0])) {
            for (ZipEntry e : Collections.list(in.entries()))
                if (!e.isDirectory()) app.put(e.getName(), in.getInputStream(e).readAllBytes());
        }
        androidJar = new ZipFile(a[2]);
        jrt = FileSystems.getFileSystem(URI.create("jrt:/"));

        List<String> names = new ArrayList<>(app.keySet());
        Collections.sort(names);
        Map<String, byte[]> out = new ConcurrentHashMap<>();
        Queue<String> failures = new ConcurrentLinkedQueue<>();
        AtomicInteger n = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());
        for (String name : names) pool.submit(() -> {
            byte[] b = app.get(name);
            if (!name.endsWith(".class")) { out.put(name, b); return; }
            try {
                out.put(name, fix(b));
            } catch (Throwable t) {
                failures.add(name + " : " + t);
                out.put(name, b);
            }
            int c = n.incrementAndGet();
            if (c % 5000 == 0) System.out.println("  " + c + " classes");
        });
        pool.shutdown();
        pool.awaitTermination(1, TimeUnit.HOURS);

        try (ZipOutputStream zo = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(a[1])))) {
            for (String name : names) {
                zo.putNextEntry(new ZipEntry(name));
                zo.write(out.get(name));
                zo.closeEntry();
            }
        }
        System.out.println("frames recomputed: " + (n.get() - failures.size()) + ", left as-is: " + failures.size());
        if (a.length > 3) Files.write(Path.of(a[3]), failures);
    }

    static byte[] fix(byte[] b) {
        ClassReader cr = new ClassReader(b);
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override protected String getCommonSuperClass(String t1, String t2) { return common(t1, t2); }
        };
        // SKIP_FRAMES drops dex2jar's frames; they are all recomputed by the writer.
        cr.accept(new Fixups(cw, superCallInterfaces(cr)), ClassReader.SKIP_FRAMES);
        return cw.toByteArray();
    }

    /**
     * Bytecode-level fixups applied while rewriting:
     *  1. dex2jar emits calls to interface static/private methods as plain Methodrefs;
     *     the JVM needs InterfaceMethodrefs (IncompatibleClassChangeError otherwise).
     *  2. Path joining: on Android, new File(parent, "/abs/path") nests the absolute child
     *     under parent. On Windows an absolute child carries a drive ("C:\\..."), which makes
     *     the joined path invalid. The child string is passed through WinPaths.child(),
     *     which drops the drive so the result nests exactly as it does on Android.
     *  3. Android absolute paths ("/data/...", "/proc/...", "/sdcard/...") handed to file APIs
     *     go through WinPaths.map(), which places them in the device's folders on Windows.
     *     This covers java.io/java.nio and the Android framework APIs that open a file by path.
     *  4. The app sees Android paths: the text of a java.io.File's path (getPath(),
     *     getAbsolutePath(), toString(), string concatenation, ...) goes through
     *     WinPaths.unmap(), and Uri.fromFile() builds file:///storage/emulated/0/... URIs.
     *     A Windows path would otherwise end up in file: URIs with the drive where the
     *     authority goes (file://C:\...), which never load (theme wallpapers).
     */
    /**
     * Interfaces named by `invokespecial` (Iface.super.m() calls) that are not direct
     * superinterfaces of the class. Dex allows any superinterface; the JVM requires a direct
     * one. The class already implements them through inheritance, so listing them directly
     * leaves method resolution unchanged.
     */
    static Set<String> superCallInterfaces(ClassReader cr) {
        Set<String> direct = new HashSet<>(Arrays.asList(cr.getInterfaces()));
        String self = cr.getClassName();
        Set<String> extra = new LinkedHashSet<>();
        cr.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int a, String n, String d, String sg, String[] e) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(int op, String owner, String mn, String md, boolean itf) {
                        if (op == Opcodes.INVOKESPECIAL && !mn.equals("<init>") && !owner.equals(self)
                                && !owner.startsWith("[") && info(owner).isInterface() && !direct.contains(owner)) {
                            extra.add(owner);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        return extra;
    }

    static final class Fixups extends ClassVisitor {
        final Set<String> extraInterfaces;
        Fixups(ClassVisitor cv, Set<String> extraInterfaces) { super(Opcodes.ASM9, cv); this.extraInterfaces = extraInterfaces; }
        @Override public void visit(int v, int acc, String name, String sig, String sup, String[] itfs) {
            if (!extraInterfaces.isEmpty()) {
                List<String> all = new ArrayList<>(Arrays.asList(itfs == null ? new String[0] : itfs));
                all.addAll(extraInterfaces);
                itfs = all.toArray(new String[0]);
            }
            super.visit(v, acc, name, sig, sup, itfs);
        }
        @Override public MethodVisitor visitMethod(int acc, String name, String desc, String sig, String[] exc) {
            return new MethodVisitor(Opcodes.ASM9, super.visitMethod(acc, name, desc, sig, exc)) {
                @Override public void visitMethodInsn(int op, String owner, String mname, String mdesc, boolean itf) {
                    if ((op == Opcodes.INVOKESTATIC || op == Opcodes.INVOKESPECIAL) && !owner.startsWith("[")) {
                        boolean isItf = info(owner).isInterface();
                        if (isItf != itf && bytes(owner) != null) itf = isItf;
                    }
                    pathArguments(op, owner, mname, mdesc);
                    if (replaced(op, owner, mname, mdesc)) return;
                    super.visitMethodInsn(op, owner, mname, mdesc, itf);
                    // The app sees Android paths: a File's path text is given in Android form.
                    if (op == Opcodes.INVOKEVIRTUAL && UNMAP_RESULT.contains(owner + "." + mname + mdesc)) call("unmap");
                }

                private void call(String m) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, "cocoon/rt/WinPaths", m, "(Ljava/lang/String;)Ljava/lang/String;", false);
                }

                /**
                 * 5. The app sees Android paths, so it also sees Android's name separator: '/'.
                 *    With Windows' '\' a check like canonical(child).startsWith(canonical(dir) + File.separator)
                 *    (the theme and asset ZIP install guards) never holds for paths given in Android form.
                 */
                @Override public void visitFieldInsn(int op, String owner, String fname, String fdesc) {
                    if (op == Opcodes.GETSTATIC && owner.equals("java/io/File")) {
                        if (fname.equals("separator")) { super.visitLdcInsn("/"); return; }
                        if (fname.equals("separatorChar")) { super.visitIntInsn(Opcodes.BIPUSH, '/'); return; }
                    }
                    super.visitFieldInsn(op, owner, fname, fdesc);
                }

                /** Maps path strings on the operand stack just before a file API consumes them. */
                private void pathArguments(int op, String owner, String mname, String mdesc) {
                    String key = owner + "." + mname + mdesc;
                    if (MAP_TOP.contains(key)) call("map");
                    else if (MAP_SECOND.contains(key)) { super.visitInsn(Opcodes.SWAP); call("map"); super.visitInsn(Opcodes.SWAP); }
                    else if (op == Opcodes.INVOKESPECIAL) {
                        if (key.equals("java/io/File.<init>(Ljava/lang/String;Ljava/lang/String;)V")) {
                            call("child");
                            super.visitInsn(Opcodes.SWAP); call("map"); super.visitInsn(Opcodes.SWAP);
                        } else if (key.equals("java/io/File.<init>(Ljava/io/File;Ljava/lang/String;)V")) call("child");
                    }
                }

                /**
                 * Calls whose result or argument is replaced instead of passed through. Returns
                 * true when the original instruction was replaced.
                 */
                private boolean replaced(int op, String owner, String mname, String mdesc) {
                    String key = owner + "." + mname + mdesc;
                    if (key.equals("android/net/Uri.fromFile(Ljava/io/File;)Landroid/net/Uri;")) {
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, "cocoon/rt/AndroidUris", "fromFile", mdesc, false);
                        return true;
                    }
                    if (op == Opcodes.INVOKEVIRTUAL && STRINGIFY.contains(key)) {
                        // Text of an object that may be a java.io.File: the Android form of its path.
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, "cocoon/rt/WinPaths", "str", "(Ljava/lang/Object;)Ljava/lang/String;", false);
                        super.visitMethodInsn(op, owner, mname, mdesc.replace("(Ljava/lang/Object;)", "(Ljava/lang/String;)"), false);
                        return true;
                    }
                    if (op == Opcodes.INVOKESTATIC && key.equals("java/lang/String.valueOf(Ljava/lang/Object;)Ljava/lang/String;")) {
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, "cocoon/rt/WinPaths", "str", "(Ljava/lang/Object;)Ljava/lang/String;", false);
                        return true;
                    }
                    return false;
                }
            };
        }
    }

    /** java.io.File methods that return its path as text; the result goes through WinPaths.unmap(). */
    static final Set<String> UNMAP_RESULT = Set.of(
            "java/io/File.getPath()Ljava/lang/String;",
            "java/io/File.getAbsolutePath()Ljava/lang/String;",
            "java/io/File.getCanonicalPath()Ljava/lang/String;",
            "java/io/File.getParent()Ljava/lang/String;",
            "java/io/File.toString()Ljava/lang/String;");
    /** Appending an object as text (string templates, concatenation): a File appends its Android path. */
    static final Set<String> STRINGIFY = Set.of(
            "java/lang/StringBuilder.append(Ljava/lang/Object;)Ljava/lang/StringBuilder;",
            "java/lang/StringBuffer.append(Ljava/lang/Object;)Ljava/lang/StringBuffer;");
    /** File APIs whose last argument is a path string. */
    static final Set<String> MAP_TOP = Set.of(
            "java/io/File.<init>(Ljava/lang/String;)V",
            "java/io/FileInputStream.<init>(Ljava/lang/String;)V",
            "java/io/FileOutputStream.<init>(Ljava/lang/String;)V",
            "java/io/FileReader.<init>(Ljava/lang/String;)V",
            "java/io/FileWriter.<init>(Ljava/lang/String;)V",
            "java/io/PrintWriter.<init>(Ljava/lang/String;)V",
            "java/io/PrintStream.<init>(Ljava/lang/String;)V",
            "java/util/zip/ZipFile.<init>(Ljava/lang/String;)V",
            // Android framework APIs that open a file by path (the app's API surface).
            "android/graphics/BitmapFactory.decodeFile(Ljava/lang/String;)Landroid/graphics/Bitmap;",
            "android/graphics/Typeface.createFromFile(Ljava/lang/String;)Landroid/graphics/Typeface;",
            "android/media/ExifInterface.<init>(Ljava/lang/String;)V",
            "android/media/MediaExtractor.setDataSource(Ljava/lang/String;)V",
            "android/media/MediaMetadataRetriever.setDataSource(Ljava/lang/String;)V",
            "android/media/MediaPlayer.setDataSource(Ljava/lang/String;)V",
            "android/os/StatFs.<init>(Ljava/lang/String;)V",
            "android/system/Os.readlink(Ljava/lang/String;)Ljava/lang/String;",
            "android/system/Os.stat(Ljava/lang/String;)Landroid/system/StructStat;");
    /** File APIs taking (path string, one more single-slot argument). */
    static final Set<String> MAP_SECOND = Set.of(
            "android/graphics/BitmapFactory.decodeFile(Ljava/lang/String;Landroid/graphics/BitmapFactory$Options;)Landroid/graphics/Bitmap;",
            "android/media/MediaMuxer.<init>(Ljava/lang/String;I)V",
            "android/media/SoundPool.load(Ljava/lang/String;I)I",
            "android/system/Os.chmod(Ljava/lang/String;I)V",
            "java/io/FileOutputStream.<init>(Ljava/lang/String;Z)V",
            "java/io/FileWriter.<init>(Ljava/lang/String;Z)V",
            "java/io/FileReader.<init>(Ljava/lang/String;Ljava/nio/charset/Charset;)V",
            "java/io/FileWriter.<init>(Ljava/lang/String;Ljava/nio/charset/Charset;)V",
            "java/io/RandomAccessFile.<init>(Ljava/lang/String;Ljava/lang/String;)V",
            "java/io/PrintWriter.<init>(Ljava/lang/String;Ljava/lang/String;)V",
            "java/io/PrintStream.<init>(Ljava/lang/String;Ljava/lang/String;)V",
            "java/nio/file/Paths.get(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
            "java/nio/file/Path.of(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;");

    static Info info(String n) {
        return hierarchy.computeIfAbsent(n, k -> {
            byte[] b = bytes(k);
            if (b == null) return new Info("java/lang/Object", new String[0], false);
            ClassReader r = new ClassReader(b);
            return new Info(r.getSuperName(), r.getInterfaces(), (r.getAccess() & Opcodes.ACC_INTERFACE) != 0);
        });
    }

    static byte[] bytes(String n) {
        String f = n + ".class";
        byte[] b = app.get(f);
        if (b != null) return b;
        try {
            ZipEntry e = androidJar.getEntry(f);
            if (e != null) try (InputStream s = androidJar.getInputStream(e)) { return s.readAllBytes(); }
            for (Path mod : Files.newDirectoryStream(jrt.getPath("/modules"))) {
                Path p = mod.resolve(f);
                if (Files.exists(p)) return Files.readAllBytes(p);
            }
        } catch (IOException ignored) {}
        return null;
    }

    static boolean assignable(String to, String from) {  // is `from` a subtype of `to`
        Deque<String> q = new ArrayDeque<>(List.of(from));
        Set<String> seen = new HashSet<>();
        while (!q.isEmpty()) {
            String c = q.pop();
            if (c == null || !seen.add(c)) continue;
            if (c.equals(to)) return true;
            Info i = info(c);
            if (i.superName() != null) q.push(i.superName());
            for (String s : i.interfaces()) q.push(s);
        }
        return false;
    }

    static String common(String a, String b) {
        if (assignable(a, b)) return a;
        if (assignable(b, a)) return b;
        if (info(a).isInterface() || info(b).isInterface()) return "java/lang/Object";
        String c = a;
        do { c = info(c).superName(); } while (c != null && !assignable(c, b));
        return c == null ? "java/lang/Object" : c;
    }
}
