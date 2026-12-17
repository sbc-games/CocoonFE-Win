package cocoon.host;

import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.swing.*;

/**
 * The Windows window that shows the top Android activity. Pure presentation + input capture:
 * it never touches Android objects; input is queued for the Android main thread.
 */
final class HostWindow {
    /** Input events in device pixels, consumed on the Android main thread. */
    sealed interface Input permits Pointer, Wheel, Key, Close {}
    record Pointer(int action, float x, float y, long when) implements Input {}   // 0 down, 1 up, 2 move
    record Wheel(float x, float y, float amount, long when) implements Input {}
    record Key(boolean down, int awtCode, char ch, int modifiers, long when) implements Input {}
    record Close() implements Input {}

    final ConcurrentLinkedQueue<Input> inputs = new ConcurrentLinkedQueue<>();
    private final int devW, devH;
    /** Window copy of the device frame, owned by the UI thread. Written with setDataElements so
     *  Java2D keeps it as a managed image and scales it on the GPU. TYPE_INT_RGB matches the
     *  bitmap memory (Skia N32 on x86 = BGRA bytes = 0xAARRGGBB little-endian ints): copied raw. */
    private BufferedImage frame;
    /** Latest frame from the Android thread, handed over by swapping arrays (no copying under lock). */
    private final Object handoff = new Object();
    private int[] pending;
    private int pendingW, pendingH;
    private boolean pendingNew;
    private volatile boolean overlayOn = true;
    volatile PerfStats stats;
    volatile String rasterLabel = "";
    private final JFrame jf;
    private final JComponent canvas;

    HostWindow(String title, int devW, int devH) throws Exception {
        this.devW = devW; this.devH = devH;
        frame = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        final JFrame[] f = new JFrame[1];
        final JComponent[] c = new JComponent[1];
        SwingUtilities.invokeAndWait(() -> {
            c[0] = new JComponent() {
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g;
                    g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    Rectangle r = viewport();
                    g2.setColor(Color.BLACK);
                    g2.fillRect(0, 0, getWidth(), getHeight());
                    takePending();
                    g2.drawImage(frame, r.x, r.y, r.width, r.height, null);
                    if (overlayOn && stats != null) drawOverlay(g2);
                }
            };
            c[0].setPreferredSize(new Dimension(1280, 720));
            c[0].setFocusable(true);
            MouseAdapter m = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { if (SwingUtilities.isLeftMouseButton(e)) pointer(0, e); c[0].requestFocusInWindow(); }
                @Override public void mouseReleased(MouseEvent e) { if (SwingUtilities.isLeftMouseButton(e)) pointer(1, e); }
                @Override public void mouseDragged(MouseEvent e) { if (SwingUtilities.isLeftMouseButton(e)) pointer(2, e); }
                @Override public void mouseWheelMoved(MouseWheelEvent e) {
                    float[] p = toDevice(e.getX(), e.getY());
                    inputs.add(new Wheel(p[0], p[1], (float) e.getPreciseWheelRotation(), e.getWhen()));
                }
            };
            c[0].addMouseListener(m);
            c[0].addMouseMotionListener(m);
            c[0].addMouseWheelListener(m);
            c[0].addKeyListener(new KeyAdapter() {
                @Override public void keyPressed(KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_F3) { overlayOn = !overlayOn; c[0].repaint(); return; }
                    inputs.add(new Key(true, e.getKeyCode(), e.getKeyChar(), e.getModifiersEx(), e.getWhen()));
                }
                @Override public void keyReleased(KeyEvent e) { if (e.getKeyCode() == KeyEvent.VK_F3) return; inputs.add(new Key(false, e.getKeyCode(), e.getKeyChar(), e.getModifiersEx(), e.getWhen())); }
            });
            c[0].setFocusTraversalKeysEnabled(false);
            f[0] = new JFrame(title);
            f[0].setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            f[0].addWindowListener(new WindowAdapter() {
                @Override public void windowClosing(WindowEvent e) { inputs.add(new Close()); }
            });
            f[0].add(c[0]);
            f[0].pack();
            f[0].setLocationRelativeTo(null);
            // -Pcocoon.onTop=true: keep the window above other always-on-top windows.
            if (Boolean.getBoolean("cocoon.onTop")) f[0].setAlwaysOnTop(true);
            f[0].setVisible(true);
            c[0].requestFocusInWindow();
            new Timer(250, ev -> { if (overlayOn) c[0].repaint(); }).start();   // keep overlay live when idle
        });
        jf = f[0];
        canvas = c[0];
    }

    private void pointer(int action, MouseEvent e) {
        float[] p = toDevice(e.getX(), e.getY());
        inputs.add(new Pointer(action, p[0], p[1], e.getWhen()));
    }

    private Rectangle viewport() {
        int cw = canvas == null ? 1280 : canvas.getWidth(), ch = canvas == null ? 720 : canvas.getHeight();
        double s = Math.min(cw / (double) devW, ch / (double) devH);
        int w = (int) Math.round(devW * s), h = (int) Math.round(devH * s);
        return new Rectangle((cw - w) / 2, (ch - h) / 2, w, h);
    }

    private float[] toDevice(int x, int y) {
        Rectangle r = viewport();
        return new float[] {
            Math.max(0, Math.min(devW - 1, (x - r.x) * devW / (float) r.width)),
            Math.max(0, Math.min(devH - 1, (y - r.y) * devH / (float) r.height)) };
    }

    /**
     * Raster size the window can show 1:1: its device-shaped viewport in physical screen pixels
     * (includes Windows display scaling), never above the device frame size.
     */
    Dimension rasterSize() {
        Rectangle r = viewport();
        double scale = 1;
        GraphicsConfiguration gc = canvas.getGraphicsConfiguration();
        if (gc != null) scale = gc.getDefaultTransform().getScaleX();
        int w = (int) Math.min(devW, Math.round(r.width * scale));
        w = Math.max(64, w);
        int h = (int) Math.round(w * devH / (double) devW);
        return new Dimension(w, h);
    }

    /**
     * Hands a full fw x fh frame (Skia N32 pixels: 0xAARRGGBB ints) to the window. Returns an
     * array the caller can fill next time (the window's previous buffer), never the one passed in.
     */
    int[] submit(int[] px, int fw, int fh) {
        int[] spare;
        synchronized (handoff) {
            spare = pending;
            pending = px;
            pendingW = fw;
            pendingH = fh;
            pendingNew = true;
        }
        canvas.repaint();
        return spare != null && spare.length == px.length ? spare : new int[px.length];
    }

    /** UI thread: moves the newest submitted frame into the window image. */
    private void takePending() {
        int[] px;
        int fw, fh;
        synchronized (handoff) {
            if (!pendingNew) return;
            pendingNew = false;
            px = pending; fw = pendingW; fh = pendingH;
            // keep ownership while copying: the Android thread only ever gets back an array
            // through submit(), and it will receive this one only after the next submit.
            if (frame.getWidth() != fw || frame.getHeight() != fh) frame = new BufferedImage(fw, fh, BufferedImage.TYPE_INT_RGB);
            frame.getRaster().setDataElements(0, 0, fw, fh, px);
        }
    }

    private void drawOverlay(Graphics2D g) {
        PerfStats.Snapshot s = stats.snapshot();
        String[] lines = {
            String.format("FPS %.0f   app %.0f fps   speed %.0f%%", s.fps(), s.appFps(), s.speed() * 100),
            String.format("frame %.1f ms  (max %.0f ms)", s.frameAvg(), s.frameMax()),
            String.format("android %.1f ms   render %.1f ms   present %.1f ms", s.android(), s.render(), s.present()),
            String.format("  render = record %.1f ms + raster %.1f ms", s.record(), s.raster()),
            String.format("repainted %.0f%% of frame   raster %s", s.dirty() * 100, rasterLabel),
            "F3: hide",
        };
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 13));
        FontMetrics fm = g.getFontMetrics();
        int w = 0;
        for (String l : lines) w = Math.max(w, fm.stringWidth(l));
        int lh = fm.getHeight();
        g.setColor(new Color(0, 0, 0, 170));
        g.fillRoundRect(6, 6, w + 16, lh * lines.length + 10, 8, 8);
        for (int i = 0; i < lines.length; i++) {
            g.setColor(i == 0 ? (s.fps() >= 50 ? new Color(120, 255, 140) : s.fps() >= 25 ? new Color(255, 220, 90) : new Color(255, 110, 110)) : Color.WHITE);
            g.drawString(lines[i], 14, 10 + fm.getAscent() + i * lh);
        }
    }

    static final int PICK_FOLDER = 0, PICK_OPEN = 1, PICK_SAVE = 2;

    /** Windows file/folder dialog over this window; {@code done} gets the choice (null = cancel) on the UI thread. */
    void choose(int mode, File initial, String title, String suggestedName, boolean multiple,
            java.util.function.Consumer<File[]> done) {
        SwingUtilities.invokeLater(() -> {
            File[] out = null;
            try {
                if (!UIManager.getLookAndFeel().getClass().getName().equals(UIManager.getSystemLookAndFeelClassName())) {
                    UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
                }
                JFileChooser fc = new JFileChooser(initial);
                fc.setDialogTitle(title);
                fc.setFileSelectionMode(mode == PICK_FOLDER ? JFileChooser.DIRECTORIES_ONLY : JFileChooser.FILES_ONLY);
                fc.setMultiSelectionEnabled(multiple && mode == PICK_OPEN);
                if (suggestedName != null && !suggestedName.isBlank()) fc.setSelectedFile(new File(initial, suggestedName));
                int r = mode == PICK_SAVE ? fc.showSaveDialog(jf)
                        : fc.showDialog(jf, mode == PICK_FOLDER ? "Use this folder" : "Open");
                if (r == JFileChooser.APPROVE_OPTION) {
                    if (fc.isMultiSelectionEnabled()) out = fc.getSelectedFiles();
                    else {
                        File f = fc.getSelectedFile();
                        if (f == null && mode == PICK_FOLDER) f = fc.getCurrentDirectory();
                        out = f == null ? null : new File[] {f};
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                canvas.requestFocusInWindow();
                done.accept(out);
            }
        });
    }

    void setTitle(String t) { SwingUtilities.invokeLater(() -> jf.setTitle(t)); }

    /** Minimizes the window while a game runs in another program; restores and raises it after. */
    void setMinimized(boolean min) {
        SwingUtilities.invokeLater(() -> {
            jf.setExtendedState(min ? (jf.getExtendedState() | java.awt.Frame.ICONIFIED) : (jf.getExtendedState() & ~java.awt.Frame.ICONIFIED));
            if (!min) { jf.toFront(); jf.requestFocus(); }
        });
    }

    void dispose() { SwingUtilities.invokeLater(jf::dispose); }
}
