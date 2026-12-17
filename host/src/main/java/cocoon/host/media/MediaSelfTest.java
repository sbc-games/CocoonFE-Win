package cocoon.host.media;

import static org.bytedeco.ffmpeg.global.avcodec.*;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import cocoon.media.Demuxer;
import cocoon.media.Ff;
import cocoon.media.MediaInput;
import java.nio.ByteBuffer;
import org.bytedeco.ffmpeg.avcodec.AVCodecParameters;
import org.bytedeco.ffmpeg.avcodec.AVPacket;

/**
 * Dev check (-Pcocoon.mediaSelfTest=file): decodes a file's audio through android.media.MediaCodec
 * (synchronous mode) and plays it through android.media.AudioTrack, the way a player app does.
 */
public final class MediaSelfTest {
    private MediaSelfTest() {}

    public static void run(String path) {
        try {
            run0(path);
        } catch (Throwable t) {
            System.out.println("[selftest] FAILED: " + t);
            t.printStackTrace(System.out);
        }
    }

    private static void run0(String path) throws Exception {
        long t0 = System.nanoTime();
        Demuxer dm = new Demuxer(MediaInput.url(path));
        int si = dm.best(Demuxer.AUDIO);
        AVCodecParameters par = dm.params(si);
        String mime = Ff.mime(par.codec_id());
        int rate = par.sample_rate(), ch = par.ch_layout().nb_channels();
        MediaFormat f = MediaFormat.createAudioFormat(mime, rate, ch);
        if (par.extradata_size() > 0) {
            byte[] extra = new byte[par.extradata_size()];
            par.extradata().get(extra);
            f.setByteBuffer("csd-0", ByteBuffer.wrap(extra));
        }
        MediaCodec codec = MediaCodec.createDecoderByType(mime);
        System.out.println("[selftest] " + path + ": " + mime + " " + rate + " Hz " + ch + " ch -> " + codec.getName());
        codec.configure(f, null, null, 0);
        codec.start();

        int mask = ch == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build())
                .setBufferSizeInBytes(min * 4).setTransferMode(AudioTrack.MODE_STREAM).build();
        track.play();

        AVPacket pkt = av_packet_alloc();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false, outputDone = false;
        long written = 0, packets = 0;
        byte[] pcm = new byte[0];
        while (!outputDone) {
            if (!inputDone) {
                int in = codec.dequeueInputBuffer(5000);
                if (in >= 0) {
                    boolean got = false;
                    while (dm.read(pkt)) {
                        if (pkt.stream_index() != si) { av_packet_unref(pkt); continue; }
                        ByteBuffer b = codec.getInputBuffer(in);
                        byte[] data = new byte[pkt.size()];
                        pkt.data().get(data);
                        b.put(data);
                        codec.queueInputBuffer(in, 0, data.length, dm.toUs(si, pkt.pts()), 0);
                        av_packet_unref(pkt);
                        packets++;
                        got = true;
                        break;
                    }
                    if (!got) {
                        codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    }
                }
            }
            int out = codec.dequeueOutputBuffer(info, 5000);
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                System.out.println("[selftest] output format " + codec.getOutputFormat());
            } else if (out >= 0) {
                ByteBuffer b = codec.getOutputBuffer(out);
                if (info.size > 0) {
                    if (pcm.length < info.size) pcm = new byte[info.size];
                    b.get(pcm, 0, info.size);
                    track.write(pcm, 0, info.size);
                    written += info.size / (2 * ch);
                }
                codec.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
            }
        }
        long decodedMs = (System.nanoTime() - t0) / 1_000_000;
        long waitEnd = System.nanoTime() + 3_000_000_000L;   // let it play out, then read the head position
        while (track.getPlaybackHeadPosition() < written && System.nanoTime() < waitEnd) Thread.sleep(20);
        System.out.println("[selftest] packets " + packets + ", frames written " + written + " (" + written * 1000 / rate + " ms), played "
                + track.getPlaybackHeadPosition() + ", wall " + decodedMs + " ms");
        track.stop();
        track.release();
        codec.release();
        av_packet_free(pkt);
        dm.close();
    }
}
