package cocoon.host.media;

import android.media.SoundPool;
import cocoon.media.AudioOut;
import cocoon.media.Clip;
import cocoon.media.MediaInput;
import java.io.FileDescriptor;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The native half of android.media.SoundPool: samples are decoded in the background (load
 * completes with SAMPLE_LOADED, as on a device) and each play() is a mixer voice.
 */
@Implements(SoundPool.class)
public class HostSoundPool {
    private static final int SAMPLE_LOADED = 1;
    private static final ExecutorService LOADER = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "cocoon-soundpool-loader");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicInteger LOADED = new AtomicInteger();
    @RealObject private SoundPool real;
    private int maxStreams = 1;
    private final AtomicInteger nextSample = new AtomicInteger(1), nextStream = new AtomicInteger(1);
    private final Map<Integer, Clip> samples = new ConcurrentHashMap<>();
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    private volatile boolean muted;

    private final class Stream extends AudioOut.Voice {
        final int id, priority;
        final Clip clip;
        volatile int loops;          // remaining extra plays, -1 = forever
        volatile float rate;
        volatile boolean paused, autoPaused;
        double pos;
        float l, r;

        Stream(int id, Clip clip, float l, float r, int priority, int loops, float rate) {
            this.id = id; this.clip = clip; this.l = l; this.r = r; this.priority = priority; this.loops = loops; this.rate = rate;
            applyVolume();
        }

        void applyVolume() { setVolume(muted ? 0 : l, muted ? 0 : r); }

        @Override protected int render(float[] out, int frames) {
            if (paused || autoPaused) return 0;
            float[] d = clip.data;
            int n = 0;
            double step = Math.max(0.5, Math.min(2.0, rate));
            while (n < frames) {
                if (pos >= clip.frames - 1) {
                    if (loops == 0) { finish(); break; }
                    if (loops > 0) loops--;
                    pos -= clip.frames - 1;
                    if (pos < 0) pos = 0;
                }
                int i = (int) pos;
                float f = (float) (pos - i);
                int j = Math.min(i + 1, clip.frames - 1);
                out[2 * n] = d[2 * i] + (d[2 * j] - d[2 * i]) * f;
                out[2 * n + 1] = d[2 * i + 1] + (d[2 * j + 1] - d[2 * i + 1]) * f;
                n++;
                pos += step;
            }
            return n;
        }

        void finish() { streams.remove(id); AudioOut.get().remove(this); }
    }

    private void post(int msg, int arg1, int arg2) {
        ReflectionHelpers.callInstanceMethod(real, "postEventFromNative",
                ClassParameter.from(int.class, msg), ClassParameter.from(int.class, arg1),
                ClassParameter.from(int.class, arg2), ClassParameter.from(Object.class, null));
    }

    @Implementation
    protected int native_setup(int maxStreams, Object attributes, String opPackageName) {
        this.maxStreams = Math.max(1, maxStreams);
        return 0;
    }

    @Implementation
    protected int _load(FileDescriptor fd, long offset, long length, int priority) {
        int id = nextSample.getAndIncrement();
        MediaInput in;
        try {
            in = MediaInput.descriptor(fd, offset, length);
        } catch (Exception e) {
            System.out.println("[media] SoundPool load failed: " + e);
            return 0;
        }
        LOADER.submit(() -> {
            try {
                samples.put(id, Clip.decode(in));
                if (LOADED.incrementAndGet() % 10 == 1) System.out.println("[media] SoundPool samples loaded: " + LOADED.get());
                post(SAMPLE_LOADED, id, 0);
            } catch (Exception e) {
                System.out.println("[media] SoundPool decode failed: " + e);
                post(SAMPLE_LOADED, id, 1);
            }
        });
        return id;
    }

    @Implementation
    protected boolean unload(int sampleId) { return samples.remove(sampleId) != null; }

    @Implementation
    protected int _play(int sampleId, float left, float right, int priority, int loop, float rate, int playerIId) {
        Clip c = samples.get(sampleId);
        if (c == null || c.frames == 0) return 0;
        while (streams.size() >= maxStreams) {
            Stream oldest = streams.values().stream().min((a, b) -> a.priority != b.priority ? Integer.compare(a.priority, b.priority) : Integer.compare(a.id, b.id)).orElse(null);
            if (oldest == null || oldest.priority > priority) return 0;
            oldest.finish();
        }
        int id = nextStream.getAndIncrement();
        Stream s = new Stream(id, c, left, right, priority, loop, rate);
        streams.put(id, s);
        AudioOut.get().add(s);
        return id;
    }

    @Implementation protected void pause(int streamId) { Stream s = streams.get(streamId); if (s != null) s.paused = true; }
    @Implementation protected void resume(int streamId) { Stream s = streams.get(streamId); if (s != null) s.paused = false; }
    @Implementation protected void stop(int streamId) { Stream s = streams.get(streamId); if (s != null) s.finish(); }
    @Implementation protected void autoPause() { for (Stream s : streams.values()) s.autoPaused = true; }
    @Implementation protected void autoResume() { for (Stream s : streams.values()) s.autoPaused = false; }
    @Implementation protected void setPriority(int streamId, int priority) {}
    @Implementation protected void setLoop(int streamId, int loop) { Stream s = streams.get(streamId); if (s != null) s.loops = loop; }
    @Implementation protected void setRate(int streamId, float rate) { Stream s = streams.get(streamId); if (s != null) s.rate = rate; }

    @Implementation
    protected void _setVolume(int streamId, float left, float right) {
        Stream s = streams.get(streamId);
        if (s != null) { s.l = left; s.r = right; s.applyVolume(); }
    }

    @Implementation
    protected void _mute(boolean mute) {
        muted = mute;
        for (Stream s : streams.values()) s.applyVolume();
    }

    @Implementation
    protected void native_release() {
        for (Stream s : streams.values()) s.finish();
        samples.clear();
    }
}
