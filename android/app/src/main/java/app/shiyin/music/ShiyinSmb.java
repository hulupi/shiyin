package app.shiyin.music;

import android.net.Uri;
import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.annotation.ActivityCallback;
import com.hierynomus.msfscc.fileinformation.FileStandardInformation;
import java.util.ArrayDeque;
import java.util.Properties;
import jcifs.config.PropertyConfiguration;
import jcifs.context.BaseContext;
import jcifs.smb.NtlmPasswordAuthenticator;
import jcifs.smb.SmbFile;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

@UnstableApi
@CapacitorPlugin(name = "ShiyinSmb")
public class ShiyinSmb extends Plugin {
    static final String SCHEME = "shiyin-smb";
    private static final SmbConfig CONFIG = SmbConfig.builder()
        .withTimeout(15, TimeUnit.SECONDS).withSoTimeout(15, TimeUnit.SECONDS).build();
    private static volatile Login active;
    private static volatile Login saved;

    @Override public void load() {
        android.content.SharedPreferences prefs = preferences();
        String id = prefs.getString("id", "");
        saved = id.isEmpty() ? null : new Login(id, prefs.getString("host", ""),
            prefs.getString("user", ""), prefs.getString("password", ""), "");
        String connectedId = prefs.getString("connected-id", "");
        active = connectedId.isEmpty() ? saved : new Login(connectedId, prefs.getString("connected-host", ""),
            prefs.getString("connected-user", ""), prefs.getString("connected-password", ""), "");
    }

    private android.content.SharedPreferences preferences() {
        return getContext().getSharedPreferences("shiyin-smb", android.content.Context.MODE_PRIVATE);
    }

    @PluginMethod public void loadDraft(PluginCall call) {
        android.content.SharedPreferences prefs = preferences();
        JSObject result = new JSObject();
        Login login = active;
        if (login != null) {
            call.resolve(result.put("host", login.host).put("user", login.user)
                .put("password", login.password).put("root", itemUri(login, Collections.emptyList()).toString()));
            return;
        }
        for (String key : new String[] { "host", "user", "password" }) {
            result.put(key, prefs.getString("draft-" + key, ""));
        }
        call.resolve(result);
    }

    @PluginMethod public void saveDraft(PluginCall call) {
        android.content.SharedPreferences.Editor editor = preferences().edit();
        for (String key : new String[] { "host", "user", "password" }) {
            editor.putString("draft-" + key, call.getString(key, ""));
        }
        editor.apply();
        call.resolve();
    }

    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private static class Login {
        final String id;
        final String host, user, password, domain;

        Login(String id, String host, String user, String password, String domain) {
            this.id = id;
            this.host = host;

            this.user = user;
            this.password = password;
            this.domain = domain;
        }
    }

    private static DiskShare connect(Connection connection, Login login, String share) {
        return (DiskShare) connection.authenticate(
            new AuthenticationContext(login.user, login.password.toCharArray(), login.domain)
        ).connectShare(share);
    }

    private static String path(List<String> segments) {
        for (String part : segments) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")
                || part.contains("/") || part.contains("\\") || part.contains(":") || part.indexOf(0) >= 0) {
                throw new IllegalArgumentException("无效的共享路径");
            }
        }
        return String.join("\\", segments);
    }

    private static Uri itemUri(Login login, List<String> segments) {
        Uri.Builder result = new Uri.Builder().scheme(SCHEME).authority(login.id);
        for (String segment : segments) result.appendPath(segment);
        return result.build();
    }

    private static JSObject entry(String name, Uri uri, boolean directory, long size) {
        JSObject item = new JSObject();
        item.put("name", name);
        item.put("directory", directory);
        item.put("uri", uri.toString());
        item.put("size", size);
        return item;
    }

    private static JSObject listing(JSArray entries, Uri root) {
        JSObject result = new JSObject();
        result.put("entries", entries);
        result.put("root", root.toString());
        return result;
    }

    private static JSObject shares(Login login) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("jcifs.smb.client.minVersion", "SMB202");
        properties.setProperty("jcifs.smb.client.maxVersion", "SMB311");
        properties.setProperty("jcifs.smb.client.connTimeout", "10000");
        properties.setProperty("jcifs.smb.client.responseTimeout", "15000");
        JSArray entries = new JSArray();
        var base = new BaseContext(new PropertyConfiguration(properties));
        try (SmbFile server = new SmbFile("smb://" + login.host + "/",
                base.withCredentials(new NtlmPasswordAuthenticator(login.domain, login.user, login.password)))) {
            for (String raw : server.list()) {
                String name = raw.replaceAll("/+$", "");
                if (name.isEmpty() || name.endsWith("$")) continue;
                entries.put(entry(name, itemUri(login, Collections.singletonList(name)), true, 0));
            }
        } finally {
            base.close();
        }
        return listing(entries, itemUri(login, Collections.emptyList()));
    }

    @PluginMethod public void openShare(PluginCall call) {
        String host = call.getString("host", "").trim();
        String user = call.getString("user", "").trim();
        if (!host.matches("[A-Za-z0-9._-]+") || user.isEmpty()) {
            call.reject("请填写 NAS 地址和用户名");
            return;
        }
        io.execute(() -> {
            try {
                Login previous = active;
                if (previous == null || !previous.host.equalsIgnoreCase(host) || !previous.user.equals(user)) {
                    previous = saved;
                }
                String id = previous != null && previous.host.equalsIgnoreCase(host) && previous.user.equals(user)
                    ? previous.id : UUID.randomUUID().toString();
                Login login = new Login(id, host, user, call.getString("password", ""), "");
                String directory = call.getString("directory", "").trim();
                JSObject result;
                if (directory.isEmpty()) {
                    result = shares(login);
                } else {
                    List<String> segments = new ArrayList<>();
                    for (String segment : directory.split("/")) {
                        if (!segment.isEmpty()) segments.add(segment);
                    }
                    smbDirectory(login, itemUri(login, segments), false, ignored -> {});
                    result = listing(new JSArray(), itemUri(login, Collections.emptyList()));
                }
                if (!preferences().edit().putString("connected-id", id).putString("connected-host", host)
                        .putString("connected-user", user).putString("connected-password", login.password).commit()) {
                    call.reject("无法保存 SMB 连接");
                    return;
                }
                active = login;
                call.resolve(result);
            } catch (Exception error) {
                call.reject("无法读取 SMB 目录，请检查 NAS 地址、账号和共享权限");
            }
        });
    }

    private static boolean isAudio(String name) {
        return name.toLowerCase(Locale.ROOT).matches(".+\\.(mp3|flac|m4a|aac|wav|ogg|opus)$");
    }

    private static boolean directory(long attributes) {
        return (attributes & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
    }

    private static boolean hiddenEntry(String name, long attributes) {
        return name.startsWith(".") || (attributes & FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.getValue()) != 0;
    }

    private static List<String> child(List<String> parent, String name) {
        List<String> result = new ArrayList<>(parent);
        result.add(name);
        return result;
    }

    private static JSObject smbDirectory(Login login, Uri uri, boolean scan, IntConsumer progress) throws IOException {
        List<String> segments = uri.getPathSegments();
        if (segments.isEmpty()) throw new IOException("请选择共享文件夹");
        path(segments);
        JSArray entries = new JSArray();
        int failures = 0;
        int scanned = 0;
        try (SMBClient client = new SMBClient(CONFIG);
             Connection connection = client.connect(login.host);
             DiskShare share = connect(connection, login, segments.get(0))) {
            ArrayDeque<List<String>> pending = new ArrayDeque<>();
            pending.add(segments);
            while (!pending.isEmpty()) {
                List<String> folder = pending.removeFirst();
                List<com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation> items;
                try {
                    items = share.list(path(folder.subList(1, folder.size())));
                } catch (RuntimeException error) {
                    if (folder.equals(segments)) throw error;
                    failures++;
                    continue;
                }
                for (var item : items) {
                    String name = item.getFileName();
                    long attributes = item.getFileAttributes();
                    if (hiddenEntry(name, attributes)) continue;
                    List<String> target = child(folder, name);
                    Uri targetUri = itemUri(login, target);
                    if (directory(attributes)) {
                        if (scan) pending.add(target);
                        else entries.put(entry(name, targetUri, true, 0));
                    } else if (scan && isAudio(name)) {
                        JSObject song = entry(name, targetUri, false, item.getEndOfFile());
                        song.put("modified", item.getLastWriteTime().toEpochMillis());
                        entries.put(song);
                        scanned++;
                        if (scanned == 1 || scanned % 10 == 0) progress.accept(scanned);
                    }
                }
            }
        }
        JSObject result = listing(entries, uri);
        result.put("failures", failures);
        result.put("scanned", scanned);
        return result;
    }

    private final ExecutorService metadataIo = Executors.newSingleThreadExecutor();

    @PluginMethod public void readSmbMetadata(PluginCall call) {
        metadataIo.execute(() -> {
            try {
                Uri root = Uri.parse(call.getString("uri", ""));
                Login login = loginFor(root);
                List<String> folder = root.getPathSegments();
                JSArray files = call.getArray("files");
                if (folder.isEmpty() || files == null || files.length() > 16) throw new IOException("Invalid metadata batch");
                JSArray entries = new JSArray();
                try (SMBClient client = new SMBClient(CONFIG);
                     Connection connection = client.connect(login.host);
                     DiskShare share = connect(connection, login, folder.get(0))) {
                    for (int i = 0; i < files.length(); i++) {
                        org.json.JSONObject item = files.getJSONObject(i);
                        Uri uri = Uri.parse(item.getString("uri"));
                        List<String> segments = uri.getPathSegments();
                        if (!SCHEME.equals(uri.getScheme()) || !login.id.equals(uri.getAuthority())
                            || segments.size() <= folder.size()
                            || !folder.equals(segments.subList(0, folder.size()))) continue;
                        long size = item.getLong("size");
                        JSObject tags = new JSObject();
                        tags.put("uri", uri.toString());
                        try (File file = audioFile(share, uri.getPathSegments())) {
                            if (!readMetadata(tags, metadata -> metadata.setDataSource(new MediaDataSource() {
                                @Override public long getSize() { return size; }
                                @Override public int readAt(long position, byte[] buffer, int offset, int length) {
                                    return file.read(buffer, position, offset, length);
                                }
                                @Override public void close() {}
                            }))) continue;
                        } catch (Exception ignored) { continue; }
                        entries.put(tags);
                    }
                }
                call.resolve(listing(entries, root));
            } catch (Exception error) {
                call.reject("无法读取 SMB 音乐标签");
            }
        });
    }

    private final ExecutorService mediaIo = Executors.newFixedThreadPool(2);

    @PluginMethod public void mediaInfo(PluginCall call) {
        mediaIo.execute(() -> {
            Uri uri = Uri.parse(call.getString("uri", ""));
            boolean cover = call.getBoolean("cover", false);
            boolean lyrics = call.getBoolean("lyrics", false);
            JSObject result = new JSObject();
            try {
                if ("content".equals(uri.getScheme())) {
                    if (cover) readCover(result, metadata -> metadata.setDataSource(getContext(), uri));
                    if (lyrics) {
                        String text = localSidecar(uri);
                        if (text.isEmpty()) {
                            try (var stream = getContext().getContentResolver().openInputStream(uri)) {
                                if (stream != null) text = ShiyinDownloadTags.readLyrics(stream);
                            }
                        }
                        result.put("text", text);
                    }
                } else {
                    Login login = loginFor(uri);
                    List<String> segments = uri.getPathSegments();
                    try (SMBClient client = new SMBClient(CONFIG);
                         Connection connection = client.connect(login.host);
                         DiskShare share = connect(connection, login, segments.get(0))) {
                        if (cover) {
                            try (File file = audioFile(share, segments)) {
                                long size = file.getFileInformation().getStandardInformation().getEndOfFile();
                                readCover(result, metadata -> metadata.setDataSource(new MediaDataSource() {
                                    @Override public long getSize() { return size; }
                                    @Override public int readAt(long position, byte[] buffer, int offset, int length) {
                                        return file.read(buffer, position, offset, length);
                                    }
                                    @Override public void close() {}
                                }));
                            }
                        }
                        if (lyrics) {
                            String text = "";
                            List<String> sibling = new ArrayList<>(segments);
                            sibling.set(sibling.size() - 1, lyricName(sibling.get(sibling.size() - 1)));
                            try (File file = audioFile(share, sibling); var stream = file.getInputStream()) {
                                text = readLyricText(stream);
                            } catch (Exception ignored) { /* Try embedded lyrics next. */ }
                            if (text.isEmpty()) {
                                try (File file = audioFile(share, segments); var stream = file.getInputStream()) {
                                    text = ShiyinDownloadTags.readLyrics(stream);
                                }
                            }
                            result.put("text", text);
                        }
                    }
                }
                call.resolve(result);
            } catch (Exception error) {
                call.reject("无法读取音乐封面或歌词");
            }
        });
    }

    private static String lyricName(String name) {
        int dot = name.lastIndexOf('.');
        return (dot < 0 ? name : name.substring(0, dot)) + ".lrc";
    }

    private String localSidecar(Uri uri) {
        try {
            String id = DocumentsContract.getDocumentId(uri);
            int parent = Math.max(id.lastIndexOf('/'), id.indexOf(':'));
            if (parent < 0) return "";
            String sibling = id.substring(0, parent + 1) + lyricName(id.substring(parent + 1));
            Uri sidecar = DocumentsContract.buildDocumentUriUsingTree(uri, sibling);
            try (var stream = getContext().getContentResolver().openInputStream(sidecar)) {
                return stream == null ? "" : readLyricText(stream);
            }
        } catch (Exception ignored) { return ""; }
    }

    static String readLyricText(java.io.InputStream input) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = input.read(buffer)) != -1;) {
            if (output.size() + n > 512 * 1024) return "";
            output.write(buffer, 0, n);
        }
        byte[] bytes = output.toByteArray();
        if (bytes.length >= 2 && ((bytes[0] & 255) == 255 && (bytes[1] & 255) == 254
            || (bytes[0] & 255) == 254 && (bytes[1] & 255) == 255)) {
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_16).trim();
        }
        String text = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        if (text.indexOf(0xfffd) >= 0) text = new String(bytes, java.nio.charset.Charset.forName("GB18030"));
        return text.replaceFirst("^\uFEFF", "").trim();
    }

    private static void readCover(JSObject result, MetadataSource source) {
        MediaMetadataRetriever metadata = new MediaMetadataRetriever();
        try {
            source.configure(metadata);
            putCover(result, metadata.getEmbeddedPicture());
        } catch (Exception ignored) { /* Use the player placeholder. */ }
        finally { try { metadata.release(); } catch (Exception ignored) {} }
    }

    static void putCover(JSObject result, byte[] bytes) {
        if (bytes == null) return;
        try {
            android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
            options.inSampleSize = 1;
            while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 384) options.inSampleSize *= 2;
            options.inJustDecodeBounds = false;
            android.graphics.Bitmap image = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
            if (image == null) return;
            try {
                java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
                if (image.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, output)) {
                    result.put("artwork", "data:image/jpeg;base64," +
                        android.util.Base64.encodeToString(output.toByteArray(), android.util.Base64.NO_WRAP));
                }
            } finally { image.recycle(); }
        } catch (Exception ignored) { /* Use the player placeholder. */ }
    }

    @PluginMethod public void findDownloadDuplicate(PluginCall call) {
        io.execute(() -> {
            String failure = "无法打开 SMB 连接，请检查 NAS 连接及读取权限";
            try {
                Uri root = Uri.parse(call.getString("uri", ""));
                Login login = loginFor(root);
                List<String> segments = root.getPathSegments();
                if (segments.isEmpty()) throw new IOException("请选择 SMB 共享文件夹");
                String folder = path(segments.subList(1, segments.size()));
                var names = call.getArray("names", new JSArray()).toList();
                try (SMBClient client = new SMBClient(CONFIG);
                     Connection connection = client.connect(login.host);
                     DiskShare share = connect(connection, login, path(segments.subList(0, 1)))) {
                    failure = "无法读取当前 SMB 扫描目录，请确认目录仍然存在";
                    for (Object value : call.getArray("candidates", new JSArray()).toList()) {
                        Uri candidate = Uri.parse(String.valueOf(value));
                        List<String> parts = candidate.getPathSegments();
                        if (SCHEME.equals(candidate.getScheme()) && login.id.equals(candidate.getAuthority())
                                && parts.size() > segments.size() && parts.subList(0, segments.size()).equals(segments)
                                && existingAudio(share, parts)) {
                            call.resolve(new JSObject().put("exists", true));
                            return;
                        }
                    }
                    for (var item : share.list(folder)) {
                        String name = item.getFileName();
                        int dot = name.lastIndexOf('.');
                        if (item.getEndOfFile() > 0 && !directory(item.getFileAttributes()) && isAudio(name)
                                && dot > 0 && names.contains(normalizeDownloadName(name.substring(0, dot)))) {
                            call.resolve(new JSObject().put("exists", true));
                            return;
                        }
                    }
                    call.resolve(new JSObject().put("exists", false));
                }
            } catch (Exception error) {
                android.util.Log.w("ShiyinSmb", "Download duplicate check failed", error);
                call.reject(failure);
            }
        });
    }

    private static boolean existingAudio(DiskShare share, List<String> parts) {
        try {
            return share.fileExists(path(parts.subList(1, parts.size())));
        } catch (RuntimeException error) {
            android.util.Log.w("ShiyinSmb", "Unable to verify scanned download candidate", error);
            return false;
        }
    }

    private static String normalizeDownloadName(String value) {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .replaceAll("[\\s\\p{Z}]+", " ").trim().toLowerCase(Locale.ROOT);
    }

    static void deleteTrack(Uri directory, Uri uri) throws IOException {
        Login login = loginFor(directory);
        List<String> root = directory.getPathSegments();
        List<String> segments = uri.getPathSegments();
        if (root.isEmpty() || !SCHEME.equals(uri.getScheme()) ||
                !java.util.Objects.equals(directory.getAuthority(), uri.getAuthority()) ||
                segments.size() <= root.size() || !segments.subList(0, root.size()).equals(root)) {
            throw new IOException("歌曲不在当前 SMB 音乐目录");
        }
        String name = path(segments.subList(1, segments.size()));
        try (SMBClient client = new SMBClient(CONFIG);
             Connection connection = client.connect(login.host);
             DiskShare share = connect(connection, login, path(root.subList(0, 1)))) {
            if (!share.fileExists(name)) throw new IOException("SMB 歌曲文件不存在");
            share.rm(name);
        }
    }

    static String publishDownload(Uri directory, String filename, boolean allowRename,
                                  ShiyinNetwork.DownloadWriter writer) throws IOException {
        Login login = loginFor(directory);
        List<String> segments = directory.getPathSegments();
        if (segments.isEmpty()) throw new IOException("请选择 SMB 共享文件夹");
        String folder = path(segments.subList(1, segments.size()));
        String prefix = folder.isEmpty() ? "" : folder + "\\";
        String temporary = prefix + ".shiyin-" + UUID.randomUUID() + ".part";
        try (SMBClient client = new SMBClient(CONFIG);
             Connection connection = client.connect(login.host);
             DiskShare share = connect(connection, login, path(segments.subList(0, 1)))) {
            boolean created = false;
            boolean published = false;
            try {
                try (File file = share.openFile(temporary, EnumSet.of(AccessMask.GENERIC_WRITE),
                        null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_CREATE, null);
                     java.io.OutputStream output = file.getOutputStream()) {
                    created = true;
                    writer.write(output);
                }
                String name = filename;
                int dot = filename.lastIndexOf('.');
                for (int index = 1; share.fileExists(prefix + name) || share.folderExists(prefix + name); index++) {
                    if (!allowRename) throw new IOException("Sidecar name already exists");
                    name = filename.substring(0, dot) + " (" + index + ")" + filename.substring(dot);
                }
                try (File file = share.openFile(temporary, EnumSet.of(AccessMask.DELETE),
                        null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)) {
                    file.rename(prefix + name, false);
                    published = true;
                }
                return name;
            } finally {
                if (created && !published) {
                    try { share.rm(temporary); } catch (RuntimeException ignored) { }
                }
            }
        }
    }

    private static File audioFile(DiskShare share, List<String> segments) {
        return share.openFile(path(segments.subList(1, segments.size())), EnumSet.of(AccessMask.GENERIC_READ),
            null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null);
    }

    private interface MetadataSource { void configure(MediaMetadataRetriever metadata); }

    private static boolean readMetadata(JSObject song, MetadataSource source) {
        MediaMetadataRetriever metadata = new MediaMetadataRetriever();
        try {
            source.configure(metadata);
            song.put("title", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE));
            song.put("artist", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
            song.put("album", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
            String duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (duration != null) song.put("duration", Long.parseLong(duration) / 1000.0);
            return true;
        } catch (Exception ignored) { return false; }
        finally { try { metadata.release(); } catch (Exception ignored) {} }
    }

    private static Login loginFor(Uri uri) throws IOException {
        Login login = active;
        if (login == null || !login.id.equals(uri.getAuthority())) login = saved;
        if (login == null || !SCHEME.equals(uri.getScheme()) || !login.id.equals(uri.getAuthority())) {
            throw new IOException("请重新连接 SMB 共享");
        }
        return login;
    }

    @PluginMethod public void browse(PluginCall call) {
        io.execute(() -> {
            try {
                Uri uri = Uri.parse(call.getString("uri", ""));
                Login login = loginFor(uri);
                call.resolve(uri.getPathSegments().isEmpty() ? shares(login) : smbDirectory(login, uri, false, ignored -> {}));
            } catch (Exception error) {
                call.reject("无法读取 SMB 文件夹，请检查连接或重新登录");
            }
        });
    }

    @PluginMethod public void scan(PluginCall call) {
        io.execute(() -> {
            try {
                Uri uri = Uri.parse(call.getString("uri", ""));
                if ("content".equals(uri.getScheme())) call.resolve(scanLocal(uri, this::notifyScanProgress));
                else {
                    Login login = loginFor(uri);
                    JSObject result = smbDirectory(login, uri, true, this::notifyScanProgress);
                    if (login != saved) {
                        if (!preferences().edit().putString("id", login.id).putString("host", login.host)
                            .putString("user", login.user).putString("password", login.password).commit()) {
                            throw new IOException("无法保存 SMB 连接");
                        }
                        saved = login;
                    }
                    call.resolve(result);
                }
            } catch (Exception error) {
                call.reject("无法扫描音乐目录，请检查权限或重新连接");
            }
        });
    }

    private void notifyScanProgress(int scanned) {
        JSObject event = new JSObject();
        event.put("scanned", scanned);
        notifyListeners("scanProgress", event);
    }

    @PluginMethod public void chooseLocal(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, intent, "localChosen");
    }

    @ActivityCallback private void localChosen(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Uri uri = result.getData() == null ? null : result.getData().getData();
        if (result.getResultCode() != Activity.RESULT_OK || uri == null) {
            call.resolve(new JSObject());
            return;
        }
        try {
            int flags = result.getData().getFlags()
                & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            getContext().getContentResolver().takePersistableUriPermission(uri, flags);
            JSObject response = new JSObject();
            response.put("uri", uri.toString());
            call.resolve(response);
        } catch (SecurityException error) {
            call.reject("无法保留此目录的读取权限");
        }
    }

    @PluginMethod public void organizeLocal(PluginCall call) {
        Uri tree = Uri.parse(call.getString("uri", ""));
        String naming = call.getString("naming", "keep");
        io.execute(() -> {
            try {
                if (!"content".equals(tree.getScheme()) || !DocumentsContract.isTreeUri(tree) ||
                        !java.util.Set.of("keep", "title", "artist").contains(naming)) {
                    throw new IOException("请选择手机本地音乐目录并检查整理规则");
                }
                JSArray changes = new JSArray();
                JSArray warnings = new JSArray();
                var selected = call.getArray("tracks");
                var targets = new java.util.HashSet<String>();
                if (selected != null) {
                    for (int i = 0; i < selected.length(); i++) targets.add(selected.optString(i));
                }
                renameLocalMusic(tree, naming, call.getBoolean("sidecars", true), call.getBoolean("embed", false),
                        call.getObject("assets", new JSObject()), targets, changes, warnings);
                call.resolve(new JSObject().put("changes", changes).put("warnings", warnings));
            } catch (IOException | RuntimeException error) {
                call.reject(error.getMessage() == null ? "无法整理本地音乐目录" : error.getMessage());
            }
        });
    }

    private void renameLocalMusic(Uri tree, String naming, boolean sidecars, boolean embed, JSObject assets,
                                  java.util.Set<String> targets, JSArray changes, JSArray warnings) throws IOException {
        var resolver = getContext().getContentResolver();
        var pending = new ArrayDeque<String>();
        var visited = new java.util.HashSet<String>();
        String root = DocumentsContract.getTreeDocumentId(tree);
        pending.add(root);
        visited.add(root);
        while (!pending.isEmpty()) {
            String folder = pending.removeFirst();
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, folder);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder);
            var files = new java.util.LinkedHashMap<String, Uri>();
            try (Cursor cursor = resolver.query(children, new String[] {
                    Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE
            }, null, null, null)) {
                if (cursor == null) throw new IOException("无法读取音乐文件夹");
                while (cursor.moveToNext()) {
                    String id = cursor.getString(0);
                    String name = cursor.getString(1);
                    if (id == null || name == null || name.startsWith(".")) continue;
                    boolean directory = Document.MIME_TYPE_DIR.equals(cursor.getString(2));
                    files.put(name, directory ? null : DocumentsContract.buildDocumentUriUsingTree(tree, id));
                    if (directory && visited.add(id)) pending.add(id);
                }
            }
            var names = new java.util.HashSet<String>();
            for (String name : files.keySet()) names.add(name.toLowerCase(java.util.Locale.ROOT));
            for (var entry : files.entrySet()) {
                String name = entry.getKey();
                Uri file = entry.getValue();
                if (file == null || !isAudio(name) || !targets.contains(file.toString())) continue;
                int dot = name.lastIndexOf('.');
                String originalStem = name.substring(0, dot);
                var online = assets.optJSONObject(file.toString());
                if (embed || (sidecars && online != null)) {
                    try {
                        file = ShiyinLocalOrganizer.write(getContext(), parent, file, name, originalStem, files,
                                online, embed, sidecars, changes, warnings);
                    } catch (IOException | RuntimeException error) {
                        warnings.put(name + "：" + error.getMessage());
                        continue;
                    }
                }
                if ("keep".equals(naming)) continue;
                Uri currentFile = file;
                var tags = new JSObject();
                readMetadata(tags, metadata -> metadata.setDataSource(getContext(), currentFile));
                String title = tags.optString("title", "").trim();
                String artist = tags.optString("artist", "").trim();
                if (title.isEmpty() || artist.isEmpty()) continue;
                String stem = name.substring(0, dot).toLowerCase(java.util.Locale.ROOT);
                String targetStem = ("artist".equals(naming) ? artist + " - " + title : title + " - " + artist)
                        .replaceAll("[<>:\"/\\\\|?*\\p{Cntrl}]", "_").replaceAll("[. ]+$", "");
                if (targetStem.isEmpty()) continue;
                String target = targetStem + name.substring(dot);
                String targetKey = target.toLowerCase(java.util.Locale.ROOT);
                if (targetKey.equals(name.toLowerCase(java.util.Locale.ROOT))) continue;
                boolean related = files.keySet().stream().anyMatch(other -> !name.equals(other) &&
                        other.toLowerCase(java.util.Locale.ROOT).matches(java.util.regex.Pattern.quote(stem) +
                                "\\.(lrc|jpg|jpeg|png|webp|gif|avif)"));
                if (related || (sidecars && online != null) || names.contains(targetKey)) {
                    warnings.put(name + ((related || (sidecars && online != null)) ? "：有关联歌词或封面，保留原文件名" : "：目标文件名已存在"));
                    continue;
                }
                try {
                    if (DocumentsContract.renameDocument(resolver, file, target) == null) throw new IOException("无法重命名");
                    names.add(targetKey);
                    changes.put(name + " → " + target);
                } catch (IOException | RuntimeException error) {
                    warnings.put(name + "：" + error.getMessage());
                }
            }
        }
    }

    private JSObject scanLocal(Uri tree, IntConsumer progress) throws IOException {
        var resolver = getContext().getContentResolver();
        ArrayDeque<String> pending = new ArrayDeque<>();
        var visited = new java.util.HashSet<String>();
        String root = DocumentsContract.getTreeDocumentId(tree);
        pending.add(root);
        visited.add(root);
        JSArray entries = new JSArray();
        int failures = 0;
        int scanned = 0;
        String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
        while (!pending.isEmpty()) {
            String folder = pending.removeFirst();
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder);
            try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
                if (cursor == null) throw new IOException("无法读取目录");
                while (cursor.moveToNext()) {
                    String id = cursor.getString(0);
                    String name = cursor.getString(1);
                    if (id == null || name == null || name.startsWith(".")) continue;
                    if (Document.MIME_TYPE_DIR.equals(cursor.getString(2))) {
                        if (visited.add(id)) pending.add(id);
                    } else if (isAudio(name)) {
                        Uri file = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                        JSObject song = entry(name, file, false, cursor.getLong(3));
                        song.put("modified", cursor.getLong(4));
                        readMetadata(song, metadata -> metadata.setDataSource(getContext(), file));
                        entries.put(song);
                        scanned++;
                        if (scanned == 1 || scanned % 10 == 0) progress.accept(scanned);
                    }
                }
            } catch (Exception error) {
                if (folder.equals(root)) throw new IOException("无法读取目录", error);
                failures++;
            }
        }
        JSObject result = listing(entries, tree);
        result.put("failures", failures);
        result.put("scanned", scanned);
        return result;
    }

    @Override protected void handleOnDestroy() {
        io.shutdown();
        super.handleOnDestroy();
    }

    static DataSource.Factory mediaFactory(DataSource.Factory existing) {
        return () -> new DataSource() {
            private final List<TransferListener> listeners = new ArrayList<>();
            private DataSource source;

            @Override public void addTransferListener(TransferListener listener) {
                if (!listeners.contains(listener)) listeners.add(listener);
                if (source != null) source.addTransferListener(listener);
            }

            @Override public long open(DataSpec spec) throws IOException {
                if (ShiyinWebDav.SCHEME.equals(spec.uri.getScheme())) {
                    spec = ShiyinWebDav.audioSpec(spec);
                    source = ShiyinWebDav.audioSource();
                } else {
                    source = SCHEME.equals(spec.uri.getScheme()) ? new AudioSource() : existing.createDataSource();
                }
                for (TransferListener listener : listeners) source.addTransferListener(listener);
                return source.open(spec);
            }

            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                return source.read(buffer, offset, length);
            }

            @Override public Uri getUri() { return source == null ? null : source.getUri(); }

            @Override public Map<String, List<String>> getResponseHeaders() {
                return source == null ? Collections.emptyMap() : source.getResponseHeaders();
            }

            @Override public void close() throws IOException {
                DataSource opened = source;
                source = null;
                if (opened != null) opened.close();
            }
        };
    }

    private static class AudioSource extends BaseDataSource {
        private SMBClient client;
        private Connection connection;
        private DiskShare share;
        private File file;
        private Uri uri;
        private boolean opened;
        private long position, remaining;

        AudioSource() { super(true); }

        @Override public long open(DataSpec spec) throws IOException {
            transferInitializing(spec);
            try {
                Login login = loginFor(spec.uri);
                client = new SMBClient(CONFIG);
                connection = client.connect(login.host);
                List<String> segments = spec.uri.getPathSegments();
                path(segments);
                share = connect(connection, login, segments.get(0));
                file = audioFile(share, segments);
                long size = file.getFileInformation().getStandardInformation().getEndOfFile();
                position = spec.position;
                if (position > size) throw new IOException("无法定位到音频位置");
                remaining = spec.length == C.LENGTH_UNSET ? size - position : Math.min(size - position, spec.length);
                uri = spec.uri;
                opened = true;
                transferStarted(spec);
                return remaining;
            } catch (IOException | RuntimeException error) {
                close();
                throw new IOException("无法读取 SMB 音频", error);
            }
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) return C.RESULT_END_OF_INPUT;
            int count;
            try {
                count = file.read(buffer, position, offset, (int) Math.min(length, remaining));
            } catch (RuntimeException error) {
                throw new IOException("SMB 音频读取中断", error);
            }
            if (count <= 0) return C.RESULT_END_OF_INPUT;
            position += count;
            remaining -= count;
            bytesTransferred(count);
            return count;
        }

        @Override public Uri getUri() { return uri; }

        @Override public void close() {
            closeResource(file);
            closeResource(share);
            closeResource(connection);
            closeResource(client);
            file = null;
            share = null;
            connection = null;
            client = null;
            uri = null;
            if (opened) {
                opened = false;
                transferEnded();
            }
        }

        private static void closeResource(AutoCloseable resource) {
            if (resource == null) return;
            try { resource.close(); } catch (Exception ignored) {}
        }
    }
}
