package cocoon.media;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

import java.io.IOException;
import java.util.ArrayDeque;
import org.bytedeco.ffmpeg.avcodec.AVPacket;

/**
 * MediaPlayer's playback engine (the part Android runs in its media server): demux and decode
 * the audio stream, buffer about half a second ahead, and play it through the mixer.
 * Looping is gapless; the position is the media time of what is being heard.
 */
public final class Player implements AutoCloseable {
    public interface Events {
        void completed();
        void seekComplete();
        void error(int what, int extra);
    }

    private static final int AHEAD = AudioOut.RATE / 2;

    private final Demuxer demux;
    private final int stream;
    private final Decoder dec;
    private final AudioConverter conv = new AudioConverter(AV_SAMPLE_FMT_FLT, AudioOut.RATE, 2);
    private final long durationUs;
    private final Events events;
    private final Object lock = new Object();

    private static final class Chunk {
        final float[] pcm; final int frames; final long ptsUs; final float speed; int pos;
        Chunk(float[] pcm, int frames, long ptsUs, float speed) { this.pcm = pcm; this.frames = frames; this.ptsUs = ptsUs; this.speed = speed; }
    }
    private final ArrayDeque<Chunk> queue = new ArrayDeque<>();
    private int queuedFrames;
    // Map from the voice's consumed-frame count to media time, for the position.
    private final long[] markAt = new long[512], markPts = new long[512];
    private final float[] markSpeed = new float[512];
    private int marks;

    private volatile boolean playing, looping, released, eof, ended;
    private volatile float speed = 1f;
    private long seekToUs = -1, skipUntilUs = -1, restPositionUs;
    private Thread thread;

    private final AudioOut.Voice voice = new AudioOut.Voice() {
        @Override protected int render(float[] out, int frames) {
            synchronized (lock) {
                if (!playing) return 0;
                int n = 0;
                while (n < frames && !queue.isEmpty()) {
                    Chunk c = queue.peek();
                    if (c.pos == 0 || n == 0) mark(consumed + n, c.ptsUs + Math.round(c.pos * 1e6 * c.speed / AudioOut.RATE), c.speed);
                    int k = Math.min(frames - n, c.frames - c.pos);
                    System.arraycopy(c.pcm, c.pos * 2, out, n * 2, k * 2);
                    c.pos += k; n += k; queuedFrames -= k;
                    if (c.pos == c.frames) queue.poll();
                }
                if (n < frames) lock.notifyAll();
                return n;
            }
        }
    };

    public Player(MediaInput in, Events events) throws IOException {
        this.events = events;
        demux = new Demuxer(in);
        stream = demux.best(Demuxer.AUDIO);
        if (stream < 0) { demux.close(); throw new IOException("no audio stream in " + in.name()); }
        var st = demux.stream(stream);
        try {
            dec = new Decoder(st.codecpar(), st.time_base().num(), st.time_base().den());
        } catch (IOException e) {
            demux.close();
            throw e;
        }
        durationUs = demux.streamDurationUs(stream);
    }

    public long durationUs() { return durationUs; }
    public int sampleRate() { return dec.sampleRate(); }

    private void mark(long at, long pts, float sp) {
        int i = marks % markAt.length;
        markAt[i] = at; markPts[i] = pts; markSpeed[i] = sp;
        marks++;
    }

    /** Media time being heard now, in microseconds. */
    public long positionUs() {
        long heard = voice.heard();
        synchronized (lock) {
            if (marks == 0 || (!playing && seekToUs >= 0)) return seekToUs >= 0 ? seekToUs : restPositionUs;
            for (int k = 0; k < Math.min(marks, markAt.length); k++) {
                int i = (marks - 1 - k) % markAt.length;
                if (markAt[i] <= heard) {
                    long us = markPts[i] + Math.round((heard - markAt[i]) * 1e6 * markSpeed[i] / AudioOut.RATE);
                    return durationUs > 0 ? Math.min(us, durationUs) : us;
                }
            }
            return restPositionUs;
        }
    }

    public void start() {
        synchronized (lock) {
            if (ended) { ended = false; requestSeek(0); }
            playing = true;
            lock.notifyAll();
        }
        AudioOut.get().add(voice);
        if (thread == null) {
            thread = new Thread(this::run, "cocoon-mediaplayer");
            thread.setDaemon(true);
            thread.start();
        }
    }

    public void pause() { synchronized (lock) { playing = false; } }

    public void stop() {
        synchronized (lock) { playing = false; ended = true; restPositionUs = 0; }
    }

    public boolean isPlaying() { return playing && !ended; }
    public void setLooping(boolean l) { looping = l; synchronized (lock) { lock.notifyAll(); } }
    public void setVolume(float l, float r) { voice.setVolume(l, r); }

    public void setSpeed(float s) {
        if (s <= 0 || s == speed) return;
        long at = positionUs();
        speed = s;
        synchronized (lock) { requestSeek(at); }
    }

    public float speed() { return speed; }

    public void seekTo(long us) { synchronized (lock) { ended = false; requestSeek(us); } }

    private void requestSeek(long us) {
        seekToUs = Math.max(0, durationUs > 0 ? Math.min(us, durationUs) : us);
        restPositionUs = seekToUs;
        queue.clear(); queuedFrames = 0;
        lock.notifyAll();
        if (thread == null) {
            thread = new Thread(this::run, "cocoon-mediaplayer");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void run() {
        AVPacket p = av_packet_alloc();
        boolean draining = false;
        try {
            while (!released) {
                long seek;
                synchronized (lock) { seek = seekToUs; }
                if (seek >= 0) {
                    demux.seekUs(seek);
                    dec.flush(); conv.reset();
                    draining = false; eof = false;
                    synchronized (lock) {
                        if (seekToUs == seek) seekToUs = -1;
                        skipUntilUs = seek;
                        queue.clear(); queuedFrames = 0;
                        mark(voice.consumed(), seek, speed);
                    }
                    events.seekComplete();
                    continue;
                }
                if (eof) {
                    if (looping) {
                        demux.seekUs(0); dec.flush(); conv.reset();
                        draining = false; eof = false; skipUntilUs = -1;
                        continue;
                    }
                    synchronized (lock) {
                        if (playing && queue.isEmpty() && voice.heard() >= voice.consumed() && !ended) {
                            playing = false; ended = true; restPositionUs = durationUs;
                            events.completed();
                        }
                        lock.wait(10);
                    }
                    continue;
                }
                synchronized (lock) {
                    if (queuedFrames >= AHEAD) { lock.wait(20); continue; }
                }
                int r = dec.receive();
                if (r == Decoder.FRAME) {
                    long pts = dec.frameTimeUs();
                    conv.setSpeed(speed);
                    int n = conv.convert(dec.frame);
                    if (skipUntilUs >= 0 && pts >= 0) {
                        long end = pts + (long) (dec.frame.nb_samples() * 1e6 / Math.max(1, dec.frame.sample_rate()));
                        if (end <= skipUntilUs) continue;
                        skipUntilUs = -1;
                    }
                    enqueue(n, pts);
                } else if (r == Decoder.END) {
                    int n = conv.flush();
                    if (n > 0) enqueue(n, -1);
                    eof = true;
                } else if (!draining) {
                    if (demux.read(p)) {
                        if (p.stream_index() == stream) dec.sendPacket(p);
                        av_packet_unref(p);
                    } else {
                        dec.drain();
                        draining = true;
                    }
                } else {
                    eof = true;
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Exception e) {
            if (!released) {
                System.out.println("[media] playback of " + demux.name() + " failed: " + e);
                playing = false;
                events.error(1, -1004);   // MEDIA_ERROR_UNKNOWN, MEDIA_ERROR_IO
            }
        } finally {
            av_packet_free(p);
        }
    }

    private long lastPts;

    private void enqueue(int frames, long pts) {
        if (frames <= 0) return;
        if (pts < 0) pts = lastPts;
        float[] pcm = new float[frames * 2];
        conv.floats(pcm, 0, frames);
        float sp = speed;
        lastPts = pts + Math.round(frames * 1e6 * sp / AudioOut.RATE);
        synchronized (lock) {
            if (seekToUs >= 0) return;   // superseded by a newer seek
            queue.add(new Chunk(pcm, frames, pts, sp));
            queuedFrames += frames;
        }
    }

    @Override public void close() {
        released = true;
        playing = false;
        AudioOut.get().remove(voice);
        synchronized (lock) { lock.notifyAll(); }
        if (thread != null) { try { thread.join(2000); } catch (InterruptedException ignored) {} }
        dec.close();
        conv.close();
        demux.close();
    }
}
