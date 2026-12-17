package cocoon.media;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

import java.io.IOException;
import org.bytedeco.ffmpeg.avcodec.AVPacket;

/** A whole sound decoded to 48 kHz stereo float (SoundPool samples). */
public final class Clip {
    public final float[] data;   // interleaved stereo
    public final int frames;

    private Clip(float[] data, int frames) { this.data = data; this.frames = frames; }

    public static Clip decode(MediaInput in) throws IOException {
        try (Demuxer d = new Demuxer(in)) {
            int s = d.best(Demuxer.AUDIO);
            if (s < 0) throw new IOException("no audio in " + in.name());
            var st = d.stream(s);
            try (Decoder dec = new Decoder(st.codecpar(), st.time_base().num(), st.time_base().den());
                 AudioConverter conv = new AudioConverter(AV_SAMPLE_FMT_FLT, AudioOut.RATE, 2)) {
                float[] out = new float[AudioOut.RATE * 2];
                int n = 0;
                AVPacket p = av_packet_alloc();
                try {
                    boolean eof = false;
                    while (true) {
                        int r = dec.receive();
                        if (r == Decoder.FRAME) {
                            int f = conv.convert(dec.frame);
                            out = ensure(out, n + f);
                            conv.floats(out, n * 2, f);
                            n += f;
                        } else if (r == Decoder.END) {
                            break;
                        } else if (eof) {
                            dec.drain();
                        } else if (d.read(p)) {
                            if (p.stream_index() == s) dec.sendPacket(p);
                            av_packet_unref(p);
                        } else {
                            eof = true;
                            dec.drain();
                        }
                    }
                    int f = conv.flush();
                    if (f > 0) {
                        out = ensure(out, n + f);
                        conv.floats(out, n * 2, f);
                        n += f;
                    }
                } finally {
                    av_packet_free(p);
                }
                return new Clip(out, n);
            }
        }
    }

    private static float[] ensure(float[] a, int frames) {
        if (frames * 2 <= a.length) return a;
        return java.util.Arrays.copyOf(a, Math.max(a.length * 2, frames * 2));
    }
}
