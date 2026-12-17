package cocoon.media;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;

/**
 * The device's audio output: one mixer (as AudioFlinger) that sums every playing voice
 * (AudioTrack, MediaPlayer, SoundPool streams) at 48 kHz stereo and writes it to the Windows
 * audio device.
 *
 * -Dcocoon.audio=device (default), off (silent, real-time paced), or wav:FILE (real-time paced,
 * written to a WAV file).
 */
public final class AudioOut {
    public static final int RATE = 48000, BLOCK = 480;   // 10 ms mixing quantum

    private static AudioOut instance;

    public static synchronized AudioOut get() {
        if (instance == null) {
            instance = new AudioOut();
            Thread t = new Thread(instance::run, "cocoon-audio-mixer");
            t.setDaemon(true);
            t.setPriority(Thread.MAX_PRIORITY);
            t.start();
        }
        return instance;
    }

    /** A sound source. render() runs on the mixer thread. */
    public abstract static class Voice {
        volatile float left = 1f, right = 1f;
        /** Frames the mixer has taken from this voice. */
        volatile long consumed;
        // Recent blocks: global frame index where each began and how many frames this voice gave.
        private final long[] blockStart = new long[128], blockConsumed = new long[128], blockUnits = new long[128], blockUnitsEnd = new long[128];
        /** Position units consumed (the voice's own clock, e.g. source frames); render() advances it. */
        public volatile long units;
        private long unitsBefore;
        private final int[] blockFrames = new int[128];
        private int blocks;

        public void setVolume(float l, float r) { left = l; right = r; }

        /** Writes up to frames stereo frames (interleaved floats) to out; returns how many. */
        protected abstract int render(float[] out, int frames);

        public long consumed() { return consumed; }

        /** Frames of this voice that have been played by the device (estimated). */
        public long heard() {
            AudioOut o = get();
            long played = o.playedFrames();
            synchronized (this) {
                for (int k = 0; k < Math.min(blocks, blockStart.length); k++) {
                    int i = (blocks - 1 - k) % blockStart.length;
                    if (blockStart[i] <= played) {
                        return blockConsumed[i] + Math.min(blockFrames[i], played - blockStart[i]);
                    }
                }
                if (blocks == 0) return consumed;
                int oldest = blocks > blockStart.length ? blocks % blockStart.length : 0;
                return blockStart[oldest] > played ? blockConsumed[oldest] : consumed;
            }
        }

        synchronized void record(long globalStart, int frames) {
            int i = blocks % blockStart.length;
            blockStart[i] = globalStart; blockConsumed[i] = consumed; blockFrames[i] = frames;
            blockUnits[i] = unitsBefore; blockUnitsEnd[i] = units;
            blocks++;
            consumed += frames;
            unitsBefore = units;
        }

        /** Mixer thread, before render(): marks where this block's units start. */
        void beginBlock() { unitsBefore = units; }

        /** {@link #units} that have been heard (interpolated within a block). */
        public long heardUnits() {
            long played = get().playedFrames();
            synchronized (this) {
                for (int k = 0; k < Math.min(blocks, blockStart.length); k++) {
                    int i = (blocks - 1 - k) % blockStart.length;
                    if (blockStart[i] <= played) {
                        if (blockFrames[i] == 0 || played - blockStart[i] >= AudioOut.BLOCK) return blockUnitsEnd[i];
                        return blockUnits[i] + (blockUnitsEnd[i] - blockUnits[i]) * (played - blockStart[i]) / AudioOut.BLOCK;
                    }
                }
                if (blocks == 0) return units;
                int oldest = blocks > blockStart.length ? blocks % blockStart.length : 0;
                return blockStart[oldest] > played ? blockUnits[oldest] : units;
            }
        }
    }

    private final CopyOnWriteArrayList<Voice> voices = new CopyOnWriteArrayList<>();
    private Sink sink;
    private volatile long written;

    public void add(Voice v) { if (!voices.contains(v)) voices.add(v); }
    public void remove(Voice v) { voices.remove(v); }

    /** Frames the device has played so far (estimated). */
    public long playedFrames() { Sink s = sink; return s == null ? written : Math.max(0, written - s.queued()); }

    /** Output latency in frames: mixed but not yet heard. */
    public int latencyFrames() { Sink s = sink; return s == null ? 0 : s.queued(); }

    private void run() {
        sink = openSink();
        float[] acc = new float[BLOCK * 2], tmp = new float[BLOCK * 2];
        byte[] out = new byte[BLOCK * 4];
        while (true) {
            java.util.Arrays.fill(acc, 0f);
            long start = written;
            for (Voice v : voices) {
                int n;
                v.beginBlock();
                try { n = v.render(tmp, BLOCK); } catch (RuntimeException e) { e.printStackTrace(); voices.remove(v); continue; }
                float l = v.left, r = v.right;
                for (int i = 0; i < n; i++) { acc[2 * i] += tmp[2 * i] * l; acc[2 * i + 1] += tmp[2 * i + 1] * r; }
                v.record(start, n);
            }
            for (int i = 0; i < BLOCK * 2; i++) {
                float f = acc[i];
                int s = f >= 1f ? 32767 : f <= -1f ? -32768 : (int) (f * 32767f);
                out[2 * i] = (byte) s; out[2 * i + 1] = (byte) (s >> 8);
            }
            try {
                sink.write(out);
            } catch (Exception e) {
                System.out.println("[audio] output failed, continuing silent: " + e);
                sink = new PacedSink();
            }
            written += BLOCK;
        }
    }

    private static Sink openSink() {
        String mode = System.getProperty("cocoon.audio", "device");
        try {
            if (mode.startsWith("wav:")) return new WavSink(mode.substring(4));
            if (mode.equals("off")) return new PacedSink();
            return new DeviceSink();
        } catch (Exception e) {
            System.out.println("[audio] no audio device (" + e.getMessage() + "), playing silently");
            return new PacedSink();
        }
    }

    private interface Sink {
        void write(byte[] block) throws Exception;
        /** Frames written but not yet played. */
        int queued();
    }

    private static final class DeviceSink implements Sink {
        private final SourceDataLine line;
        private final int capFrames;
        DeviceSink() throws Exception {
            AudioFormat f = new AudioFormat(RATE, 16, 2, true, false);
            line = AudioSystem.getSourceDataLine(f);
            line.open(f, RATE * 4 * 60 / 1000);   // 60 ms
            line.start();
            capFrames = line.getBufferSize() / 4;
            System.out.println("[audio] " + line.getFormat() + ", buffer " + capFrames + " frames (" + (capFrames * 1000 / RATE) + " ms)");
        }
        @Override public void write(byte[] b) { line.write(b, 0, b.length); }
        @Override public int queued() { return Math.max(0, capFrames - line.available() / 4); }
    }

    /** No device: consumes audio in real time so playback positions advance as they would. */
    private static class PacedSink implements Sink {
        private final long t0 = System.nanoTime();
        private long frames;
        private static final int AHEAD = BLOCK * 3;
        @Override public void write(byte[] b) throws Exception {
            frames += b.length / 4;
            long due = (System.nanoTime() - t0) * RATE / 1_000_000_000L;
            long ahead = frames - due - AHEAD;
            if (ahead > 0) Thread.sleep(ahead * 1000 / RATE, 0);
            out(b);
        }
        void out(byte[] b) throws Exception {}
        @Override public int queued() {
            long due = (System.nanoTime() - t0) * RATE / 1_000_000_000L;
            return (int) Math.max(0, Math.min(frames - due, Integer.MAX_VALUE));
        }
    }

    private static final class WavSink extends PacedSink {
        private final RandomAccessFile f;
        private long bytes;
        private boolean closed;
        WavSink(String path) throws IOException {
            f = new RandomAccessFile(path, "rw");
            f.setLength(0);
            f.write(new byte[44]);
            header();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> { try { synchronized (this) { header(); f.close(); closed = true; } } catch (IOException ignored) {} }));
            System.out.println("[audio] writing " + path);
        }
        @Override synchronized void out(byte[] b) throws IOException { if (closed) return; f.write(b); bytes += b.length; if ((bytes & 0x3FFFF) < b.length) header(); }
        private void header() throws IOException {
            long pos = f.getFilePointer();
            java.nio.ByteBuffer h = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes()).putInt((int) (36 + bytes)).put("WAVE".getBytes()).put("fmt ".getBytes())
             .putInt(16).putShort((short) 1).putShort((short) 2).putInt(RATE).putInt(RATE * 4).putShort((short) 4).putShort((short) 16)
             .put("data".getBytes()).putInt((int) bytes);
            f.seek(0); f.write(h.array()); f.seek(pos);
        }
    }
}
