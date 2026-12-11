package app.shiyin.music;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import com.getcapacitor.JSArray;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONObject;

final class ShiyinLocalOrganizer {
    private ShiyinLocalOrganizer() {}

    static Uri write(Context context, Uri parent, Uri file, String name, String stem, Map<String, Uri> siblings,
                     JSONObject online, boolean embed, boolean sidecars, JSArray changes, JSArray warnings) throws IOException {
        var resolver = context.getContentResolver();
        Uri lrc = null;
        Uri picture = null;
        for (var sibling : siblings.entrySet()) {
            String candidate = sibling.getKey();
            int dot = candidate.lastIndexOf('.');
            if (dot < 0 || !candidate.substring(0, dot).equalsIgnoreCase(stem)) continue;
            String suffix = candidate.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (suffix.equals("lrc")) lrc = sibling.getValue();
            if (suffix.matches("jpg|jpeg|png|webp|gif|avif")) picture = sibling.getValue();
        }
        String lyrics = online == null ? "" : online.optString("lyrics");
        String coverUrl = online == null ? "" : online.optString("coverUrl");
        ShiyinDownloadTags.Cover cover = null;
        if (embed && lrc != null) {
            byte[] bytes = read(resolver, lrc, 1024 * 1024);
            try {
                lyrics = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().trim();
            } catch (java.nio.charset.CharacterCodingException error) {
                lyrics = new String(bytes, java.nio.charset.Charset.forName("GB18030")).trim();
            }
        }
        try {
            if (embed && picture != null) cover = new ShiyinDownloadTags.Cover(read(resolver, picture, 8 * 1024 * 1024));
            else if (picture == null && !coverUrl.isEmpty()) cover = ShiyinNetwork.downloadCover(coverUrl);
        } catch (IOException error) {
            warnings.put(name + "：无法读取封面：" + error.getMessage());
        }
        if (lyrics.isEmpty() && cover == null) return file;
        boolean embeddedLyrics = false;
        boolean embeddedCover = false;
        if (embed) {
            File staged = File.createTempFile("shiyin-organize-", ".part", context.getCacheDir());
            try {
                try (var input = resolver.openInputStream(file); var output = new FileOutputStream(staged)) {
                    copy(input, output);
                }
                try (var input = new RandomAccessFile(staged, "r")) {
                    var format = ShiyinDownloadTags.audioFormat(input);
                    if (format == null || !format.extension().matches("mp3|flac")) {
                        throw new IOException("仅支持 MP3 和 FLAC 内嵌");
                    }
                    var original = tags(input, format, false, "", null);
                    embeddedLyrics = original.hasLyrics;
                    embeddedCover = ShiyinNetwork.embeddedCover(staged) != null;
                    String newLyrics = embeddedLyrics ? "" : lyrics;
                    var newCover = embeddedCover ? null : cover;
                    if (!newLyrics.isEmpty() || newCover != null) {
                        var written = tags(input, format, true, newLyrics, newCover);
                        if (!newLyrics.isEmpty() && !written.hasLyrics) throw new IOException("歌词标签校验失败");
                        file = replace(resolver, parent, file, name, staged, written);
                        embeddedLyrics |= !newLyrics.isEmpty();
                        embeddedCover |= newCover != null;
                        changes.put(name + "：已内嵌标签");
                    }
                }
            } catch (IOException | RuntimeException error) {
                warnings.put(name + "：内嵌失败：" + error.getMessage());
            } finally {
                staged.delete();
            }
        }
        if (sidecars && lrc == null && !embeddedLyrics && !lyrics.isEmpty()) {
            save(resolver, parent, stem + ".lrc", "application/octet-stream", (lyrics + "\n").getBytes(StandardCharsets.UTF_8));
            changes.put(name + "：已保存同名 LRC");
        }
        if (sidecars && picture == null && !embeddedCover && cover != null) {
            String suffix = cover.mime.equals("image/jpeg") ? "jpg" : cover.mime.replace("image/", "");
            if (suffix.matches("jpg|png|webp|gif|avif")) {
                save(resolver, parent, stem + "." + suffix, cover.mime, cover.bytes);
                changes.put(name + "：已保存同名封面");
            }
        }
        return file;
    }

    private static ShiyinDownloadTags.Header tags(RandomAccessFile input, ShiyinDownloadTags.AudioFormat format,
            boolean embed, String lyrics, ShiyinDownloadTags.Cover cover) throws IOException {
        boolean flac = format.extension().equals("flac");
        input.seek(flac ? format.offset() : 0);
        return flac ? ShiyinDownloadTags.flac(input, embed, "", "", "", lyrics, cover)
                : ShiyinDownloadTags.mp3(input, embed, "", "", "", lyrics, cover);
    }

    private static byte[] read(ContentResolver resolver, Uri file, int limit) throws IOException {
        try (var input = resolver.openInputStream(file); var output = new ByteArrayOutputStream()) {
            if (input == null) throw new IOException("无法读取同名文件");
            byte[] buffer = new byte[8192];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (output.size() + count > limit) throw new IOException("同名文件过大");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        if (input == null || output == null) throw new IOException("无法打开音频文件");
        byte[] buffer = new byte[65536];
        for (int count; (count = input.read(buffer)) != -1;) output.write(buffer, 0, count);
    }

    private static void save(ContentResolver resolver, Uri parent, String name, String mime, byte[] bytes) throws IOException {
        Uri uri = DocumentsContract.createDocument(resolver, parent, mime, name);
        if (uri == null) throw new IOException("无法创建同名文件");
        try {
            try (var cursor = resolver.query(uri, new String[]{Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst() || !name.equals(cursor.getString(0))) throw new IOException("同名文件已存在");
            }
            try (var output = resolver.openOutputStream(uri, "w")) {
                if (output == null) throw new IOException("无法打开同名文件");
                output.write(bytes);
            }
        } catch (IOException | RuntimeException error) {
            remove(resolver, uri);
            throw error;
        }
    }

    private static Uri replace(ContentResolver resolver, Uri parent, Uri original, String name, File source,
                               ShiyinDownloadTags.Header header) throws IOException {
        String token = ".shiyin-" + UUID.randomUUID();
        Uri temporary = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", token + ".part");
        if (temporary == null) throw new IOException("无法创建音频副本");
        Uri backup = null;
        boolean installed = false;
        try {
            try (var input = new FileInputStream(source); var output = resolver.openOutputStream(temporary, "w")) {
                if (output == null) throw new IOException("无法写入音频副本");
                input.getChannel().position(header.offset);
                output.write(header.bytes);
                copy(input, output);
            }
            try (var cursor = resolver.query(temporary, new String[]{Document.COLUMN_SIZE}, null, null, null)) {
                long expected = source.length() - header.offset + header.bytes.length;
                if (cursor == null || !cursor.moveToFirst() || cursor.getLong(0) != expected) throw new IOException("音频副本长度校验失败");
            }
            backup = DocumentsContract.renameDocument(resolver, original, token + ".backup");
            if (backup == null) throw new IOException("无法备份原始音频");
            Uri published = DocumentsContract.renameDocument(resolver, temporary, name);
            if (published == null) throw new IOException("无法替换原始音频");
            installed = true;
            remove(resolver, backup);
            return published;
        } finally {
            if (!installed) {
                remove(resolver, temporary);
                if (backup != null && DocumentsContract.renameDocument(resolver, backup, name) == null) {
                    throw new IOException("原音频已保留在 " + token + ".backup，请手动恢复文件名");
                }
            }
        }
    }

    private static void remove(ContentResolver resolver, Uri uri) {
        try { DocumentsContract.deleteDocument(resolver, uri); } catch (Exception ignored) {}
    }
}
