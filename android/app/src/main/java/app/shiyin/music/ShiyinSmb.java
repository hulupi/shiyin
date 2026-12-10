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

@UnstableApi
@CapacitorPlugin(name = "ShiyinSmb")
public class ShiyinSmb extends Plugin {
    static final String SCHEME = "shiyin-smb";
    private static final SmbConfig CONFIG = SmbConfig.builder()
        .withTimeout(15, TimeUnit.SECONDS).withSoTimeout(15, TimeUnit.SECONDS).build();
    private static volatile Login active;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private static class Login {
        final String id = UUID.randomUUID().toString();
        final String host, user, password, domain;

        Login(String host, String user, String password, String domain) {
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
                Login login = new Login(host, user, call.getString("password", ""), "");
                JSObject result = shares(login);
                active = login;
                call.resolve(result);
            } catch (Exception error) {
                call.reject("无法获取 SMB 共享列表，请检查 NAS 地址、账号和共享权限");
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

    private static JSObject smbDirectory(Login login, Uri uri, boolean scan) throws IOException {
        List<String> segments = uri.getPathSegments();
        if (segments.isEmpty()) throw new IOException("请选择共享文件夹");
        path(segments);
        JSArray entries = new JSArray();
        int failures = 0;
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
                        long size = item.getEndOfFile();
                        JSObject song = entry(name, targetUri, false, size);
                        try (File file = audioFile(share, target)) {
                            readMetadata(song, metadata -> metadata.setDataSource(new MediaDataSource() {
                                @Override public long getSize() { return size; }
                                @Override public int readAt(long position, byte[] buffer, int offset, int length) {
                                    return file.read(buffer, position, offset, length);
                                }
                                @Override public void close() {}
                            }));
                        } catch (Exception ignored) { /* File name remains available. */ }
                        entries.put(song);
                    }
                }
            }
        }
        JSObject result = listing(entries, uri);
        result.put("failures", failures);
        return result;
    }

    private static File audioFile(DiskShare share, List<String> segments) {
        return share.openFile(path(segments.subList(1, segments.size())), EnumSet.of(AccessMask.GENERIC_READ),
            null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null);
    }

    private interface MetadataSource { void configure(MediaMetadataRetriever metadata); }

    private static void readMetadata(JSObject song, MetadataSource source) {
        MediaMetadataRetriever metadata = new MediaMetadataRetriever();
        try {
            source.configure(metadata);
            song.put("title", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE));
            song.put("artist", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
            song.put("album", metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
            String duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (duration != null) song.put("duration", Long.parseLong(duration) / 1000.0);
        } catch (Exception ignored) { /* File name remains available. */ }
        finally { try { metadata.release(); } catch (Exception ignored) {} }
    }

    private static Login loginFor(Uri uri) throws IOException {
        Login login = active;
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
                call.resolve(uri.getPathSegments().isEmpty() ? shares(login) : smbDirectory(login, uri, false));
            } catch (Exception error) {
                call.reject("无法读取 SMB 文件夹，请检查连接或重新登录");
            }
        });
    }

    @PluginMethod public void scan(PluginCall call) {
        io.execute(() -> {
            try {
                Uri uri = Uri.parse(call.getString("uri", ""));
                if ("content".equals(uri.getScheme())) call.resolve(scanLocal(uri));
                else call.resolve(smbDirectory(loginFor(uri), uri, true));
            } catch (Exception error) {
                call.reject("无法扫描音乐目录，请检查权限或重新连接");
            }
        });
    }

    @PluginMethod public void chooseLocal(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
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
            getContext().getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            JSObject response = new JSObject();
            response.put("uri", uri.toString());
            call.resolve(response);
        } catch (SecurityException error) {
            call.reject("无法保留此目录的读取权限");
        }
    }

    private JSObject scanLocal(Uri tree) throws IOException {
        var resolver = getContext().getContentResolver();
        ArrayDeque<String> pending = new ArrayDeque<>();
        var visited = new java.util.HashSet<String>();
        String root = DocumentsContract.getTreeDocumentId(tree);
        pending.add(root);
        visited.add(root);
        JSArray entries = new JSArray();
        int failures = 0;
        String[] columns = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE};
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
                        readMetadata(song, metadata -> metadata.setDataSource(getContext(), file));
                        entries.put(song);
                    }
                }
            } catch (Exception error) {
                if (folder.equals(root)) throw new IOException("无法读取目录", error);
                failures++;
            }
        }
        JSObject result = listing(entries, tree);
        result.put("failures", failures);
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
                source = SCHEME.equals(spec.uri.getScheme()) ? new AudioSource() : existing.createDataSource();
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
