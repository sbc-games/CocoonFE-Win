package cocoon.host.media;

import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaFormat;
import cocoon.media.Ff;
import java.util.LinkedHashMap;
import java.util.Map;
import org.robolectric.shadows.MediaCodecInfoBuilder;
import org.robolectric.shadows.ShadowMediaCodecList;

/**
 * The device's codec list (as /vendor/etc/media_codecs*.xml declares it): one software
 * decoder per format FFmpeg can decode, named c2.ffmpeg.&lt;format&gt;.decoder.
 */
public final class MediaCodecs {
    private static final Map<String, String> NAME_TO_MIME = new LinkedHashMap<>(), MIME_TO_NAME = new LinkedHashMap<>();
    private static final Map<String, MediaCodecInfo> INFOS = new LinkedHashMap<>();
    private static boolean registered;

    private MediaCodecs() {}

    public static synchronized void register() {
        if (registered) return;
        registered = true;
        for (var e : Ff.decoders().entrySet()) {
            String mime = e.getKey();
            if (mime.equals("video/av01") && !e.getValue().contains("dav1d")) continue;   // FFmpeg's own AV1 decoder needs a GPU
            String name = "c2.ffmpeg." + mime.substring(mime.indexOf('/') + 1).replace("x-vnd.on2.", "").replace("mp4a-latm", "aac") + ".decoder";
            boolean video = mime.startsWith("video/");
            MediaFormat f = new MediaFormat();
            f.setString(MediaFormat.KEY_MIME, mime);
            if (video) {
                f.setInteger("max-width", 4096);
                f.setInteger("max-height", 4096);
                f.setInteger(MediaFormat.KEY_WIDTH, 16);      // the builder reads width..max-width as the size range
                f.setInteger(MediaFormat.KEY_HEIGHT, 16);
            }
            var caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                    .setMediaFormat(f)
                    .setIsEncoder(false)
                    .setProfileLevels(profiles(mime))
                    .setColorFormats(video ? new int[] {0x7F420888, 19, 0x7F000789} : null)
                    .build();
            MediaCodecInfo info = MediaCodecInfoBuilder.newBuilder()
                    .setName(name).setIsEncoder(false).setIsSoftwareOnly(true).setIsHardwareAccelerated(false).setIsVendor(false)
                    .setCapabilities(caps).build();
            ShadowMediaCodecList.addCodec(info);
            NAME_TO_MIME.put(name, mime);
            MIME_TO_NAME.put(mime, name);
            INFOS.put(name, info);
        }
        System.out.println("[media] decoders: " + String.join(", ", NAME_TO_MIME.keySet()));
        if (Boolean.getBoolean("cocoon.mediaDebug")) {
            for (MediaCodecInfo info : INFOS.values()) {
                for (String t : info.getSupportedTypes()) {
                    var vc = info.getCapabilitiesForType(t).getVideoCapabilities();
                    if (vc == null) continue;
                    System.out.println("[media] " + info.getName() + " widths " + vc.getSupportedWidths() + " heights " + vc.getSupportedHeights()
                            + " fps " + vc.getSupportedFrameRates() + " 1080p30 " + vc.areSizeAndRateSupported(1920, 1080, 30)
                            + " 1080p60 " + vc.areSizeAndRateSupported(1920, 1080, 60) + " align " + vc.getWidthAlignment() + "x" + vc.getHeightAlignment()
                            + " perf " + vc.getSupportedPerformancePoints());
                }
            }
        }
    }

    static String nameFor(String mime) { return MIME_TO_NAME.get(mime); }
    static String mimeFor(String name) { return NAME_TO_MIME.get(name); }
    static MediaCodecInfo info(String name) { return INFOS.get(name); }

    private static CodecProfileLevel pl(int profile, int level) {
        CodecProfileLevel p = new CodecProfileLevel();
        p.profile = profile;
        p.level = level;
        return p;
    }

    private static CodecProfileLevel[] profiles(String mime) {
        switch (mime) {
            case "video/avc": {
                int level = CodecProfileLevel.AVCLevel62;
                return new CodecProfileLevel[] {
                    pl(CodecProfileLevel.AVCProfileBaseline, level), pl(CodecProfileLevel.AVCProfileConstrainedBaseline, level),
                    pl(CodecProfileLevel.AVCProfileMain, level), pl(CodecProfileLevel.AVCProfileExtended, level),
                    pl(CodecProfileLevel.AVCProfileHigh, level), pl(CodecProfileLevel.AVCProfileConstrainedHigh, level),
                    pl(CodecProfileLevel.AVCProfileHigh10, level), pl(CodecProfileLevel.AVCProfileHigh422, level),
                    pl(CodecProfileLevel.AVCProfileHigh444, level)};
            }
            case "video/hevc": {
                int level = CodecProfileLevel.HEVCHighTierLevel62;
                return new CodecProfileLevel[] {
                    pl(CodecProfileLevel.HEVCProfileMain, level), pl(CodecProfileLevel.HEVCProfileMain10, level),
                    pl(CodecProfileLevel.HEVCProfileMainStill, level), pl(CodecProfileLevel.HEVCProfileMain10HDR10, level),
                    pl(CodecProfileLevel.HEVCProfileMain10HDR10Plus, level)};
            }
            case "video/x-vnd.on2.vp9": {
                int level = CodecProfileLevel.VP9Level62;
                return new CodecProfileLevel[] {
                    pl(CodecProfileLevel.VP9Profile0, level), pl(CodecProfileLevel.VP9Profile1, level),
                    pl(CodecProfileLevel.VP9Profile2, level), pl(CodecProfileLevel.VP9Profile3, level)};
            }
            case "video/x-vnd.on2.vp8":
                return new CodecProfileLevel[] {pl(CodecProfileLevel.VP8ProfileMain, CodecProfileLevel.VP8Level_Version3)};
            case "video/av01": {
                int level = CodecProfileLevel.AV1Level73;
                return new CodecProfileLevel[] {pl(CodecProfileLevel.AV1ProfileMain8, level), pl(CodecProfileLevel.AV1ProfileMain10, level)};
            }
            case "video/mp4v-es":
                return new CodecProfileLevel[] {
                    pl(CodecProfileLevel.MPEG4ProfileSimple, CodecProfileLevel.MPEG4Level6),
                    pl(CodecProfileLevel.MPEG4ProfileAdvancedSimple, CodecProfileLevel.MPEG4Level5)};
            case "video/3gpp":
                return new CodecProfileLevel[] {pl(CodecProfileLevel.H263ProfileBaseline, CodecProfileLevel.H263Level70)};
            case "audio/mp4a-latm":
                return new CodecProfileLevel[] {
                    pl(CodecProfileLevel.AACObjectLC, 0), pl(CodecProfileLevel.AACObjectHE, 0),
                    pl(CodecProfileLevel.AACObjectHE_PS, 0), pl(CodecProfileLevel.AACObjectMain, 0),
                    pl(CodecProfileLevel.AACObjectLD, 0), pl(CodecProfileLevel.AACObjectELD, 0), pl(CodecProfileLevel.AACObjectXHE, 0)};
            default:
                return new CodecProfileLevel[0];
        }
    }
}
