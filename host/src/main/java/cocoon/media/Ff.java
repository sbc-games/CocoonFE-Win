package cocoon.media;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avutil.*;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.bytedeco.ffmpeg.avformat.Read_packet_Pointer_BytePointer_int;
import org.bytedeco.ffmpeg.avformat.Seek_Pointer_long_int;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.LongPointer;
import org.bytedeco.javacpp.Pointer;

/** FFmpeg helpers: errors, Android MIME types, and custom I/O over {@link MediaInput.Random}. */
public final class Ff {
    private Ff() {}

    static {
        av_log_set_level(AV_LOG_ERROR);
    }

    public static String error(int code) {
        BytePointer b = new BytePointer(256);
        av_strerror(code, b, 256);
        return b.getString() + " (" + code + ")";
    }

    static int check(int code, String what) throws IOException {
        if (code < 0) throw new IOException(what + ": " + error(code));
        return code;
    }

    // ---- Android MIME types <-> FFmpeg codec ids ----

    private static final Object[][] MIMES = {
        {"video/avc", AV_CODEC_ID_H264}, {"video/hevc", AV_CODEC_ID_HEVC},
        {"video/x-vnd.on2.vp8", AV_CODEC_ID_VP8}, {"video/x-vnd.on2.vp9", AV_CODEC_ID_VP9},
        {"video/av01", AV_CODEC_ID_AV1}, {"video/mp4v-es", AV_CODEC_ID_MPEG4},
        {"video/3gpp", AV_CODEC_ID_H263}, {"video/mpeg2", AV_CODEC_ID_MPEG2VIDEO},
        {"audio/mp4a-latm", AV_CODEC_ID_AAC}, {"audio/vorbis", AV_CODEC_ID_VORBIS},
        {"audio/opus", AV_CODEC_ID_OPUS}, {"audio/mpeg", AV_CODEC_ID_MP3},
        {"audio/flac", AV_CODEC_ID_FLAC}, {"audio/3gpp", AV_CODEC_ID_AMR_NB},
        {"audio/amr-wb", AV_CODEC_ID_AMR_WB}, {"audio/g711-alaw", AV_CODEC_ID_PCM_ALAW},
        {"audio/g711-mlaw", AV_CODEC_ID_PCM_MULAW}, {"audio/ac3", AV_CODEC_ID_AC3},
        {"audio/eac3", AV_CODEC_ID_EAC3}, {"audio/raw", AV_CODEC_ID_PCM_S16LE},
    };

    public static int codecId(String mime) {
        if (mime == null) return AV_CODEC_ID_NONE;
        for (Object[] m : MIMES) if (m[0].equals(mime)) return (Integer) m[1];
        return AV_CODEC_ID_NONE;
    }

    public static String mime(int codecId) {
        for (Object[] m : MIMES) if ((Integer) m[1] == codecId) return (String) m[0];
        return null;
    }

    /** MIME types with a usable FFmpeg decoder, with that decoder's name. */
    public static Map<String, String> decoders() {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (Object[] m : MIMES) {
            var c = avcodec_find_decoder((Integer) m[1]);
            if (c != null && !c.isNull()) out.put((String) m[0], c.name().getString());
        }
        return out;
    }

    // ---- custom I/O: one shared read and seek callback, the opaque pointer selects the input ----

    private static final Map<Long, IoState> IO = new ConcurrentHashMap<>();
    private static final AtomicLong IDS = new AtomicLong(1);

    static final class IoState {
        final MediaInput.Random in;
        final LongPointer key = new LongPointer(1);
        long pos;
        byte[] tmp = new byte[1 << 16];
        IoState(MediaInput.Random in) { this.in = in; key.put(IDS.getAndIncrement()); IO.put(key.address(), this); }
        void release() { IO.remove(key.address()); key.close(); }
    }

    static final Read_packet_Pointer_BytePointer_int READ = new Read_packet_Pointer_BytePointer_int() {
        @Override public int call(Pointer opaque, BytePointer buf, int size) {
            IoState s = IO.get(opaque.address());
            if (s == null) return AVERROR_EOF;
            try {
                if (s.tmp.length < size) s.tmp = new byte[size];
                int n = s.in.read(s.pos, s.tmp, 0, size);
                if (n <= 0) return AVERROR_EOF;
                buf.position(0).put(s.tmp, 0, n);
                s.pos += n;
                return n;
            } catch (IOException e) {
                return AVERROR_EOF;
            }
        }
    };

    static final Seek_Pointer_long_int SEEK = new Seek_Pointer_long_int() {
        @Override public long call(Pointer opaque, long offset, int whence) {
            IoState s = IO.get(opaque.address());
            if (s == null) return -1;
            int w = whence & ~AVSEEK_FORCE;
            if ((w & AVSEEK_SIZE) != 0) return s.in.size();
            long p = switch (w) { case 0 -> offset; case 1 -> s.pos + offset; case 2 -> s.in.size() + offset; default -> -1; };
            if (p < 0) return -1;
            s.pos = p;
            return p;
        }
    };

    private static final int AVSEEK_SIZE = 0x10000, AVSEEK_FORCE = 0x20000;
}
