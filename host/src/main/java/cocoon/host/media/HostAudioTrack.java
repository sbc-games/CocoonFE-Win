package cocoon.host.media;

import android.media.AudioTrack;
import android.media.PlaybackParams;
import android.os.Parcel;
import cocoon.media.AudioOut;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * The native half of android.media.AudioTrack (AudioFlinger's track): a ring buffer the app
 * writes PCM into, consumed in real time by the mixer, with the playback head position
 * counting frames that have actually been played. Stream and static modes.
 */
@Implements(AudioTrack.class)
public class HostAudioTrack {
    private static final int SUCCESS = 0, ERROR_BAD_VALUE = -2, ERROR_INVALID_OPERATION = -3;
    private static final int ENC_PCM_16 = 2, ENC_PCM_8 = 3, ENC_PCM_FLOAT = 4, ENC_PCM_24 = 21, ENC_PCM_32 = 22, ENC_DEFAULT = 1;
    private static final int STOPPED = 0, PLAYING = 1, PAUSED = 2, STOPPING = 3;
    private static final AtomicInteger SESSIONS = new AtomicInteger(2000);

    private final Object lock = new Object();
    private int rate, channels, encoding, bytesPerSample, frameSize, capacity;
    private boolean staticMode;
    private byte[] buf;
    private int head, count;            // ring: read position, bytes available (stream mode)
    private int staticEnd, staticPos;   // static mode: data length, play position (bytes)
    private int loopStart, loopEnd, loopCount;
    private volatile int state = STOPPED;
    private long positionBase;          // units at the last flush/stop
    private int underruns;
    private float speed = 1f;
    private int rateOverride;
    private PlaybackParams params = new PlaybackParams().allowDefaults();
    private boolean released;
    private Voice voice;

    private final class Voice extends AudioOut.Voice {
        double phase;
        @Override protected int render(float[] out, int frames) {
            synchronized (lock) {
                if (state != PLAYING && state != STOPPING) return 0;
                int src = rateOverride > 0 ? rateOverride : rate;
                double step = src * (double) speed / AudioOut.RATE;
                int n = 0;
                float[] a = new float[2], b = new float[2];
                while (n < frames) {
                    int avail = available();
                    if (avail == 0 || (avail == 1 && step != 1.0 && state != STOPPING)) {
                        if (state == STOPPING && avail == 0) { state = STOPPED; positionBase = units; lock.notifyAll(); }
                        else if (state == PLAYING) underruns++;
                        break;
                    }
                    readFrame(0, a);
                    if (step == 1.0) {
                        out[2 * n] = a[0]; out[2 * n + 1] = a[1];
                        advance(1);
                    } else {
                        if (avail > 1) readFrame(1, b); else { b[0] = a[0]; b[1] = a[1]; }
                        float f = (float) phase;
                        out[2 * n] = a[0] + (b[0] - a[0]) * f;
                        out[2 * n + 1] = a[1] + (b[1] - a[1]) * f;
                        phase += step;
                        int whole = (int) phase;
                        phase -= whole;
                        advance(Math.min(whole, avail));
                    }
                    n++;
                }
                lock.notifyAll();
                return n;
            }
        }
    }

    // ---- buffer access (lock held) ----

    private int available() {
        if (!staticMode) return count / frameSize;
        int end = loopCount != 0 && loopEnd > loopStart ? loopEnd * frameSize : staticEnd;
        return Math.max(0, end - staticPos) / frameSize;
    }

    private void advance(int frames) {
        for (int i = 0; i < frames; i++) {
            if (!staticMode) {
                head = (head + frameSize) % capacity;
                count -= frameSize;
            } else {
                staticPos += frameSize;
                if (loopCount != 0 && loopEnd > loopStart && staticPos >= loopEnd * frameSize) {
                    staticPos = loopStart * frameSize;
                    if (loopCount > 0) loopCount--;
                }
            }
            voice.units++;
        }
    }

    private void readFrame(int offsetFrames, float[] lr) {
        int base = staticMode ? staticPos + offsetFrames * frameSize : (head + offsetFrames * frameSize) % capacity;
        if (channels == 1) {
            float v = sample(base);
            lr[0] = v; lr[1] = v;
        } else if (channels >= 6) {
            // 5.1 order: FL FR FC LFE BL BR
            float fl = sample(base), fr = sample(base + bytesPerSample), fc = sample(base + 2 * bytesPerSample);
            float bl = sample(base + 4 * bytesPerSample), br = sample(base + 5 * bytesPerSample);
            lr[0] = (fl + 0.707f * fc + 0.707f * bl) * 0.6f;
            lr[1] = (fr + 0.707f * fc + 0.707f * br) * 0.6f;
        } else {
            float l = 0, r = 0;
            for (int c = 0; c < channels; c++) { float v = sample(base + c * bytesPerSample); if ((c & 1) == 0) l += v; else r += v; }
            lr[0] = l / ((channels + 1) / 2); lr[1] = r / (channels / 2);
        }
    }

    private float sample(int p) {
        p %= capacity;
        switch (encoding) {
            case ENC_PCM_8: return ((buf[p] & 0xff) - 128) / 128f;
            case ENC_PCM_FLOAT: return Float.intBitsToFloat(intAt(p));
            case ENC_PCM_24: return ((byteAt(p) & 0xff) | (byteAt(p + 1) & 0xff) << 8 | byteAt(p + 2) << 16) / 8388608f;
            case ENC_PCM_32: return intAt(p) / 2147483648f;
            default: return (short) ((byteAt(p) & 0xff) | byteAt(p + 1) << 8) / 32768f;
        }
    }

    private byte byteAt(int p) { return buf[p % capacity]; }
    private int intAt(int p) { return (byteAt(p) & 0xff) | (byteAt(p + 1) & 0xff) << 8 | (byteAt(p + 2) & 0xff) << 16 | byteAt(p + 3) << 24; }

    // ---- setup ----

    private static int bytesPer(int enc) {
        return switch (enc) { case ENC_PCM_8 -> 1; case ENC_PCM_FLOAT, ENC_PCM_32 -> 4; case ENC_PCM_24 -> 3; case ENC_PCM_16, ENC_DEFAULT -> 2; default -> 0; };
    }

    @Implementation
    protected int native_setup(Object weakThis, Object attributes, int[] sampleRate, int channelMask, int channelIndexMask,
                               int audioFormat, int buffSizeInBytes, int mode, int[] sessionId, Parcel attribution,
                               long nativeAudioTrack, boolean offload, int encapsulationMode, Object tunerConfiguration, String opPackageName) {
        bytesPerSample = bytesPer(audioFormat);
        if (bytesPerSample == 0 || offload) return ERROR_BAD_VALUE;   // compressed / offloaded output: not supported
        encoding = audioFormat == ENC_DEFAULT ? ENC_PCM_16 : audioFormat;
        rate = sampleRate[0] > 0 ? sampleRate[0] : AudioOut.RATE;
        sampleRate[0] = rate;
        channels = channelIndexMask != 0 ? Integer.bitCount(channelIndexMask) : Math.max(1, Integer.bitCount(channelMask));
        frameSize = channels * bytesPerSample;
        capacity = Math.max(frameSize, buffSizeInBytes / frameSize * frameSize);
        buf = new byte[capacity];
        staticMode = mode == 0;
        if (sessionId[0] <= 0) sessionId[0] = SESSIONS.incrementAndGet();
        voice = new Voice();
        return SUCCESS;
    }

    @Implementation protected static int native_get_min_buff_size(int sampleRate, int channelCount, int audioFormat) {
        int bps = bytesPer(audioFormat);
        if (bps == 0) return ERROR_BAD_VALUE;
        return Math.max(1, sampleRate * channelCount * bps * 40 / 1000);   // 40 ms
    }

    @Implementation protected static int native_get_output_sample_rate(int streamType) { return AudioOut.RATE; }

    @Implementation protected static boolean native_is_direct_output_supported(int encoding, int sampleRate, int channelMask, int channelIndexMask, int contentType, int usage, int flags) {
        return false;
    }

    // ---- transport ----

    @Implementation
    protected void native_start() {
        synchronized (lock) {
            if (released) return;
            state = PLAYING;
        }
        AudioOut.get().add(voice);
    }

    @Implementation
    protected void native_pause() {
        synchronized (lock) { if (state == PLAYING || state == STOPPING) state = PAUSED; lock.notifyAll(); }
    }

    @Implementation
    protected void native_stop() {
        synchronized (lock) {
            if (staticMode || state != PLAYING) {
                state = STOPPED;
                positionBase = voice.units;
                if (staticMode) staticPos = 0;
            } else {
                state = STOPPING;   // plays out what was written, then stops
            }
            lock.notifyAll();
        }
    }

    @Implementation
    protected void native_flush() {
        synchronized (lock) {
            if (state == PLAYING) return;   // flush is ignored while playing, as on a device
            head = 0; count = 0;
            positionBase = voice.units;
            voice.phase = 0;
            lock.notifyAll();
        }
    }

    @Implementation
    protected void native_release() {
        synchronized (lock) { released = true; state = STOPPED; lock.notifyAll(); }
        if (voice != null) AudioOut.get().remove(voice);
    }

    @Implementation protected void native_finalize() { native_release(); }

    // ---- writing ----

    private int write(byte[] src, int off, int size, boolean blocking) {
        size -= size % frameSize;
        int done = 0;
        synchronized (lock) {
            while (done < size) {
                if (released) break;
                if (staticMode) {
                    int n = Math.min(size - done, capacity - staticEnd);
                    System.arraycopy(src, off + done, buf, staticEnd, n);
                    staticEnd += n;
                    done += n;
                    break;
                }
                int free = capacity - count;
                free -= free % frameSize;
                if (free == 0) {
                    if (!blocking || (state != PLAYING && state != STOPPING)) break;
                    try { lock.wait(5); } catch (InterruptedException e) { break; }
                    continue;
                }
                int n = Math.min(size - done, free);
                int tail = (head + count) % capacity;
                int first = Math.min(n, capacity - tail);
                System.arraycopy(src, off + done, buf, tail, first);
                if (n > first) System.arraycopy(src, off + done + first, buf, 0, n - first);
                count += n;
                done += n;
                if (state == STOPPED && count > 0 && !staticMode) { /* data written before play(): kept */ }
            }
        }
        return done;
    }

    @Implementation
    protected int native_write_byte(byte[] data, int off, int size, int format, boolean blocking) {
        return write(data, off, size, blocking);
    }

    @Implementation
    protected int native_write_short(short[] data, int off, int size, int format, boolean blocking) {
        ByteBuffer b = ByteBuffer.allocate(size * 2).order(ByteOrder.LITTLE_ENDIAN);
        b.asShortBuffer().put(data, off, size);
        return write(b.array(), 0, size * 2, blocking) / 2;
    }

    @Implementation
    protected int native_write_float(float[] data, int off, int size, int format, boolean blocking) {
        ByteBuffer b = ByteBuffer.allocate(size * 4).order(ByteOrder.LITTLE_ENDIAN);
        b.asFloatBuffer().put(data, off, size);
        return write(b.array(), 0, size * 4, blocking) / 4;
    }

    @Implementation
    protected int native_write_native_bytes(ByteBuffer data, int pos, int size, int format, boolean blocking) {
        byte[] tmp = new byte[size];
        data.duplicate().position(pos).get(tmp, 0, size);
        return write(tmp, 0, size, blocking);
    }

    @Implementation protected void native_reload_static() { synchronized (lock) { staticPos = 0; positionBase = voice.units; } }

    // ---- position and timing ----

    @Implementation
    protected int native_get_position() {
        synchronized (lock) {
            if (state == STOPPED && !staticMode) return 0;
        }
        return (int) Math.max(0, voice.heardUnits() - positionBase);
    }

    @Implementation protected int native_set_position(int frame) { synchronized (lock) { staticPos = Math.min(staticEnd, frame * frameSize); } return SUCCESS; }

    @Implementation protected int native_get_timestamp(long[] longArray) { return ERROR_INVALID_OPERATION; }

    @Implementation protected int native_get_latency() {
        return (AudioOut.get().latencyFrames() * 1000 / AudioOut.RATE) + (capacity / Math.max(1, frameSize)) * 1000 / Math.max(1, rate);
    }

    @Implementation protected int native_get_underrun_count() { return underruns; }
    @Implementation protected int native_get_buffer_size_frames() { return capacity / frameSize; }
    @Implementation protected int native_set_buffer_size_frames(int frames) { return Math.min(frames, capacity / frameSize); }
    @Implementation protected int native_get_buffer_capacity_frames() { return capacity / frameSize; }
    @Implementation protected int native_get_flags() { return 0; }

    @Implementation protected int native_set_loop(int start, int end, int loopCount) {
        synchronized (lock) { loopStart = start; loopEnd = end; this.loopCount = loopCount; }
        return SUCCESS;
    }

    @Implementation protected void native_setVolume(float left, float right) { if (voice != null) voice.setVolume(left, right); }

    @Implementation protected int native_set_playback_rate(int r) { rateOverride = r; return SUCCESS; }
    @Implementation protected int native_get_playback_rate() { return rateOverride > 0 ? rateOverride : rate; }

    @Implementation protected void native_set_playback_params(PlaybackParams p) {
        params = p;
        if (p.getSpeed() > 0) speed = p.getSpeed();
    }

    @Implementation protected PlaybackParams native_get_playback_params() { return params; }

    @Implementation protected int native_set_marker_pos(int marker) { return SUCCESS; }
    @Implementation protected int native_set_pos_update_period(int period) { return SUCCESS; }
    @Implementation protected int[] native_getRoutedDeviceIds() { return new int[0]; }
    @Implementation protected int native_setStartThresholdInFrames(int frames) { return frames; }
    @Implementation protected int native_getStartThresholdInFrames() { return capacity / Math.max(1, frameSize); }
}
