package cocoon.media;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avformat.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

import java.io.Closeable;
import java.io.IOException;
import org.bytedeco.ffmpeg.avcodec.AVCodecParameters;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVIOContext;
import org.bytedeco.ffmpeg.avformat.AVInputFormat;
import org.bytedeco.ffmpeg.avformat.AVStream;
import org.bytedeco.ffmpeg.avformat.Write_packet_Pointer_BytePointer_int;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVDictionaryEntry;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.PointerPointer;

/** An FFmpeg container reader (libavformat): streams, their parameters, packets, seeking. */
public final class Demuxer implements Closeable {
    public static final int AUDIO = AVMEDIA_TYPE_AUDIO, VIDEO = AVMEDIA_TYPE_VIDEO;

    private final MediaInput input;
    private AVFormatContext fmt;
    private AVIOContext avio;
    private Ff.IoState io;

    public Demuxer(MediaInput input) throws IOException {
        this.input = input;
        fmt = avformat_alloc_context();
        String url;
        if (input instanceof MediaInput.Random r) {
            io = new Ff.IoState(r);
            BytePointer buf = new BytePointer(av_malloc(1 << 16));
            avio = avio_alloc_context(buf, 1 << 16, 0, io.key, Ff.READ, (Write_packet_Pointer_BytePointer_int) null, Ff.SEEK);
            fmt.pb(avio);
            fmt.flags(fmt.flags() | 0x0080);   // AVFMT_FLAG_CUSTOM_IO
            url = "";
        } else {
            url = ((MediaInput.Url) input).url;
        }
        int r = avformat_open_input(fmt, url, (AVInputFormat) null, (AVDictionary) null);
        if (r < 0) { fmt = null; close(); throw new IOException("open " + input.name() + ": " + Ff.error(r)); }
        r = avformat_find_stream_info(fmt, (PointerPointer<?>) null);
        if (r < 0) { close(); throw new IOException("probe " + input.name() + ": " + Ff.error(r)); }
    }

    public String name() { return input.name(); }
    public int streamCount() { return fmt.nb_streams(); }
    public AVStream stream(int i) { return fmt.streams(i); }
    public AVCodecParameters params(int i) { return fmt.streams(i).codecpar(); }
    public int type(int i) { return params(i).codec_type(); }

    /** The stream FFmpeg considers best of a type, or -1. */
    public int best(int type) {
        int r = av_find_best_stream(fmt, type, -1, -1, (PointerPointer<?>) null, 0);
        return r < 0 ? -1 : r;
    }

    /** Container duration in microseconds, or -1. */
    public long durationUs() {
        long d = fmt.duration();
        return d == AV_NOPTS_VALUE || d < 0 ? -1 : d;   // AV_TIME_BASE is 1,000,000
    }

    public long streamDurationUs(int i) {
        AVStream s = fmt.streams(i);
        if (s.duration() == AV_NOPTS_VALUE || s.duration() <= 0) return durationUs();
        return av_rescale_q(s.duration(), s.time_base(), av_make_q(1, 1_000_000));
    }

    /** Microseconds from stream time base units (or -1 for "no value"). */
    public long toUs(int stream, long ts) {
        if (ts == AV_NOPTS_VALUE) return -1;
        long us = av_rescale_q(ts, fmt.streams(stream).time_base(), av_make_q(1, 1_000_000));
        long start = fmt.start_time();
        return start == AV_NOPTS_VALUE ? us : us - start;
    }

    /** Next packet of any stream into pkt (caller unrefs). False at end of stream. */
    public boolean read(AVPacket pkt) throws IOException {
        int r = av_read_frame(fmt, pkt);
        if (r == AVERROR_EOF) return false;
        if (r < 0) {
            if (fmt.pb() != null && avio_feof(fmt.pb()) != 0) return false;
            throw new IOException("read " + input.name() + ": " + Ff.error(r));
        }
        return true;
    }

    /** Seeks to the key frame at or before the time (microseconds, from the start of the media). */
    public void seekUs(long us) throws IOException {
        long start = fmt.start_time() == AV_NOPTS_VALUE ? 0 : fmt.start_time();
        int r = av_seek_frame(fmt, -1, Math.max(0, us) + start, AVSEEK_FLAG_BACKWARD);
        if (r < 0) Ff.check(avformat_seek_file(fmt, -1, Long.MIN_VALUE, Math.max(0, us) + start, Long.MAX_VALUE, 0), "seek");
    }

    /** Container or stream metadata value (case-insensitive key), or null. */
    public String metadata(int stream, String key) {
        AVDictionary d = stream < 0 ? fmt.metadata() : fmt.streams(stream).metadata();
        if (d == null || d.isNull()) return null;
        AVDictionaryEntry e = av_dict_get(d, key, null, 0);
        return e == null || e.isNull() ? null : e.value().getString();
    }

    public long bitRate() { return fmt.bit_rate(); }
    public String formatName() { return fmt.iformat() == null ? null : fmt.iformat().name().getString(); }

    /** Rotation in degrees from the stream's display matrix, 0 if none. */
    public int rotation(int stream) {
        AVStream s = fmt.streams(stream);
        var sd = av_packet_side_data_get(s.codecpar().coded_side_data(), s.codecpar().nb_coded_side_data(), AV_PKT_DATA_DISPLAYMATRIX);
        if (sd == null || sd.isNull()) return 0;
        double theta = -av_display_rotation_get(new org.bytedeco.javacpp.IntPointer(sd.data()));
        int deg = (int) Math.round(theta) % 360;
        return deg < 0 ? deg + 360 : deg;
    }

    @Override public void close() {
        if (fmt != null) { avformat_close_input(fmt); fmt = null; }
        if (avio != null) { av_free(avio.buffer()); avio_context_free(avio); avio = null; }
        if (io != null) { io.release(); io = null; }
        input.close();
    }
}
