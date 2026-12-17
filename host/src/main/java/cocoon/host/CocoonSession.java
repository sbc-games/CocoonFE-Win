package cocoon.host;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.Canvas;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import java.io.File;
import java.io.FileOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;

import static org.robolectric.Shadows.shadowOf;

/**
 * One Cocoon session: the original Application and activities, running on the Android
 * framework, shown in a Windows window.
 *
 * System properties:
 *   cocoon.headless=true          no window; screenshots go to build/frames/
 *   cocoon.script="tap:x,y;wait:ms;key:ESCAPE;shot:name;quit"  scripted input (device px);
 *                                 intent:pkg/.Activity|data|EXTRA=value starts an activity from the app's top activity;
 *                                 "@file" reads the steps from a file
 *   cocoon.seconds=N              exit after N seconds (default: run until window closed)
 */
@RunWith(CocoonRunner.class)
@Config(sdk = 36, qualifiers = "w960dp-h540dp-land-xhdpi", shadows = {cocoon.host.shadows.HostSurfaceView.class, cocoon.host.shadows.HostDocumentsProvider.class,
        cocoon.host.shadows.HostContextImpl.class, cocoon.host.shadows.HostContentResolver.class, cocoon.host.shadows.HostParcelFileDescriptor.class, cocoon.host.shadows.HostImageDecoder.class,
        cocoon.host.media.HostMediaPlayer.class, cocoon.host.media.HostSoundPool.class,
        cocoon.host.media.HostAudioTrack.class, cocoon.host.media.HostMediaCodec.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class CocoonSession {
    private ActivityStack stack;
    private final cocoon.host.shadows.SurfaceManager surfaces = new cocoon.host.shadows.SurfaceManager();
    private HostWindow window;
    private long downTime;
    private final List<String[]> script = new ArrayList<>();
    private long scriptWaitUntil;
    private volatile long iterStart;
    private boolean appDrew;
    private DocumentPicker picker;
    private cocoon.host.emulators.WindowsEmulators emulators;
    /** The emulator process of the game being played, if any. */
    private Process game;
    private FrameRenderer shotRenderer;
    private static final boolean forceFullOnIdleTraversal = false;
    /** Work posted from other threads (e.g. picker results) to run on the Android main thread. */
    static final java.util.concurrent.ConcurrentLinkedQueue<Runnable> mainQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();

    @Test
    public void run() throws Exception {
        boolean headless = Boolean.getBoolean("cocoon.headless");
        long limitMs = Long.getLong("cocoon.seconds", 0) * 1000;
        String sc = System.getProperty("cocoon.script", "");
        // @file: the script is in a file (one step per line or ';'-separated), free of shell quoting.
        if (sc.startsWith("@")) sc = String.join(";", java.nio.file.Files.readAllLines(java.nio.file.Path.of(sc.substring(1))));
        for (String step : sc.split(";")) if (!step.isBlank()) script.add(step.trim().split(":", 2));

        // 60 Hz vsync, like a device display (Robolectric's default is about 1 ms).
        // Frames fire only as the host advances time (not by the vsync shim moving the clock).
        org.robolectric.shadows.ShadowChoreographer.setPaused(true);
        org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16));
        // Android shared storage = the Windows file system (see WinStorage), and the device's
        // documents provider + picker on top of it.
        java.nio.file.Path storage = cocoon.host.storage.WinStorage.root();
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageDirectory(storage);
        // The primary volume is also the user's first external directory (StorageManager's volume list).
        java.util.List<java.io.File> dirs = org.robolectric.util.ReflectionHelpers.getStaticField(org.robolectric.shadows.ShadowEnvironment.class, "externalDirs");
        if (!dirs.contains(storage.toFile())) dirs.add(0, storage.toFile());
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED);
        SystemServices.installDocumentsProvider();
        SystemServices.grantAllFilesAccess();
        cocoon.host.media.MediaCodecs.register();
        String selfTest = System.getProperty("cocoon.mediaSelfTest");
        if (selfTest != null) cocoon.host.media.MediaSelfTest.run(selfTest);
        DeviceFiles.prepareAfterBoot(RuntimeEnvironment.getApplication());
        emulators = cocoon.host.emulators.WindowsEmulators.load();
        emulators.install(RuntimeEnvironment.getApplication());
        stack = new ActivityStack(this::external);
        Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(RuntimeEnvironment.getApplication(), "rip.moth.cocoonshell.MainActivity");
        stack.launch(launch);

        View decor0 = stack.top().getWindow().getDecorView();
        int w = decor0.getWidth(), h = decor0.getHeight();
        if (!headless) window = new HostWindow("Cocoon", w, h);
        picker = new DocumentPicker(window);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);

        Thread mainThread = Thread.currentThread();
        Thread dog = new Thread(() -> {
            long reported = 0;
            while (true) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                long b = iterStart;
                if (b != 0 && System.nanoTime() - b > 5_000_000_000L && b != reported) {
                    reported = b;
                    System.out.println("[watchdog] main loop step stuck > 5s at:");
                    for (StackTraceElement e : mainThread.getStackTrace()) System.out.println("[watchdog]   " + e);
                }
            }
        }, "cocoon-watchdog");
        dog.setDaemon(true);
        dog.start();
        PerfStats perf = new PerfStats();
        if (window != null) window.stats = perf;
        FrameRenderer renderer = newRenderer(w, h, null);
        java.awt.Dimension wantRaster = null;
        long wantSince = 0;
        int[] packed = new int[w * h];
        boolean fullPending = true;
        long lastFull = 0;
        // Motion frames (see the render step): -Pcocoon.motionScale=1 turns them off.
        double motionScale = window == null ? 1 : Double.parseDouble(System.getProperty("cocoon.motionScale", "0.5"));
        FrameRenderer motion = null;
        boolean motionShown = false;
        double fullRasterMs = 0;
        long lastUiFrame = 0;
        // ViewRootImpl announces every traversal that follows an invalidate/requestLayout
        // (its draw pass itself is skipped: the runtime has no valid window surface).
        // Only re-rasterize when that happened.
        android.view.ViewTreeObserver.OnPreDrawListener onDraw = () -> { appDrew = true; perf.appFrame(); return true; };
        View observed = null;
        long start = System.nanoTime(), last = start, lastFrame = 0, lastLog = start, carryNs = 0;
        boolean running = true;
        while (running) {
            long now = System.nanoTime();
            iterStart = now;
            // Real elapsed time, capped: if a frame was slow, Android time slows down with it
            // instead of queuing ever more frames to catch up.
            carryNs += now - last;
            last = now;
            // (100 ms: a slow frame still moves animations at their real speed, a stall does not.)
            long elapsedMs = Math.min(100, carryNs / 1_000_000);
            carryNs = elapsedMs >= 100 ? 0 : carryNs - elapsedMs * 1_000_000;
            if (elapsedMs == 0) { Thread.sleep(1); continue; }
            // Advance Android time by real elapsed time and run everything that became due.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(elapsedMs));

            if (window != null) {
                HostWindow.Input in;
                while ((in = window.inputs.poll()) != null) {
                    if (in instanceof HostWindow.Close) running = false;
                    else dispatch(in);
                }
            }
            running &= runScript(bmp);
            mainThreadTasks();
            stack.pump();
            if (stack.isEmpty()) { System.out.println("[am] task empty, exiting"); break; }
            Activity top = stack.top();
            View decor = top.getWindow().getDecorView();
            surfaces.sync(decor);
            if (decor != observed) {
                if (observed != null && observed.getViewTreeObserver().isAlive()) observed.getViewTreeObserver().removeOnPreDrawListener(onDraw);
                decor.getViewTreeObserver().addOnPreDrawListener(onDraw);
                observed = decor;
                appDrew = true;
                fullPending = true;
                System.out.println("[render] window " + top.getClass().getSimpleName() + " hardwareAccelerated=" + decor.isHardwareAccelerated());
                if (window != null) window.setTitle("Cocoon - " + top.getClass().getSimpleName());
            }
            long androidDone = System.nanoTime();

            // Follow the window size (after it settles for 150 ms): raster at what is shown.
            if (window != null) {
                java.awt.Dimension want = window.rasterSize();
                if (want.width != renderer.fw || want.height != renderer.fh) {
                    if (!want.equals(wantRaster)) { wantRaster = want; wantSince = now; }
                    else if (now - wantSince > 150_000_000L) {
                        renderer.close();
                        renderer = newRenderer(w, h, want);
                        fullPending = true;
                        appDrew = true;
                    }
                }
            }

            // Motion frames: while the UI animates and a frame at window size takes longer than a
            // 60 Hz frame to raster, frames are rastered at a smaller size (the window scales them
            // up), so animations stay fluid; when the motion stops, one frame at full size follows.
            boolean animating = appDrew && now - lastUiFrame < 150_000_000L;
            boolean useMotion = motionScale < 1 && animating && fullRasterMs > 16 && underlays.isEmpty();
            boolean settle = !appDrew && motionShown && now - lastUiFrame > 150_000_000L;
            if (useMotion && (motion == null || motion.fw != Math.max(64, (int) (renderer.fw * motionScale)))) {
                if (motion != null) motion.close();
                motion = new FrameRenderer(w, h, Math.max(64, (int) (renderer.fw * motionScale)), Math.max(36, (int) (renderer.fh * motionScale)));
            }
            FrameRenderer active = useMotion ? motion : renderer;
            if (active == motion && !motionShown) fullPending = true;      // its frame is stale: paint all of it
            if (active == renderer && (motionShown || settle)) fullPending = true;
            // Surface layers (video): show each one's newest due frame.
            boolean videoNew = updateUnderlays(active);
            if ((appDrew || videoNew || settle) && now - lastFrame > 12_500_000L) {   // at most ~60 fps (the loop ticks every ~5 ms), only when something changed
                boolean uiChanged = appDrew;
                if (appDrew) lastUiFrame = now;
                appDrew = false;
                lastFrame = now;
                long r0 = System.nanoTime();
                // A traversal with no recorded dirty area (layout-only changes) gets a full repaint,
                // at most twice a second.
                boolean full = fullPending || (now - lastFull > 500_000_000L && forceFullOnIdleTraversal);
                if (active.render(decor, full, underlays, uiChanged || full)) {
                    if (full) { fullPending = false; lastFull = now; }
                    motionShown = active == motion;
                    if (active == renderer && active.lastDirtyFraction > 0.5) fullRasterMs = fullRasterMs * 0.7 + active.lastRasterMs * 0.3;
                    long r1 = System.nanoTime();
                    if (window != null) {
                        int n = active.fw * active.fh;
                        if (packed.length != n) packed = new int[n];
                        // Raw pixel copy (frames are opaque, so premultiplied == straight).
                        active.frame.copyPixelsToBuffer(java.nio.IntBuffer.wrap(packed));
                        packed = window.submit(packed, active.fw, active.fh);
                    }
                    perf.rendered((r1 - r0) / 1e6, (System.nanoTime() - r1) / 1e6, active.lastDirtyFraction, active.lastRecordMs, active.lastRasterMs);
                    perf.motion = motionShown;
                }
            }
            long end = System.nanoTime();
            perf.step((end - now) / 1e6, (androidDone - now) / 1e6, elapsedMs);
            if (end - lastLog > 2_000_000_000L) { lastLog = end; System.out.println("[perf] " + PerfStats.format(perf.snapshot()) + (perf.motion ? " | motion frames" : "")); }
            if (limitMs > 0 && (now - start) / 1_000_000 > limitMs) running = false;
            long spent = (end - now) / 1_000_000;
            if (spent < 4) Thread.sleep(4 - spent);
        }
        renderer.close();
        if (motion != null) motion.close();
        if (headless) { render(stack.top(), bmp); save(bmp, "final"); }
        stack.shutdown();
        if (window != null) window.dispose();
    }

    private final java.util.List<FrameRenderer.Underlay> underlays = new java.util.ArrayList<>();
    private final java.util.Map<cocoon.media.VideoLayer, FrameRenderer.Underlay> underlayOf = new java.util.IdentityHashMap<>();

    /** Places each live surface's layer and takes its newest due frame. True if a new frame arrived. */
    private boolean updateUnderlays(FrameRenderer r) {
        boolean changed = false;
        java.util.List<FrameRenderer.Underlay> now = new java.util.ArrayList<>();
        long clock = cocoon.media.VideoLayer.now();
        for (cocoon.host.shadows.HostSurfaceView s : surfaces.live()) {
            if (!s.holder().created()) continue;
            cocoon.media.VideoLayer layer = s.layer();
            FrameRenderer.Underlay u = underlayOf.computeIfAbsent(layer, k -> new FrameRenderer.Underlay());
            View v = s.view();
            int[] loc = new int[2];
            v.getLocationInWindow(loc);
            u.dst.set(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());
            r.toFrame(u.dst);
            boolean vis = v.isShown() && v.getGlobalVisibleRect(u.clip);
            if (vis) r.toFrame(u.clip);
            if (vis != u.visible) {
                changed = true;
                System.out.println("[surface] layer " + (vis ? "visible at " + u.dst.toShortString() + " clip " + u.clip.toShortString() : "hidden"));
            }
            u.visible = vis;
            layer.wantW = u.dst.width();
            layer.wantH = u.dst.height();
            cocoon.media.VideoLayer.Frame f = layer.take(clock);
            if (f != null) {
                if (u.bmp == null || u.bmp.getWidth() != f.w || u.bmp.getHeight() != f.h) {
                    u.bmp = android.graphics.Bitmap.createBitmap(f.w, f.h, android.graphics.Bitmap.Config.ARGB_8888);
                }
                f.px.rewind();
                u.bmp.copyPixelsFromBuffer(f.px);
                layer.recycle(f);
                changed = true;
                if (u.frames++ == 0) System.out.println("[surface] first video frame " + f.w + "x" + f.h + " shown=" + u.visible);
            }
            now.add(u);
        }
        if (now.size() != underlays.size()) changed = true;
        underlayOf.keySet().removeIf(l -> now.stream().noneMatch(u -> underlayOf.get(l) == u));
        underlays.clear();
        underlays.addAll(now);
        return changed;
    }

    /** Renderer for a w x h layout rastering at {@code size} (or a configured scale of device size). */
    private FrameRenderer newRenderer(int w, int h, java.awt.Dimension size) {
        int fw, fh;
        if (size != null) { fw = size.width; fh = size.height; }
        else {
            double scale = Double.parseDouble(System.getProperty("cocoon.renderScale", window != null ? "0.6667" : "1"));
            fw = Math.max(64, (int) Math.round(w * scale));
            fh = Math.max(36, (int) Math.round(h * scale));
        }
        FrameRenderer r = new FrameRenderer(w, h, fw, fh);
        shotRenderer = r;
        if (window != null) window.rasterLabel = fw + "x" + fh;
        return r;
    }

    private void mainThreadTasks() {
        Runnable r;
        while ((r = mainQueue.poll()) != null) {
            try { r.run(); } catch (Throwable t) { t.printStackTrace(); }
        }
    }

    private void render(Activity top, Bitmap bmp) {
        bmp.eraseColor(0xFF000000);
        if (top == null) return;
        top.getWindow().getDecorView().draw(new Canvas(bmp));
    }

    /** The frame exactly as the window receives it (raw copy into a TYPE_INT_RGB image). */
    private static void savePresented(FrameRenderer r, String name) throws Exception {
        int[] px = new int[r.fw * r.fh];
        r.frame.copyPixelsToBuffer(java.nio.IntBuffer.wrap(px));
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(r.fw, r.fh, java.awt.image.BufferedImage.TYPE_INT_RGB);
        img.getRaster().setDataElements(0, 0, r.fw, r.fh, px);
        File out = new File("build/frames/" + name + ".png");
        javax.imageio.ImageIO.write(img, "png", out);
        System.out.println("[shot] " + out.getAbsolutePath());
    }

    private static void save(Bitmap bmp, String name) throws Exception {
        File dir = new File("build/frames");
        dir.mkdirs();
        File out = new File(dir, name + ".png");
        try (FileOutputStream fo = new FileOutputStream(out)) { bmp.compress(Bitmap.CompressFormat.PNG, 100, fo); }
        System.out.println("[shot] " + out.getAbsolutePath());
    }

    /** Intents for other apps: the document picker and emulators are bridged to Windows; others are logged. */
    private void external(Intent intent, Activity requester) {
        System.out.println("[external] " + intent + " extras=" + (intent.getExtras() == null ? "{}" : intent.getExtras().keySet()));
        if (DocumentPicker.handles(intent)) {
            if (picker == null) picker = new DocumentPicker(window);
            picker.request(intent, requester);
            return;
        }
        if (emulators.emulatorFor(intent) != null) launchEmulator(intent);
    }

    /**
     * A game launch: the Windows emulator runs in its own window while Cocoon is in the
     * background (paused and stopped, like on a device); when it exits Cocoon comes back.
     */
    private void launchEmulator(Intent intent) {
        if (game != null && game.isAlive()) {
            System.out.println("[emulators] a game is already running; not starting another");
            return;
        }
        Process p;
        try {
            p = emulators.launch(RuntimeEnvironment.getApplication(), intent);
        } catch (java.io.IOException e) {
            System.out.println("[emulators] could not start: " + e);
            return;
        }
        if (p == null) return;
        game = p;
        boolean backgrounded = stack.toBackground();
        if (window != null) window.setMinimized(true);
        p.onExit().thenRun(() -> mainQueue.add(() -> {
            System.out.println("[emulators] game exited (code " + p.exitValue() + ")");
            if (window != null) window.setMinimized(false);
            if (backgrounded) stack.toForeground();
        }));
    }

    private boolean runScript(Bitmap bmp) throws Exception {
        long t = SystemClock.uptimeMillis();
        while (!script.isEmpty() && t >= scriptWaitUntil) {
            String[] s = script.remove(0);
            String arg = s.length > 1 ? s[1] : "";
            switch (s[0]) {
                case "wait" -> scriptWaitUntil = t + Long.parseLong(arg);
                case "tap" -> {
                    String[] xy = arg.split(",");
                    float x = Float.parseFloat(xy[0]), y = Float.parseFloat(xy[1]);
                    dispatch(new HostWindow.Pointer(0, x, y, 0));
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60));
                    dispatch(new HostWindow.Pointer(1, x, y, 0));
                }
                case "key" -> {
                    int code = (int) java.awt.event.KeyEvent.class.getField("VK_" + arg).get(null);
                    dispatch(new HostWindow.Key(true, code, '\0', 0, 0));
                    dispatch(new HostWindow.Key(false, code, '\0', 0, 0));
                }
                case "shot" -> { stack.pump(); render(stack.top(), bmp); save(bmp, arg); if (shotRenderer != null) { save(shotRenderer.frame, arg + "_win"); savePresented(shotRenderer, arg + "_present"); } }
                case "intent" -> {   // intent:pkg/.Activity|data uri|EXTRA=value|... sent by the top activity like the app would
                    String[] parts = arg.split("\\|");
                    Intent i = new Intent().setComponent(android.content.ComponentName.unflattenFromString(parts[0]));
                    if (parts.length > 1 && !parts[1].isEmpty()) i.setData(android.net.Uri.parse(parts[1]));
                    for (int k = 2; k < parts.length; k++) {
                        int eq = parts[k].indexOf('=');
                        if (eq > 0) i.putExtra(parts[k].substring(0, eq), parts[k].substring(eq + 1));
                    }
                    System.out.println("[script] start " + i);
                    stack.top().startActivity(i);
                }
                case "dump" -> { stack.pump(); Diagnostics.dump(stack.top(), arg.isEmpty() ? "dump" : arg); }
                case "quit" -> { return false; }
                default -> System.out.println("[script] unknown step " + s[0]);
            }
        }
        return true;
    }

    private void dispatch(HostWindow.Input in) {
        Activity top = stack.top();
        if (top == null) return;
        long now = SystemClock.uptimeMillis();
        if (in instanceof HostWindow.Pointer p) {
            int action = switch (p.action()) { case 0 -> MotionEvent.ACTION_DOWN; case 1 -> MotionEvent.ACTION_UP; default -> MotionEvent.ACTION_MOVE; };
            if (action == MotionEvent.ACTION_DOWN) downTime = now;
            MotionEvent ev = MotionEvent.obtain(downTime, now, action, p.x(), p.y(), 0);
            ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            top.dispatchTouchEvent(ev);
            ev.recycle();
        } else if (in instanceof HostWindow.Wheel wh) {
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = 0; pp.toolType = MotionEvent.TOOL_TYPE_MOUSE;
            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = wh.x(); pc.y = wh.y();
            pc.setAxisValue(MotionEvent.AXIS_VSCROLL, -wh.amount());
            MotionEvent ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1,
                    new MotionEvent.PointerProperties[] {pp}, new MotionEvent.PointerCoords[] {pc},
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0);
            top.dispatchGenericMotionEvent(ev);
            ev.recycle();
        } else if (in instanceof HostWindow.Key k) {
            int code = KeyMap.toAndroid(k.awtCode());
            if (code == KeyEvent.KEYCODE_BACK) { if (!k.down()) stack.back(); return; }
            if (code == KeyEvent.KEYCODE_UNKNOWN) return;
            KeyEvent ev = new KeyEvent(now, now, k.down() ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, code, 0,
                    KeyMap.meta(k.modifiers()), -1, 0, 0, InputDevice.SOURCE_KEYBOARD);
            top.dispatchKeyEvent(ev);
        }
    }
}
