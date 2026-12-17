package cocoon.media;

/** Developer check of the media engine without the app: decode and play files to the mixer. */
public final class EngineCheck {
    public static void main(String[] a) throws Exception {
        for (String f : a) {
            if (f.startsWith("device:")) {
                // Output device check with silence: the mixer must consume audio in real time.
                long ms = Long.parseLong(f.substring(7));
                AudioOut out = AudioOut.get();
                Thread.sleep(300);
                long p0 = out.playedFrames(), t0 = System.nanoTime();
                Thread.sleep(ms);
                long played = out.playedFrames() - p0, wall = (System.nanoTime() - t0) / 1_000_000;
                System.out.println("device: played " + played + " frames in " + wall + " ms = " + (played * 1000 / AudioOut.RATE) + " ms of audio, latency " + out.latencyFrames() * 1000 / AudioOut.RATE + " ms");
            } else if (f.startsWith("clip:")) {
                long t = System.nanoTime();
                Clip c = Clip.decode(MediaInput.url(f.substring(5)));
                System.out.printf("clip %s: %d frames (%.2f s), decoded in %d ms, peak %.3f%n", f, c.frames, c.frames / 48000.0, (System.nanoTime() - t) / 1_000_000, peak(c.data));
            } else if (f.startsWith("play:")) {
                String[] p = f.substring(5).split(",");
                Player pl = new Player(MediaInput.url(p[0]), new Player.Events() {
                    public void completed() { System.out.println("completed"); }
                    public void seekComplete() { System.out.println("seek complete"); }
                    public void error(int w, int e) { System.out.println("error " + w + "," + e); }
                });
                pl.setLooping(p.length > 2);
                System.out.println("duration " + pl.durationUs() / 1000 + " ms");
                pl.start();
                long end = System.currentTimeMillis() + Long.parseLong(p[1]);
                while (System.currentTimeMillis() < end) { Thread.sleep(500); System.out.println("position " + pl.positionUs() / 1000 + " ms playing=" + pl.isPlaying()); }
                pl.close();
            }
        }
        System.exit(0);
    }

    private static float peak(float[] d) { float m = 0; for (float v : d) m = Math.max(m, Math.abs(v)); return m; }
}
