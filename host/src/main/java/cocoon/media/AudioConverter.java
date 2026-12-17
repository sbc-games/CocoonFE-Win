package cocoon.media;

import static org.bytedeco.ffmpeg.global.avutil.*;
import static org.bytedeco.ffmpeg.global.swresample.*;

import org.bytedeco.ffmpeg.avutil.AVChannelLayout;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.swresample.SwrContext;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.PointerPointer;

/** Converts decoded audio frames (any layout, format, rate) to interleaved PCM (libswresample). */
public final class AudioConverter implements AutoCloseable {
    public final int outFormat, outRate, outChannels;
    private SwrContext swr;
    private int inFormat = -1, inRate = -1, inChannels = -1;
    private long inMask = -2;
    private float speed = 1f, swrSpeed = 1f;
    private BytePointer out;
    private int outCapFrames;
    private final PointerPointer<BytePointer> outPlanes = new PointerPointer<>(1);

    /** outFormat: AV_SAMPLE_FMT_S16 or AV_SAMPLE_FMT_FLT. */
    public AudioConverter(int outFormat, int outRate, int outChannels) {
        this.outFormat = outFormat; this.outRate = outRate; this.outChannels = outChannels;
    }

    /** Playback speed (resampling: pitch follows speed, as in a tape). */
    public void setSpeed(float s) { speed = s; }

    public int bytesPerFrame() { return outChannels * (outFormat == AV_SAMPLE_FMT_S16 ? 2 : 4); }

    /** Converts f; the result is {@link #data()} with the returned number of frames. */
    public int convert(AVFrame f) {
        int ch = f.ch_layout().nb_channels();
        long mask = f.ch_layout().order() == AV_CHANNEL_ORDER_NATIVE ? f.ch_layout().u_mask() : -1;
        if (swr == null || f.format() != inFormat || f.sample_rate() != inRate || ch != inChannels || mask != inMask || speed != swrSpeed) {
            setup(f);
        }
        int need = swr_get_out_samples(swr, f.nb_samples()) + 32;
        if (need > outCapFrames) {
            if (out != null) av_free(out);
            outCapFrames = need * 2;
            long bytes = (long) outCapFrames * bytesPerFrame();
            out = new BytePointer(av_malloc(bytes)).capacity(bytes);
            outFloats = new org.bytedeco.javacpp.FloatPointer(out);
        }
        outPlanes.put(0, out);
        int n = swr_convert(swr, outPlanes, outCapFrames, f.extended_data(), f.nb_samples());
        return Math.max(n, 0);
    }

    /** Remaining buffered output after the last input (end of stream). */
    public int flush() {
        if (swr == null) return 0;
        if (out == null) return 0;
        outPlanes.put(0, out);
        int n = swr_convert(swr, outPlanes, outCapFrames, (PointerPointer<?>) null, 0);
        return Math.max(n, 0);
    }

    public BytePointer data() { return out; }
    private org.bytedeco.javacpp.FloatPointer outFloats;

    /** Copies frames of the last float output (interleaved) into dst at offset off (in floats). */
    public void floats(float[] dst, int off, int frames) { outFloats.position(0).get(dst, off, frames * outChannels); }

    /** The last output as bytes (a view, valid until the next convert). */
    public java.nio.ByteBuffer bytes(int frames) {
        return out.position(0).limit((long) frames * bytesPerFrame()).asByteBuffer().order(java.nio.ByteOrder.nativeOrder());
    }

    /** Drops resampler state (after a seek). */
    public void reset() { if (swr != null) { swr_free(swr); swr = null; } }

    private void setup(AVFrame f) {
        if (swr != null) swr_free(swr);
        swr = swr_alloc();
        AVChannelLayout outLayout = new AVChannelLayout();
        av_channel_layout_default(outLayout, outChannels);
        AVChannelLayout inLayout = f.ch_layout();
        if (inLayout.order() == AV_CHANNEL_ORDER_UNSPEC) {
            inLayout = new AVChannelLayout();
            av_channel_layout_default(inLayout, f.ch_layout().nb_channels());
        }
        av_opt_set_chlayout(swr, "in_chlayout", inLayout, 0);
        av_opt_set_chlayout(swr, "out_chlayout", outLayout, 0);
        // Speed: declare the input as faster than it is, so it is resampled to fewer output frames.
        av_opt_set_int(swr, "in_sample_rate", Math.round(f.sample_rate() * speed), 0);
        av_opt_set_int(swr, "out_sample_rate", outRate, 0);
        av_opt_set_sample_fmt(swr, "in_sample_fmt", f.format(), 0);
        av_opt_set_sample_fmt(swr, "out_sample_fmt", outFormat, 0);
        swr_init(swr);
        inFormat = f.format(); inRate = f.sample_rate(); inChannels = f.ch_layout().nb_channels();
        inMask = f.ch_layout().order() == AV_CHANNEL_ORDER_NATIVE ? f.ch_layout().u_mask() : -1;
        swrSpeed = speed;
    }

    @Override public void close() {
        if (swr != null) swr_free(swr);
        if (out != null) av_free(out);
        swr = null; out = null;
    }
}
