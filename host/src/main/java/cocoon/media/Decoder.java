package cocoon.media;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVCodecParameters;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.PointerPointer;

/**
 * An FFmpeg decoder (libavcodec). Timestamps are microseconds. Feed with {@link #send},
 * collect with {@link #receive} until it returns false, {@link #drain} at end of stream.
 */
public final class Decoder implements Closeable {
    private final AVCodecContext ctx;
    private final AVPacket pkt = av_packet_alloc();
    public final AVFrame frame = av_frame_alloc();
    public final boolean video;
    private boolean draining;

    /** From a demuxer stream's parameters. */
    public Decoder(AVCodecParameters par, int timeBaseNum, int timeBaseDen) throws IOException {
        AVCodec codec = avcodec_find_decoder(par.codec_id());
        if (codec == null || codec.isNull()) throw new IOException("no decoder for " + avcodec_get_name(par.codec_id()).getString());
        ctx = avcodec_alloc_context3(codec);
        Ff.check(avcodec_parameters_to_context(ctx, par), "decoder parameters");
        ctx.pkt_timebase(av_make_q(timeBaseNum, timeBaseDen));
        video = par.codec_type() == AVMEDIA_TYPE_VIDEO;
        open(codec);
    }

    /** From an Android media format: codec id, sizes and codec-specific data. */
    public Decoder(int codecId, int width, int height, int sampleRate, int channels, byte[] extradata) throws IOException {
        AVCodec codec = avcodec_find_decoder(codecId);
        if (codec == null || codec.isNull()) throw new IOException("no decoder for " + avcodec_get_name(codecId).getString());
        ctx = avcodec_alloc_context3(codec);
        video = codec.type() == AVMEDIA_TYPE_VIDEO;
        if (video) { ctx.width(width); ctx.height(height); }
        else {
            ctx.sample_rate(sampleRate);
            if (channels > 0) av_channel_layout_default(ctx.ch_layout(), channels);
            if (codecId == AV_CODEC_ID_PCM_S16LE) ctx.sample_fmt(AV_SAMPLE_FMT_S16);
        }
        if (extradata != null && extradata.length > 0) {
            BytePointer ed = new BytePointer(av_mallocz(extradata.length + AV_INPUT_BUFFER_PADDING_SIZE));
            ed.put(extradata, 0, extradata.length);
            ctx.extradata(ed);
            ctx.extradata_size(extradata.length);
        }
        ctx.pkt_timebase(av_make_q(1, 1_000_000));
        open(codec);
    }

    private void open(AVCodec codec) throws IOException {
        if (video) {
            ctx.thread_count(Math.max(1, Math.min(6, Runtime.getRuntime().availableProcessors() / 2)));
            ctx.thread_type(1 | 2);   // FF_THREAD_FRAME | FF_THREAD_SLICE
        }
        Ff.check(avcodec_open2(ctx, codec, (PointerPointer<?>) null), "open decoder " + codec.name().getString());
    }

    public String name() { return ctx.codec().name().getString(); }
    public int sampleRate() { return ctx.sample_rate(); }
    public int channels() { return ctx.ch_layout().nb_channels(); }
    public int width() { return ctx.width(); }
    public int height() { return ctx.height(); }

    /** Sends a demuxed packet as is. Returns false if the decoder is full (receive first). */
    public boolean sendPacket(AVPacket p) throws IOException {
        int r = avcodec_send_packet(ctx, p);
        if (r == AVERROR_EAGAIN()) return false;
        if (r < 0 && r != AVERROR_EOF) {
            if (r == AVERROR_INVALIDDATA) return true;   // skip a corrupt packet, as players do
            throw new IOException("decode: " + Ff.error(r));
        }
        return true;
    }

    /** Sends one access unit. Returns false if the decoder is full (receive first, then resend). */
    public boolean send(ByteBuffer data, int offset, int size, long ptsUs, boolean key) throws IOException {
        av_packet_unref(pkt);
        Ff.check(av_new_packet(pkt, size), "packet");
        BytePointer d = pkt.data();
        for (int i = 0; i < size; ) {
            int n = Math.min(size - i, 1 << 16);
            byte[] tmp = scratch(n);
            data.get(offset + i, tmp, 0, n);
            d.position(i).put(tmp, 0, n);
            i += n;
        }
        d.position(0);
        pkt.pts(ptsUs);
        pkt.dts(AV_NOPTS_VALUE);
        if (key) pkt.flags(pkt.flags() | AV_PKT_FLAG_KEY);
        boolean ok = sendPacket(pkt);
        if (ok) av_packet_unref(pkt);
        return ok;
    }

    private byte[] scratch;
    private byte[] scratch(int n) { if (scratch == null || scratch.length < n) scratch = new byte[Math.max(n, 1 << 16)]; return scratch; }

    /** Signals end of input. */
    public void drain() throws IOException {
        if (draining) return;
        draining = true;
        int r = avcodec_send_packet(ctx, (AVPacket) null);
        if (r < 0 && r != AVERROR_EOF) throw new IOException("drain: " + Ff.error(r));
    }

    public static final int FRAME = 0, AGAIN = 1, END = 2;

    /** Next decoded frame into {@link #frame}: FRAME, AGAIN (needs input) or END (drained). */
    public int receive() throws IOException {
        int r = avcodec_receive_frame(ctx, frame);
        if (r == 0) return FRAME;
        if (r == AVERROR_EAGAIN()) return AGAIN;
        if (r == AVERROR_EOF) return END;
        if (r == AVERROR_INVALIDDATA) return AGAIN;
        throw new IOException("decode: " + Ff.error(r));
    }

    /** The frame's presentation time in microseconds (with the decoder's time base), or -1. */
    public long frameTimeUs() {
        long t = frame.best_effort_timestamp();
        if (t == AV_NOPTS_VALUE) t = frame.pts();
        if (t == AV_NOPTS_VALUE) return -1;
        return av_rescale_q(t, ctx.pkt_timebase(), av_make_q(1, 1_000_000));
    }

    public void flush() {
        avcodec_flush_buffers(ctx);
        draining = false;
    }

    @Override public void close() {
        av_frame_free(frame);
        av_packet_free(pkt);
        avcodec_free_context(ctx);
    }
}
