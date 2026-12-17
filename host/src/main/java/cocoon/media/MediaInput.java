package cocoon.media;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Where encoded media comes from: a path or URL that FFmpeg opens itself, or a byte range the
 * host reads for it (file ranges such as an asset inside the APK, or a copy of a descriptor's
 * bytes when the caller closes its descriptor right after handing it over, as
 * MediaPlayer.setDataSource(Context, Uri) and SoundPool.load do).
 */
public abstract class MediaInput implements AutoCloseable {
    /** Descriptors the host opened on a known file (documents provider, raw resources). */
    private static final Map<FileDescriptor, Path> FD_PATHS = Collections.synchronizedMap(new WeakHashMap<>());

    public static void registerDescriptor(FileDescriptor fd, Path file) { if (fd != null) FD_PATHS.put(fd, file); }

    public static MediaInput url(String url) { return new Url(url); }

    public static MediaInput fileRange(Path file, long offset, long length) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r");
        long size = raf.length();
        long len = length < 0 || offset + length > size ? size - offset : length;
        return new FileRange(file.toString(), raf, offset, len);
    }

    public static MediaInput bytes(byte[] data, String name) { return new Bytes(data, name); }

    /**
     * Bytes [offset, offset+length) of an open descriptor. length &lt; 0 means to the end. The
     * descriptor is not kept: the caller may close it after this returns.
     */
    public static MediaInput descriptor(FileDescriptor fd, long offset, long length) throws IOException {
        Path known = FD_PATHS.get(fd);
        if (known != null) return fileRange(known, offset, length);
        FileChannel ch = new FileInputStream(fd).getChannel();   // not closed: that would close fd
        long size = ch.size();
        long len = length < 0 || offset + length > size ? size - offset : length;
        if (len > Integer.MAX_VALUE - 64) throw new IOException("media too large to copy: " + len);
        ByteBuffer buf = ByteBuffer.allocate((int) len);
        long pos = offset;
        while (buf.hasRemaining()) {
            int n = ch.read(buf, pos);
            if (n < 0) break;
            pos += n;
        }
        byte[] data = buf.array();
        if (buf.position() < data.length) data = java.util.Arrays.copyOf(data, buf.position());
        return new Bytes(data, "fd@" + offset);
    }

    /** A name for logs. */
    public abstract String name();

    @Override public void close() {}

    static final class Url extends MediaInput {
        final String url;
        Url(String url) { this.url = url; }
        @Override public String name() { return url; }
    }

    /** Random-access bytes, read through FFmpeg's custom I/O. */
    abstract static class Random extends MediaInput {
        abstract long size();
        abstract int read(long pos, byte[] b, int off, int len) throws IOException;
    }

    static final class Bytes extends Random {
        private final byte[] data;
        private final String name;
        Bytes(byte[] data, String name) { this.data = data; this.name = name; }
        @Override long size() { return data.length; }
        @Override int read(long pos, byte[] b, int off, int len) {
            if (pos >= data.length) return -1;
            int n = (int) Math.min(len, data.length - pos);
            System.arraycopy(data, (int) pos, b, off, n);
            return n;
        }
        @Override public String name() { return name + " (" + data.length + " bytes)"; }
    }

    static final class FileRange extends Random {
        private final String name;
        private final RandomAccessFile raf;
        private final long offset, length;
        FileRange(String name, RandomAccessFile raf, long offset, long length) { this.name = name; this.raf = raf; this.offset = offset; this.length = length; }
        @Override long size() { return length; }
        @Override synchronized int read(long pos, byte[] b, int off, int len) throws IOException {
            if (pos >= length) return -1;
            raf.seek(offset + pos);
            return raf.read(b, off, (int) Math.min(len, length - pos));
        }
        @Override public String name() { return name + (offset > 0 ? "@" + offset : ""); }
        @Override public void close() { try { raf.close(); } catch (IOException ignored) {} }
    }
}
