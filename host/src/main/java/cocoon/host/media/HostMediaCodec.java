package cocoon.host.media;

import static org.bytedeco.ffmpeg.global.avutil.*;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCrypto;
import org.robolectric.annotation.ClassName;
import android.os.PersistableBundle;
import android.view.Surface;
import cocoon.media.AudioConverter;
import cocoon.media.Decoder;
import cocoon.media.Ff;
import cocoon.media.VideoConverter;
import cocoon.media.VideoLayer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowSystem;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The native half of android.media.MediaCodec (the Codec2 component), decoding with FFmpeg.
 * The framework's Java MediaCodec runs on top unchanged: buffer bookkeeping, synchronous and
 * asynchronous (callback) modes. Video decoded to a SurfaceView surface goes to that surface's
 * compositor layer; otherwise output is in ByteBuffers (PCM 16-bit, or YUV 4:2:0 planar).
 */
@Implements(MediaCodec.class)
public class HostMediaCodec {
    private static final int EVENT_CALLBACK = 1, CB_INPUT_AVAILABLE = 1, CB_OUTPUT_AVAILABLE = 2, CB_ERROR = 3, CB_OUTPUT_FORMAT_CHANGE = 4;
    private static final int INFO_TRY_AGAIN_LATER = -1, INFO_OUTPUT_FORMAT_CHANGED = -2;
    private static final int FLAG_KEY = 1, FLAG_CONFIG = 2, FLAG_EOS = 4;
    private static final int IN_COUNT = 8;
    private static final int COLOR_YUV420_PLANAR = 19, COLOR_SURFACE = 0x7F000789;

    @RealObject private MediaCodec real;
    private final Object lock = new Object();
    private String name, mime;
    private int codecId;
    private boolean video, surfaceMode, async, started, vorbis, annexB;
    private Surface surface;
    private Map<String, Object> inFormat = new HashMap<>(), outFormat = new HashMap<>();
    private boolean formatPending, formatSent;
    private Decoder dec;
    private AudioConverter aconv;
    private final VideoConverter vconv = new VideoConverter();
    private int width, height, sampleRate, channels;
    private byte[] extradata;
    private ByteBuffer[] inputs, outputs;
    private final ArrayDeque<Integer> freeIn = new ArrayDeque<>(), freeOut = new ArrayDeque<>(), readyOut = new ArrayDeque<>();
    private Slot[] slots;
    private final ArrayDeque<Pkt> pending = new ArrayDeque<>();
    private boolean draining, eosSent;
    private long lastPts;
    private int outW, outH, outRate, outChannels;
    private boolean warnedSurface;

    private static final class Pkt { int index; byte[] data; long pts; int flags; }
    private static final class Slot { int offset, size, flags; long pts; AVFrame frame; }

    // ---- setup ----

    @Implementation protected static void native_init() {}

    @Implementation
    protected void native_setup(String nameOrType, boolean nameIsType, boolean encoder, int pid, int uid) {
        if (encoder) throw new IllegalArgumentException("Failed to initialize encoder " + nameOrType + " (no encoders on this device)");
        MediaCodecs.register();
        if (nameIsType) {
            mime = nameOrType;
            name = MediaCodecs.nameFor(mime);
        } else {
            name = nameOrType;
            mime = MediaCodecs.mimeFor(name);
        }
        if (name == null || mime == null) throw new IllegalArgumentException("Failed to initialize " + nameOrType + ", error 0xfffffffe");
        codecId = Ff.codecId(mime);
        video = mime.startsWith("video/");
        vorbis = mime.equals("audio/vorbis");
        annexB = mime.equals("video/avc") || mime.equals("video/hevc");
    }

    @Implementation protected String getCanonicalName() { return name; }
    @Implementation protected MediaCodecInfo getOwnCodecInfo() { return MediaCodecs.info(name); }

    @Implementation
    protected void native_configure(String[] keys, Object[] values, Surface surface, MediaCrypto crypto, @ClassName("android.os.IHwBinder") Object descrambler, int flags) throws IOException {
        Map<String, Object> f = new HashMap<>();
        if (keys != null) for (int i = 0; i < keys.length; i++) f.put(keys[i], values[i]);
        synchronized (lock) {
            closeDecoder();
            inFormat = f;
            width = intOf(f, "width", 0);
            height = intOf(f, "height", 0);
            sampleRate = intOf(f, "sample-rate", 0);
            channels = intOf(f, "channel-count", 0);
            extradata = extradata(f);
            surfaceMode = video && surface != null;
            this.surface = surface;
            int maxIn = intOf(f, "max-input-size", 0);
            int inCap = Math.max(maxIn, video ? Math.max(1 << 20, width * height * 3 / 2) : 1 << 16);
            inputs = new ByteBuffer[IN_COUNT];
            for (int i = 0; i < IN_COUNT; i++) inputs[i] = ByteBuffer.allocateDirect(inCap).order(ByteOrder.nativeOrder());
            int outCount = video ? 12 : 8;
            slots = new Slot[outCount];
            for (int i = 0; i < outCount; i++) slots[i] = new Slot();
            if (surfaceMode) outputs = null;
            else {
                outputs = new ByteBuffer[outCount];
                int outCap = video ? Math.max(1, width * height * 3 / 2) : 65536 * Math.max(2, channels) * 2;
                for (int i = 0; i < outCount; i++) outputs[i] = ByteBuffer.allocateDirect(outCap).order(ByteOrder.nativeOrder());
            }
            outFormat = new HashMap<>();
            if (video) setVideoFormat(width, height); else setAudioFormat(sampleRate, channels);
            formatPending = false;
            formatSent = false;
            dec = new Decoder(codecId, width, height, sampleRate, channels, extradata);
            resetQueues();
            System.out.println("[media] MediaCodec " + name + " " + (video ? width + "x" + height : sampleRate + " Hz " + channels + " ch")
                    + (surfaceMode ? " -> surface" : video ? " -> buffers" : "") + (extradata != null ? " csd " + extradata.length + " B" : ""));
        }
    }

    private static int intOf(Map<String, Object> f, String k, int def) { return f.get(k) instanceof Integer i ? i : def; }

    private static byte[] bytesOf(Object o) {
        if (!(o instanceof ByteBuffer b)) return null;
        ByteBuffer d = b.duplicate();
        byte[] out = new byte[d.remaining()];
        d.get(out);
        return out;
    }

    /** FFmpeg extradata from Android codec-specific data (csd-0, csd-1, ...). */
    private byte[] extradata(Map<String, Object> f) {
        byte[] c0 = bytesOf(f.get("csd-0")), c1 = bytesOf(f.get("csd-1")), c2 = bytesOf(f.get("csd-2"));
        if (vorbis && c0 != null && c1 != null) {
            // Xiph lacing of the identification, comment (empty) and setup headers.
            byte[] comment = {3, 'v', 'o', 'r', 'b', 'i', 's', 0, 0, 0, 0, 0, 0, 0, 0, 1};
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(2);
            lace(o, c0.length);
            lace(o, comment.length);
            o.writeBytes(c0); o.writeBytes(comment); o.writeBytes(c1);
            return o.toByteArray();
        }
        if (annexB) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            for (byte[] c : new byte[][] {c0, c1, c2}) if (c != null) o.writeBytes(c);
            return o.size() == 0 ? null : o.toByteArray();
        }
        if (mime.equals("audio/opus")) return c0;
        return c0;
    }

    private static void lace(ByteArrayOutputStream o, int n) {
        while (n >= 255) { o.write(255); n -= 255; }
        o.write(n);
    }

    private void setVideoFormat(int w, int h) {
        outW = w; outH = h;
        outFormat.put("mime", "video/raw");
        outFormat.put("width", w);
        outFormat.put("height", h);
        outFormat.put("stride", w);
        outFormat.put("slice-height", h);
        outFormat.put("crop-left", 0);
        outFormat.put("crop-top", 0);
        outFormat.put("crop-right", Math.max(0, w - 1));
        outFormat.put("crop-bottom", Math.max(0, h - 1));
        outFormat.put("color-format", surfaceMode ? COLOR_SURFACE : COLOR_YUV420_PLANAR);
    }

    private void setAudioFormat(int rate, int ch) {
        outRate = rate; outChannels = ch;
        outFormat.put("mime", "audio/raw");
        outFormat.put("sample-rate", rate);
        outFormat.put("channel-count", ch);
        outFormat.put("pcm-encoding", 2);
    }

    private void resetQueues() {
        pending.clear();
        freeIn.clear();
        for (int i = 0; i < IN_COUNT; i++) freeIn.add(i);
        freeOut.clear();
        readyOut.clear();
        for (int i = 0; i < slots.length; i++) { freeSlot(i); freeOut.add(i); }
        draining = false;
        eosSent = false;
    }

    private void freeSlot(int i) {
        Slot s = slots[i];
        if (s.frame != null) { av_frame_free(s.frame); s.frame = null; }
        s.size = 0; s.offset = 0; s.flags = 0;
    }

    private void closeDecoder() {
        if (dec != null) { dec.close(); dec = null; }
        if (aconv != null) { aconv.close(); aconv = null; }
        if (slots != null) for (int i = 0; i < slots.length; i++) freeSlot(i);
    }

    // ---- lifecycle ----

    @Implementation
    protected void native_setCallback(MediaCodec.Callback cb) { async = cb != null; }

    @Implementation
    protected void native_start() {
        List<Object[]> ev = new ArrayList<>();
        synchronized (lock) {
            started = true;
            if (async) { while (!freeIn.isEmpty()) ev.add(new Object[] {CB_INPUT_AVAILABLE, freeIn.poll(), null}); }
        }
        post(ev);
    }

    @Implementation
    protected void native_stop() {
        synchronized (lock) {
            started = false;
            formatSent = false;
            if (dec != null) dec.flush();
            if (aconv != null) aconv.reset();
            if (slots != null) resetQueues();
        }
    }

    @Implementation
    protected void native_flush() {
        synchronized (lock) {
            if (dec != null) dec.flush();
            if (aconv != null) aconv.reset();
            resetQueues();
            if (async) started = false;   // async codecs resume with start()
        }
    }

    @Implementation protected void native_reset() { synchronized (lock) { started = false; closeDecoder(); } }

    @Implementation
    protected void native_release() {
        synchronized (lock) { started = false; closeDecoder(); vconv.close(); }
    }

    @Implementation protected void native_finalize() { native_release(); }

    @Implementation protected void native_setSurface(Surface s) { synchronized (lock) { surface = s; } }

    // ---- buffers ----

    @Implementation
    protected ByteBuffer[] getBuffers(boolean input) {
        synchronized (lock) { return input ? inputs : outputs; }
    }

    @Implementation
    protected ByteBuffer getBuffer(boolean input, int index) {
        synchronized (lock) {
            if (input) {
                if (inputs == null || index < 0 || index >= inputs.length) return null;
                return inputs[index].clear();
            }
            if (outputs == null || index < 0 || index >= outputs.length) return null;
            Slot s = slots[index];
            ByteBuffer b = outputs[index];
            b.clear();
            b.limit(s.offset + s.size).position(s.offset);
            return b;
        }
    }

    @Implementation protected Object getImage(boolean input, int index) { return null; }

    @Implementation
    protected int native_dequeueInputBuffer(long timeoutUs) {
        synchronized (lock) {
            if (!started) throw new IllegalStateException("codec not started");
            long end = System.nanoTime() + Math.min(Math.max(timeoutUs, 0), 20_000) * 1000;
            while (freeIn.isEmpty()) {
                long left = end - System.nanoTime();
                if (timeoutUs == 0 || left <= 0) return INFO_TRY_AGAIN_LATER;
                try { lock.wait(Math.max(1, left / 1_000_000)); } catch (InterruptedException e) { return INFO_TRY_AGAIN_LATER; }
            }
            return freeIn.poll();
        }
    }

    @Implementation
    protected void native_queueInputBuffer(int index, int offset, int size, long ptsUs, int flags) {
        List<Object[]> ev = new ArrayList<>();
        synchronized (lock) {
            Pkt p = new Pkt();
            p.index = index;
            p.pts = ptsUs;
            p.flags = flags;
            int n = size;
            if (vorbis && n >= 4 && (flags & FLAG_CONFIG) == 0) n -= 4;   // trailing sample count (Android's Vorbis framing)
            p.data = new byte[Math.max(0, n)];
            if (n > 0) inputs[index].duplicate().clear().get(offset, p.data, 0, n);
            pending.add(p);
            pumpSafely(ev);
        }
        post(ev);
    }

    @Implementation
    protected int native_dequeueOutputBuffer(MediaCodec.BufferInfo info, long timeoutUs) {
        synchronized (lock) {
            if (!started) throw new IllegalStateException("codec not started");
            long end = System.nanoTime() + Math.min(Math.max(timeoutUs, 0), 20_000) * 1000;
            while (true) {
                if (formatPending) { formatPending = false; return INFO_OUTPUT_FORMAT_CHANGED; }
                if (!readyOut.isEmpty()) {
                    int i = readyOut.poll();
                    Slot s = slots[i];
                    info.set(s.offset, s.size, s.pts, s.flags);
                    return i;
                }
                long left = end - System.nanoTime();
                if (timeoutUs == 0 || left <= 0) return INFO_TRY_AGAIN_LATER;
                try { lock.wait(Math.max(1, left / 1_000_000)); } catch (InterruptedException e) { return INFO_TRY_AGAIN_LATER; }
            }
        }
    }

    @Implementation
    protected void releaseOutputBuffer(int index, boolean render, boolean updatePTS, long timeNs) {
        List<Object[]> ev = new ArrayList<>();
        synchronized (lock) {
            if (slots == null || index < 0 || index >= slots.length) return;
            Slot s = slots[index];
            if (render && surfaceMode && s.frame != null) present(s.frame, displayTime(updatePTS, timeNs));
            freeSlot(index);
            freeOut.add(index);
            pumpSafely(ev);
            lock.notifyAll();
        }
        post(ev);
    }

    /**
     * The release time on the display clock. Apps compute it from System.nanoTime(), which is
     * either the host's real clock or the simulated one depending on how the caller's class is
     * loaded: whichever is close to the given time is the one it was taken from.
     */
    private static long displayTime(boolean given, long timeNs) {
        long real = VideoLayer.now();
        if (!given) return real;
        long dReal = timeNs - real, dSim = timeNs - ShadowSystem.nanoTime();
        long d = Math.abs(dReal) <= Math.abs(dSim) ? dReal : dSim;
        return real + Math.max(-1_000_000_000L, Math.min(1_000_000_000L, d));
    }

    private int presented;

    private void present(AVFrame frame, long timeNs) {
        VideoLayer layer = SurfaceLayers.get(surface);
        if (presented++ == 0) System.out.println("[media] " + name + " first frame " + frame.width() + "x" + frame.height() + " -> " + (layer != null ? "layer " + layer.wantW + "x" + layer.wantH : "no layer"));
        if (layer == null) {
            if (!warnedSurface) { warnedSurface = true; System.out.println("[media] " + name + ": output surface is not a SurfaceView surface; frames not shown"); }
            return;
        }
        int w = layer.wantW > 0 ? layer.wantW : frame.width(), h = layer.wantH > 0 ? layer.wantH : frame.height();
        VideoLayer.Frame f = layer.obtain(w, h);
        vconv.toBgra(frame, w, h, f.px);
        layer.post(f, timeNs);
    }

    // ---- decoding ----

    private void pumpSafely(List<Object[]> ev) {
        try {
            pump(ev);
        } catch (IOException | RuntimeException e) {
            System.out.println("[media] " + name + " decode error: " + e.getMessage());
            if (async) ev.add(new Object[] {CB_ERROR, 0, codecException(e)});
            else throw new IllegalStateException(e);
        }
        lock.notifyAll();
    }

    private void pump(List<Object[]> ev) throws IOException {
        if (dec == null) return;
        for (int guard = 0; guard < 100_000; guard++) {
            boolean wantsInput = false;
            while (!freeOut.isEmpty()) {
                int r = dec.receive();
                if (r == Decoder.FRAME) { emitFrame(ev); continue; }
                if (r == Decoder.END) { if (draining && !eosSent) emitEos(ev); }
                else wantsInput = true;
                break;
            }
            if (!wantsInput) return;
            Pkt p = pending.poll();
            if (p == null) return;
            if ((p.flags & FLAG_CONFIG) != 0 && !annexB) {
                reconfigure(p.data);
            } else if (p.data.length > 0) {
                if (!dec.send(ByteBuffer.wrap(p.data), 0, p.data.length, (p.flags & FLAG_CONFIG) != 0 ? AV_NOPTS_VALUE : p.pts, (p.flags & FLAG_KEY) != 0)) {
                    pending.addFirst(p);
                    continue;
                }
            }
            if ((p.flags & FLAG_EOS) != 0) { dec.drain(); draining = true; }
            if (async) ev.add(new Object[] {CB_INPUT_AVAILABLE, p.index, null});
            else freeIn.add(p.index);
        }
    }

    /** New codec-specific data in-band: restart the decoder with it. */
    private void reconfigure(byte[] csd) throws IOException {
        extradata = csd;
        dec.close();
        dec = new Decoder(codecId, width, height, sampleRate, channels, extradata);
    }

    private void emitFrame(List<Object[]> ev) {
        int i = freeOut.poll();
        Slot s = slots[i];
        AVFrame fr = dec.frame;
        long pts = dec.frameTimeUs();
        if (pts < 0) pts = lastPts;
        s.flags = (fr.flags() & 2) != 0 ? FLAG_KEY : 0;   // AV_FRAME_FLAG_KEY
        s.offset = 0;
        if (video) {
            if (fr.width() != outW || fr.height() != outH) { setVideoFormat(fr.width(), fr.height()); formatChanged(ev); }
            else if (!formatSent) formatChanged(ev);
            if (surfaceMode) {
                s.frame = av_frame_clone(fr);
                s.size = 0;
            } else {
                ByteBuffer b = outputs[i];
                int need = fr.width() * fr.height() * 3 / 2 + fr.width() * 2;
                if (b.capacity() < need) { b = outputs[i] = ByteBuffer.allocateDirect(need).order(ByteOrder.nativeOrder()); }
                b.clear();
                s.size = vconv.toI420(fr, b);
            }
            lastPts = pts;
        } else {
            int ch = fr.ch_layout().nb_channels(), rate = fr.sample_rate();
            if (aconv == null || aconv.outRate != rate || aconv.outChannels != ch) {
                if (aconv != null) aconv.close();
                aconv = new AudioConverter(AV_SAMPLE_FMT_S16, rate, ch);
            }
            if (rate != outRate || ch != outChannels) { setAudioFormat(rate, ch); formatChanged(ev); }
            else if (!formatSent) formatChanged(ev);
            int n = aconv.convert(fr);
            ByteBuffer src = aconv.bytes(n);
            ByteBuffer b = outputs[i];
            if (b.capacity() < src.remaining()) { b = outputs[i] = ByteBuffer.allocateDirect(src.remaining() * 2).order(ByteOrder.nativeOrder()); }
            b.clear();
            b.put(src);
            s.size = n * ch * 2;
            lastPts = pts + (long) n * 1_000_000 / Math.max(1, rate);
        }
        s.pts = pts;
        if (async) ev.add(new Object[] {CB_OUTPUT_AVAILABLE, i, info(s)});
        else readyOut.add(i);
    }

    private void emitEos(List<Object[]> ev) {
        eosSent = true;
        int i = freeOut.poll();
        Slot s = slots[i];
        s.offset = 0; s.size = 0; s.flags = FLAG_EOS; s.pts = lastPts;
        if (async) ev.add(new Object[] {CB_OUTPUT_AVAILABLE, i, info(s)});
        else readyOut.add(i);
    }

    private void formatChanged(List<Object[]> ev) {
        formatSent = true;
        if (async) ev.add(new Object[] {CB_OUTPUT_FORMAT_CHANGE, 0, new HashMap<>(outFormat)});
        else formatPending = true;
    }

    private static MediaCodec.BufferInfo info(Slot s) {
        MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
        b.set(s.offset, s.size, s.pts, s.flags);
        return b;
    }

    private Object codecException(Exception e) {
        try {
            var c = MediaCodec.CodecException.class.getDeclaredConstructor(int.class, int.class, String.class);
            c.setAccessible(true);
            return c.newInstance(-1, 1, e.getMessage());   // ACTION_TRANSIENT
        } catch (ReflectiveOperationException x) {
            return null;
        }
    }

    /** Async mode: callbacks go through the framework's event handler, as from native code. */
    private void post(List<Object[]> ev) {
        for (Object[] e : ev) {
            ReflectionHelpers.callInstanceMethod(real, "postEventFromNative",
                    ClassParameter.from(int.class, EVENT_CALLBACK), ClassParameter.from(int.class, (Integer) e[0]),
                    ClassParameter.from(int.class, (Integer) e[1]), ClassParameter.from(Object.class, e[2]));
        }
    }

    // ---- formats and parameters ----

    @Implementation protected Map<String, Object> getFormatNative(boolean input) { synchronized (lock) { return new HashMap<>(input ? inFormat : outFormat); } }
    @Implementation protected Map<String, Object> getOutputFormatNative(int index) { synchronized (lock) { return new HashMap<>(outFormat); } }
    @Implementation protected void setParameters(String[] keys, Object[] values) {}
    @Implementation protected void setVideoScalingMode(int mode) {}
    @Implementation protected void native_enableOnFrameRenderedListener(boolean enable) {}
    @Implementation protected PersistableBundle native_getMetrics() { return new PersistableBundle(); }
    @Implementation protected List<String> native_getSupportedVendorParameters() { return new ArrayList<>(); }

    // ---- framework buffer bookkeeping that uses Android-only ByteBuffer methods ----

    @Implementation protected void invalidateByteBufferLocked(ByteBuffer[] buffers, int index, boolean input) {}
    @Implementation protected void revalidateByteBuffer(ByteBuffer[] buffers, int index, boolean input) {}
    @Implementation protected void invalidateByteBuffersLocked(ByteBuffer[] buffers) {}
    @Implementation protected void freeByteBufferLocked(ByteBuffer buffer) {}
    @Implementation protected void freeByteBuffersLocked(ByteBuffer[] buffers) {}

    @Implementation
    protected void validateInputByteBufferLocked(ByteBuffer[] buffers, int index) {
        if (buffers != null && index >= 0 && index < buffers.length && buffers[index] != null) buffers[index].clear();
    }

    @Implementation
    protected void validateOutputByteBufferLocked(ByteBuffer[] buffers, int index, MediaCodec.BufferInfo info) {
        if (buffers != null && index >= 0 && index < buffers.length && buffers[index] != null) {
            buffers[index].clear();
            buffers[index].limit(info.offset + info.size).position(info.offset);
        }
    }

    @Implementation
    protected void validateOutputByteBuffersLocked(ByteBuffer[] buffers, int index, ArrayDeque<MediaCodec.BufferInfo> infos) {
        if (buffers != null && index >= 0 && index < buffers.length && buffers[index] != null && !infos.isEmpty()) {
            MediaCodec.BufferInfo first = infos.peekFirst(), last = infos.peekLast();
            buffers[index].clear();
            buffers[index].limit(last.offset + last.size).position(first.offset);
        }
    }
}
