package cocoon.host.media;

import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.IBinder;
import android.os.Parcel;
import android.view.Surface;
import cocoon.media.MediaInput;
import cocoon.media.Player;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The native half of android.media.MediaPlayer (libmedia_jni + the media server). The
 * framework's Java MediaPlayer runs unchanged on top: listeners, the event handler, track
 * info, volume through PlayerBase. Playback is {@link Player} (FFmpeg + the mixer).
 */
@Implements(MediaPlayer.class)
public class HostMediaPlayer {
    private static final int MEDIA_PREPARED = 1, MEDIA_PLAYBACK_COMPLETE = 2, MEDIA_SEEK_COMPLETE = 4, MEDIA_ERROR = 100;
    private static final AtomicInteger SESSIONS = new AtomicInteger(1000);

    @RealObject private MediaPlayer real;
    private Object weakThis;
    private MediaInput input;
    private volatile Player player;
    private boolean looping;
    private float volL = 1f, volR = 1f;
    private PlaybackParams params = new PlaybackParams().allowDefaults();
    private int session = SESSIONS.incrementAndGet();
    private int streamType = 3;   // STREAM_MUSIC

    @Implementation protected static void native_init() {}

    @Implementation protected void native_setup(Object weakThis, Parcel attribution, int sessionId) {
        this.weakThis = weakThis;
        if (sessionId > 0) session = sessionId;
    }

    @Implementation protected void native_finalize() { release(); }

    private void post(int what, int arg1, int arg2) {
        ReflectionHelpers.callStaticMethod(MediaPlayer.class, "postEventFromNative",
                ClassParameter.from(Object.class, weakThis), ClassParameter.from(int.class, what),
                ClassParameter.from(int.class, arg1), ClassParameter.from(int.class, arg2), ClassParameter.from(Object.class, null));
    }

    private final Player.Events events = new Player.Events() {
        @Override public void completed() { post(MEDIA_PLAYBACK_COMPLETE, 0, 0); }
        @Override public void seekComplete() { post(MEDIA_SEEK_COMPLETE, 0, 0); }
        @Override public void error(int what, int extra) { post(MEDIA_ERROR, what, extra); }
    };

    // ---- data sources ----

    @Implementation
    protected void nativeSetDataSource(IBinder http, String path, String[] keys, String[] values) throws IOException {
        if (path != null && path.startsWith("/")) path = cocoon.rt.WinPaths.map(path);
        input = MediaInput.url(path);
    }

    @Implementation
    protected void _setDataSource(FileDescriptor fd, long offset, long length) throws IOException {
        input = MediaInput.descriptor(fd, offset, length < 0 || length == 0x7ffffffffffffffL ? -1 : length);
    }

    @Implementation
    protected void _setDataSource(MediaDataSource source) throws IOException {
        long size = source.getSize();
        if (size < 0 || size > Integer.MAX_VALUE - 64) throw new IOException("unsupported MediaDataSource size " + size);
        byte[] data = new byte[(int) size];
        for (int pos = 0; pos < size; ) {
            int n = source.readAt(pos, data, pos, (int) size - pos);
            if (n <= 0) break;
            pos += n;
        }
        input = MediaInput.bytes(data, "MediaDataSource");
    }

    // ---- preparation ----

    private void open() throws IOException {
        if (input == null) throw new IllegalStateException("no data source");
        Player p = new Player(input, events);
        System.out.println("[media] MediaPlayer " + input.name() + " (" + p.durationUs() / 1000 + " ms)");
        p.setLooping(looping);
        p.setVolume(volL, volR);
        if (params.getSpeed() > 0) p.setSpeed(params.getSpeed());
        player = p;
    }

    @Implementation
    protected void _prepare(Parcel piid) throws IOException {
        try {
            open();
        } catch (IOException e) {
            System.out.println("[media] MediaPlayer prepare failed: " + e.getMessage());
            throw new IOException("Prepare failed.: status=0x1");
        }
        post(MEDIA_PREPARED, 0, 0);
    }

    @Implementation
    protected void _prepareAsync(Parcel piid) {
        Thread t = new Thread(() -> {
            try {
                open();
                post(MEDIA_PREPARED, 0, 0);
            } catch (Exception e) {
                System.out.println("[media] MediaPlayer prepareAsync failed: " + e.getMessage());
                post(MEDIA_ERROR, 1, -1004);
            }
        }, "cocoon-mediaplayer-prepare");
        t.setDaemon(true);
        t.start();
    }

    // ---- transport ----

    @Implementation protected void _start() { Player p = player; if (p != null) p.start(); }
    @Implementation protected void _pause() { Player p = player; if (p != null) p.pause(); }
    @Implementation protected void _stop() { Player p = player; if (p != null) p.stop(); }
    @Implementation protected boolean isPlaying() { Player p = player; return p != null && p.isPlaying(); }
    @Implementation protected void _seekTo(long msec, int mode) { Player p = player; if (p != null) p.seekTo(msec * 1000); }
    @Implementation protected int getCurrentPosition() { Player p = player; return p == null ? 0 : (int) (p.positionUs() / 1000); }
    @Implementation protected int getDuration() { Player p = player; return p == null || p.durationUs() < 0 ? -1 : (int) (p.durationUs() / 1000); }

    @Implementation protected void setLooping(boolean l) { looping = l; Player p = player; if (p != null) p.setLooping(l); }
    @Implementation protected boolean isLooping() { return looping; }

    @Implementation protected void _setVolume(float l, float r) { volL = l; volR = r; Player p = player; if (p != null) p.setVolume(l, r); }

    @Implementation
    protected void setPlaybackParams(PlaybackParams p) {
        params = p;
        Player pl = player;
        if (pl == null) return;
        float speed = p.getSpeed();
        if (speed > 0) { pl.setSpeed(speed); if (!pl.isPlaying()) pl.start(); }
        else pl.pause();
    }

    @Implementation protected PlaybackParams getPlaybackParams() { return params; }

    @Implementation protected void _release() { release(); }

    @Implementation protected void _reset() { release(); input = null; looping = false; }

    private void release() {
        Player p = player;
        player = null;
        if (p != null) p.close();
    }

    // ---- information and configuration ----

    @Implementation protected int getVideoWidth() { return 0; }
    @Implementation protected int getVideoHeight() { return 0; }
    @Implementation protected void _setVideoSurface(Surface surface) {}
    @Implementation protected int getAudioSessionId() { return session; }
    @Implementation protected void native_setAudioSessionId(int id) { session = id; }
    @Implementation protected void _setAudioStreamType(int type) { streamType = type; }
    @Implementation protected int _getAudioStreamType() { return streamType; }

    /** Track list and other queries: answers "no tracks" (an empty parcel list). */
    @Implementation
    protected int native_invoke(Parcel request, Parcel reply) {
        reply.writeInt(0);
        return 0;
    }
}
