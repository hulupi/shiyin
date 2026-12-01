package app.shiyin.music;

import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class ShiyinDownloadTags {
    private static final int LIMIT = 16 * 1024 * 1024;

    static final class Cover {
        final byte[] bytes;
        final String mime;
        final int width, height;

        Cover(byte[] bytes) throws IOException {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outMimeType == null || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw new IOException("Invalid cover");
            }
            this.bytes = bytes;
            mime = bounds.outMimeType;
            width = bounds.outWidth;
            height = bounds.outHeight;
        }
    }

    static final class Header {
        final byte[] bytes;
        final long offset;
        final boolean hasLyrics;

        Header(byte[] bytes, long offset, boolean hasLyrics) {
            this.bytes = bytes;
            this.offset = offset;
            this.hasLyrics = hasLyrics;
        }
    }

    private static byte[] utf8(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private static int uint(byte[] bytes, int offset, int width, int bits) throws IOException {
        int value = 0;
        for (int i = 0; i < width; i++) {
            int digit = bytes[offset + i] & 255;
            if (digit >= (1 << bits)) throw new IOException("Invalid metadata length");
            value = (value << bits) | digit;
        }
        return value;
    }

    private static void size(ByteArrayOutputStream output, int value, int width, int bits) {
        for (int i = width - 1; i >= 0; i--) output.write((value >>> (i * bits)) & ((1 << bits) - 1));
    }

    private static byte[] read(RandomAccessFile input, int length) throws IOException {
        if (length < 0 || length > LIMIT || length > input.length() - input.getFilePointer()) {
            throw new IOException("Invalid metadata length");
        }
        byte[] result = new byte[length];
        input.readFully(result);
        return result;
    }

    private static void frame(ByteArrayOutputStream output, int version, String id, byte[] prefix, byte[] data) throws IOException {
        output.write(utf8(id));
        size(output, prefix.length + data.length, 4, version == 4 ? 7 : 8);
        output.write(new byte[2]);
        output.write(prefix);
        output.write(data);
    }

    private static byte[] text(String value, int version) {
        return version == 4 ? utf8(value) : value.getBytes(StandardCharsets.UTF_16);
    }

    static Header mp3(RandomAccessFile input, boolean embed, String title, String artist, String album,
                      String lyrics, Cover cover) throws IOException {
        byte[] original = read(input, 10);
        int version = 3;
        long offset = 0;
        boolean existingLyrics = false;
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        if (original[0] == 'I' && original[1] == 'D' && original[2] == '3') {
            version = original[3];
            if ((version != 3 && version != 4) || original[5] != 0) throw new IOException("Unsupported ID3 header");
            byte[] body = read(input, uint(original, 6, 4, 7));
            offset = input.getFilePointer();
            for (int cursor = 0; cursor + 10 <= body.length && body[cursor] != 0;) {
                String id = new String(body, cursor, 4, StandardCharsets.US_ASCII);
                int length = uint(body, cursor + 4, 4, version == 4 ? 7 : 8);
                if (length < 0 || length > body.length - cursor - 10) throw new IOException("Truncated ID3 frame");
                boolean lyricFrame = id.equals("USLT") || id.equals("SYLT");
                existingLyrics |= lyricFrame && length > 0;
                boolean replaced = id.equals("TIT2") && !title.isEmpty() || id.equals("TPE1") && !artist.isEmpty()
                    || id.equals("TALB") && !album.isEmpty() || lyricFrame && !lyrics.isEmpty()
                    || id.equals("APIC") && cover != null;
                if (embed && !replaced) frames.write(body, cursor, length + 10);
                cursor += length + 10;
            }
        } else if ((original[0] & 255) != 255 || (original[1] & 224) != 224) {
            throw new IOException("Not MP3");
        }
        if (!embed) return new Header(new byte[0], 0, existingLyrics);

        byte encoding = (byte) (version == 4 ? 3 : 1);
        if (!title.isEmpty()) frame(frames, version, "TIT2", new byte[]{encoding}, text(title, version));
        if (!artist.isEmpty()) frame(frames, version, "TPE1", new byte[]{encoding}, text(artist, version));
        if (!album.isEmpty()) frame(frames, version, "TALB", new byte[]{encoding}, text(album, version));
        if (!lyrics.isEmpty()) {
            byte[] prefix = version == 4 ? new byte[]{encoding, 'u', 'n', 'd', 0}
                : new byte[]{encoding, 'u', 'n', 'd', (byte) 0xfe, (byte) 0xff, 0, 0};
            frame(frames, version, "USLT", prefix, text(lyrics, version));
        }
        if (cover != null) {
            ByteArrayOutputStream prefix = new ByteArrayOutputStream();
            prefix.write(0);
            prefix.write(utf8(cover.mime));
            prefix.write(new byte[]{0, 3, 0});
            frame(frames, version, "APIC", prefix.toByteArray(), cover.bytes);
        }
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        header.write(new byte[]{'I', 'D', '3', (byte) version, 0, 0});
        size(header, frames.size(), 4, 7);
        frames.writeTo(header);
        return new Header(header.toByteArray(), offset, existingLyrics || !lyrics.isEmpty());
    }

    private static byte[] field(ByteBuffer source) throws IOException {
        if (source.remaining() < 4) throw new IOException("Truncated FLAC comment");
        int length = source.getInt();
        if (length < 0 || length > source.remaining()) throw new IOException("Invalid FLAC comment");
        byte[] field = new byte[length];
        source.get(field);
        return field;
    }

    private static void field(ByteArrayOutputStream output, byte[] value) throws IOException {
        output.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.length).array());
        output.write(value);
    }

    static Header flac(RandomAccessFile input, boolean embed, String title, String artist, String album,
                       String lyrics, Cover cover) throws IOException {
        if (input.readInt() != 0x664c6143) throw new IOException("Not FLAC");
        List<byte[]> blocks = new ArrayList<>();
        List<Integer> types = new ArrayList<>();
        List<byte[]> comments = new ArrayList<>();
        byte[] vendor = utf8("拾音");
        boolean last;
        boolean existingLyrics = false;
        do {
            byte[] header = read(input, 4);
            int type = header[0] & 127;
            last = (header[0] & 128) != 0;
            int length = uint(header, 1, 3, 8);
            if (input.getFilePointer() + length > LIMIT) throw new IOException("FLAC metadata too large");
            byte[] block = read(input, length);
            if (type == 4) {
                ByteBuffer source = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN);
                vendor = field(source);
                if (source.remaining() < 4) throw new IOException("Truncated FLAC comment count");
                int count = source.getInt();
                if (count < 0 || count > source.remaining() / 4 || count > 100000) throw new IOException("Invalid FLAC comment count");
                for (int i = 0; i < count; i++) {
                    byte[] value = field(source);
                    String entry = new String(value, StandardCharsets.UTF_8);
                    int separator = entry.indexOf('=');
                    String key = separator < 0 ? "" : entry.substring(0, separator).toUpperCase(Locale.ROOT);
                    boolean lyricField = key.equals("LYRICS") || key.equals("UNSYNCEDLYRICS");
                    existingLyrics |= lyricField && separator + 1 < entry.length();
                    boolean replaced = key.equals("TITLE") && !title.isEmpty() || key.equals("ARTIST") && !artist.isEmpty()
                        || key.equals("ALBUM") && !album.isEmpty() || lyricField && !lyrics.isEmpty();
                    if (embed && !replaced) comments.add(value);
                }
            } else if (embed && type != 1 && !(type == 6 && cover != null && block.length >= 4
                    && ByteBuffer.wrap(block).getInt() == 3)) {
                types.add(type);
                blocks.add(block);
            }
        } while (!last);
        if (!embed) return new Header(new byte[0], 0, existingLyrics);
        if (types.isEmpty() || types.get(0) != 0) throw new IOException("Missing FLAC stream info");
        if (!title.isEmpty()) comments.add(utf8("TITLE=" + title));
        if (!artist.isEmpty()) comments.add(utf8("ARTIST=" + artist));
        if (!album.isEmpty()) comments.add(utf8("ALBUM=" + album));
        if (!lyrics.isEmpty()) comments.add(utf8("LYRICS=" + lyrics));
        ByteArrayOutputStream commentBlock = new ByteArrayOutputStream();
        field(commentBlock, vendor);
        commentBlock.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(comments.size()).array());
        for (byte[] comment : comments) field(commentBlock, comment);
        types.add(4);
        blocks.add(commentBlock.toByteArray());
        if (cover != null) {
            ByteArrayOutputStream picture = new ByteArrayOutputStream();
            DataOutputStream data = new DataOutputStream(picture);
            byte[] mime = utf8(cover.mime);
            data.writeInt(3);
            data.writeInt(mime.length);
            data.write(mime);
            data.writeInt(0);
            data.writeInt(cover.width);
            data.writeInt(cover.height);
            data.writeInt(24);
            data.writeInt(0);
            data.writeInt(cover.bytes.length);
            data.write(cover.bytes);
            types.add(6);
            blocks.add(picture.toByteArray());
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.write(utf8("fLaC"));
        for (int i = 0; i < blocks.size(); i++) {
            byte[] block = blocks.get(i);
            if (block.length > 0xffffff) throw new IOException("FLAC block too large");
            output.write(types.get(i) | (i == blocks.size() - 1 ? 128 : 0));
            size(output, block.length, 3, 8);
            output.write(block);
        }
        return new Header(output.toByteArray(), input.getFilePointer(), existingLyrics || !lyrics.isEmpty());
    }
}
