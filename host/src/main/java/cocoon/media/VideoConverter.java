package cocoon.media;

import static org.bytedeco.ffmpeg.global.avutil.*;
import static org.bytedeco.ffmpeg.global.swscale.*;

import java.nio.ByteBuffer;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.swscale.SwsContext;
import org.bytedeco.ffmpeg.swscale.SwsFilter;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.DoublePointer;
import org.bytedeco.javacpp.IntPointer;
import org.bytedeco.javacpp.PointerPointer;

/**
 * Converts decoded video frames to 32-bit pixels for the window (libswscale): BGRA bytes,
 * which are the bitmap's ARGB_8888 memory layout on x86. Also converts to planar YUV 4:2:0
 * for codec output buffers.
 */
public final class VideoConverter implements AutoCloseable {
    private SwsContext sws;
    private int lastCs = -1, lastRange = -1, lastDstFmt = -1;
    private final PointerPointer<BytePointer> dst = new PointerPointer<>(4);
    private final IntPointer dstStride = new IntPointer(4);

    /** Scales f into dstW x dstH BGRA pixels at dst (direct buffer, position 0, capacity >= w*h*4). */
    public void toBgra(AVFrame f, int dstW, int dstH, ByteBuffer out) {
        prepare(f, dstW, dstH, AV_PIX_FMT_BGRA);
        dst.put(0, new BytePointer(out.duplicate().position(0)));
        dstStride.put(0, dstW * 4);
        sws_scale(sws, f.data(), f.linesize(), 0, f.height(), dst, dstStride);
    }

    /** Copies f as I420 (Y plane, then U, then V, no padding) into out at its position. */
    public int toI420(AVFrame f, ByteBuffer out) {
        int w = f.width(), h = f.height(), cw = (w + 1) / 2, ch = (h + 1) / 2;
        int size = w * h + 2 * cw * ch;
        prepare(f, w, h, AV_PIX_FMT_YUV420P);
        ByteBuffer b = out.duplicate();
        int base = b.position();
        dst.put(0, new BytePointer(b.duplicate().position(base)));
        dst.put(1, new BytePointer(b.duplicate().position(base + w * h)));
        dst.put(2, new BytePointer(b.duplicate().position(base + w * h + cw * ch)));
        dstStride.put(0, w).put(1, cw).put(2, cw);
        sws_scale(sws, f.data(), f.linesize(), 0, h, dst, dstStride);
        return size;
    }

    private void prepare(AVFrame f, int dstW, int dstH, int dstFmt) {
        sws = sws_getCachedContext(sws, f.width(), f.height(), f.format(), dstW, dstH, dstFmt,
                SWS_BILINEAR | SWS_ACCURATE_RND, (SwsFilter) null, (SwsFilter) null, (DoublePointer) null);
        int cs = f.colorspace();
        if (cs == AVCOL_SPC_UNSPECIFIED || cs == AVCOL_SPC_RESERVED) cs = f.height() >= 720 ? AVCOL_SPC_BT709 : AVCOL_SPC_SMPTE170M;
        int range = f.color_range() == AVCOL_RANGE_JPEG ? 1 : 0;
        if (cs != lastCs || range != lastRange || dstFmt != lastDstFmt) {
            int swsCs = switch (cs) {
                case AVCOL_SPC_BT709 -> SWS_CS_ITU709;
                case AVCOL_SPC_BT2020_NCL, AVCOL_SPC_BT2020_CL -> SWS_CS_BT2020;
                case AVCOL_SPC_FCC -> SWS_CS_FCC;
                case AVCOL_SPC_SMPTE240M -> SWS_CS_SMPTE240M;
                default -> SWS_CS_ITU601;
            };
            boolean rgb = dstFmt == AV_PIX_FMT_BGRA;
            sws_setColorspaceDetails(sws, sws_getCoefficients(swsCs), range,
                    sws_getCoefficients(rgb ? SWS_CS_DEFAULT : swsCs), rgb ? 1 : range, 0, 1 << 16, 1 << 16);
            lastCs = cs; lastRange = range; lastDstFmt = dstFmt;
        }
    }

    @Override public void close() { if (sws != null) { sws_freeContext(sws); sws = null; } }
}
