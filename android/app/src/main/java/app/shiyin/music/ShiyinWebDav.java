package app.shiyin.music;

import android.content.Context;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.security.NetworkSecurityPolicy;
import android.util.Xml;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.IOException;
import java.io.File;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Locale;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import okhttp3.Credentials;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.xmlpull.v1.XmlPullParser;

@CapacitorPlugin(name = "ShiyinWebDav")
public class ShiyinWebDav extends Plugin {
    static final String SCHEME = "shiyin-webdav";
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build();
    private static volatile Connection active;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService tags = Executors.newSingleThreadExecutor();

    private record Connection(String id, String address, String directory, String user, String password, HttpUrl root) {
        Uri uri(String relative) {
            return new Uri.Builder().scheme(SCHEME).authority(id).encodedPath("/" + relative).build();
        }

        String authorization() {
            return Credentials.basic(user, password, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static android.content.SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("shiyin-webdav", Context.MODE_PRIVATE);
    }

    @Override public void load() {
        var prefs = preferences(getContext());
        String address = prefs.getString("address", "");
        String directory = prefs.getString("directory", "");
        if (!address.isEmpty()) {
            try {
                active = new Connection(prefs.getString("id", ""), address, directory,
                    prefs.getString("user", ""), prefs.getString("password", ""), root(address, directory));
            } catch (IOException ignored) { active = null; }
        }
    }

    private static HttpUrl root(String address, String directory) throws IOException {
        HttpUrl url = HttpUrl.parse(address);
        if (url == null) throw new IOException("请输入完整的 HTTP 或 HTTPS WebDAV 地址");
        if (!url.username().isEmpty() || !url.password().isEmpty()
            || url.query() != null || url.fragment() != null) {
            throw new IOException("WebDAV 地址不能包含账号、密码、查询参数或片段，请在对应输入框填写账号和密码");
        }
        if (!url.isHttps() && !NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(url.host())) {
            throw new IOException("当前安装包未允许此 NAS 主机使用 HTTP");
        }
        HttpUrl.Builder builder = url.newBuilder();
        for (String part : directory.split("/")) {
            if (part.isEmpty()) continue;
            if (part.equals(".") || part.equals("..") || part.contains("\\")) throw new IOException("请输入有效的 WebDAV 目录");
            if (!builder.build().encodedPath().endsWith("/")) builder.addPathSegment("");
            builder.addPathSegment(part);
        }
        if (!builder.build().encodedPath().endsWith("/")) builder.addPathSegment("");
        return builder.build();
    }

    @PluginMethod public void settings(PluginCall call) {
        Connection connection = active;
        JSObject result = new JSObject();
        if (connection != null) result.put("address", connection.address).put("directory", connection.directory).put("user", connection.user);
        call.resolve(result);
    }

    @PluginMethod public void scan(PluginCall call) {
        io.execute(() -> {
            try {
                Connection previous = active;
                Connection connection = previous;
                String address = call.getString("address");
                if (address != null) {
                    String directory = call.getString("directory", "").trim();
                    String user = call.getString("user", "");
                    String password = call.getString("password", "");
                    HttpUrl root = root(address.trim(), directory);
                    if (password.isEmpty() && previous != null && previous.address.equals(address.trim()) && previous.user.equals(user)) {
                        password = previous.password;
                    }
                    String id = previous != null && previous.root.equals(root) ? previous.id : UUID.randomUUID().toString();
                    connection = new Connection(id, address.trim(), directory, user, password, root);
                }
                if (connection == null) throw new IOException("请先设置 WebDAV 目录");
                JSObject result = list(connection);
                if (!preferences(getContext()).edit().putString("id", connection.id).putString("address", connection.address)
                    .putString("directory", connection.directory).putString("user", connection.user)
                    .putString("password", connection.password).commit()) throw new IOException("无法保存 WebDAV 设置");
                active = connection;
                call.resolve(result);
            } catch (IOException error) {
                call.reject(error.getMessage());
            } catch (Exception error) {
                call.reject("无法读取 WebDAV 目录，请检查地址、证书和账号权限");
            }
        });
    }

    private JSObject list(Connection connection) throws Exception {
        var pending = new ArrayDeque<HttpUrl>();
        pending.add(connection.root);
        var visited = new java.util.HashSet<HttpUrl>();
        var indexed = new java.util.HashSet<HttpUrl>();
        JSArray entries = new JSArray();
        int count = 0;
        int failures = 0;
        while (!pending.isEmpty()) {
            HttpUrl folder = pending.removeFirst();
            if (!visited.add(folder)) continue;
            var request = new Request.Builder().url(folder).header("Depth", "1")
                .method("PROPFIND", RequestBody.create(new byte[0], null));
            if (!connection.user.isEmpty()) request.header("Authorization", connection.authorization());
            try (var response = HTTP.newCall(request.build()).execute()) {
                if (response.code() != 207 || response.body() == null) throw new IOException("WebDAV 目录读取失败（HTTP " + response.code() + "）");
                var parser = Xml.newPullParser();
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true);
                parser.setInput(new StringReader(response.body().string()));
                String href = null;
                long size = 0;
                long modified = 0;
                boolean collection = false;
                var songs = new java.util.ArrayList<JSObject>();
                var sidecars = new HashMap<String, String>();
                var dateFormat = new java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
                for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                    if (!"DAV:".equals(parser.getNamespace())) continue;
                    String tag = parser.getName();
                    if (event == XmlPullParser.START_TAG) {
                        switch (tag) {
                            case "response" -> { href = null; size = 0; modified = 0; collection = false; }
                            case "href" -> href = parser.nextText();
                            case "collection" -> collection = true;
                            case "getcontentlength" -> {
                                try { size = Long.parseLong(parser.nextText().trim()); }
                                catch (NumberFormatException ignored) { size = 0; }
                            }
                            case "getlastmodified" -> {
                                String date = parser.nextText().trim();
                                try {
                                    modified = dateFormat.parse(date).getTime();
                                } catch (java.text.ParseException ignored) { modified = 0; }
                            }
                        }
                    } else if (event == XmlPullParser.END_TAG && "response".equals(tag) && href != null) {
                        HttpUrl file = folder.resolve(href.trim());
                        if (file == null || !file.scheme().equals(folder.scheme()) || !file.host().equals(folder.host()) ||
                            file.port() != folder.port() || file.query() != null || file.fragment() != null ||
                            !file.encodedPath().startsWith(folder.encodedPath())) continue;
                        String child = file.encodedPath().substring(folder.encodedPath().length());
                        String segment = child.endsWith("/") ? child.substring(0, child.length() - 1) : child;
                        String name = Uri.decode(segment);
                        if (segment.isEmpty() || name.startsWith(".") || name.contains("/") || name.contains("\\")) continue;
                        if (collection) {
                            pending.add(child.endsWith("/") ? file : file.newBuilder().addPathSegment("").build());
                        } else if (name.toLowerCase(Locale.ROOT).matches(".+\\.(mp3|flac|m4a|aac|wav|ogg|opus)$") && indexed.add(file)) {
                            String stem = name.substring(0, name.lastIndexOf('.'));
                            String[] title = stem.split(" - ", 2);
                            String relative = file.encodedPath().substring(connection.root.encodedPath().length());
                            songs.add(new JSObject().put("name", name).put("uri", connection.uri(relative).toString())
                                .put("title", title.length == 2 ? title[1] : stem).put("artist", title.length == 2 ? title[0] : "")
                                .put("size", size).put("modified", modified));
                            if (++count % 10 == 0) notifyListeners("scanProgress", new JSObject().put("scanned", count));
                        } else if (name.toLowerCase(Locale.ROOT).matches(".+\\.(lrc|jpg|jpeg|png|webp|gif|avif)$")) {
                            String relative = file.encodedPath().substring(connection.root.encodedPath().length());
                            sidecars.put(name.toLowerCase(Locale.ROOT), connection.uri(relative).toString());
                            sidecars.put(name.toLowerCase(Locale.ROOT) + ":modified", Long.toString(modified));
                        }
                    }
                }
                for (JSObject song : songs) {
                    String name = song.getString("name").toLowerCase(Locale.ROOT);
                    String stem = name.substring(0, name.lastIndexOf('.'));
                    String lrc = stem + ".lrc";
                    if (sidecars.containsKey(lrc)) song.put("lyricUri", sidecars.get(lrc))
                        .put("lyricVersion", sidecars.get(lrc + ":modified"));
                    for (String extension : new String[] {".jpg", ".jpeg", ".png", ".webp", ".gif", ".avif"}) {
                        String artwork = stem + extension;
                        if (!sidecars.containsKey(artwork)) continue;
                        song.put("coverUri", sidecars.get(artwork)).put("coverVersion", sidecars.get(artwork + ":modified"));
                        break;
                    }
                    entries.put(song);
                }
            } catch (Exception error) {
                if (folder.equals(connection.root)) throw error;
                failures++;
            }
        }
        return new JSObject().put("root", connection.uri("").toString()).put("name", connection.directory.isEmpty()
            ? connection.address : connection.directory).put("entries", entries).put("failures", failures);
    }

    static DataSource audioSource() {
        return new OkHttpDataSource.Factory(HTTP).createDataSource();
    }

    static DataSpec audioSpec(DataSpec spec) throws IOException {
        Connection connection = active;
        HttpUrl file = fileUrl(connection, spec.uri);
        return spec.buildUpon().setUri(Uri.parse(file.toString())).setHttpRequestHeaders(connection.user.isEmpty()
            ? Collections.emptyMap() : Collections.singletonMap("Authorization", connection.authorization())).build();
    }

    private static HttpUrl fileUrl(Connection connection, Uri uri) throws IOException {
        String path = uri.getEncodedPath();
        if (connection == null || !SCHEME.equals(uri.getScheme()) || !connection.id.equals(uri.getAuthority())
            || path == null || path.length() < 2) {
            throw new IOException("WebDAV 目录未连接");
        }
        HttpUrl file = connection.root.resolve(path.substring(1));
        if (file == null || !file.host().equals(connection.root.host()) || !file.scheme().equals(connection.root.scheme())
            || file.port() != connection.root.port() || file.query() != null || file.fragment() != null
            || !file.encodedPath().startsWith(connection.root.encodedPath())) {
            throw new IOException("WebDAV 文件路径无效");
        }
        return file;
    }

    private static okhttp3.Response get(Connection connection, String uri, String range) throws IOException {
        var request = new Request.Builder().url(fileUrl(connection, Uri.parse(uri))).header("Accept-Encoding", "identity");
        if (range != null) request.header("Range", range);
        if (!connection.user.isEmpty()) request.header("Authorization", connection.authorization());
        return HTTP.newCall(request.build()).execute();
    }

    static void deleteTrack(Uri directory, Uri uri) throws IOException {
        Connection connection = active;
        if (connection == null || !SCHEME.equals(directory.getScheme()) ||
                !connection.id.equals(directory.getAuthority()) || !"/".equals(directory.getEncodedPath())) {
            throw new IOException("WebDAV 音乐目录已变更，请重新扫描后重试");
        }
        HttpUrl file = fileUrl(connection, uri);
        if (file.encodedPath().endsWith("/")) throw new IOException("只能删除歌曲文件");
        String etag;
        try (okhttp3.Response response = HTTP.newCall(request(connection, file).head().build()).execute()) {
            if (!response.isSuccessful()) throw new IOException("无法读取 WebDAV 歌曲（HTTP " + response.code() + "）");
            etag = response.header("ETag");
        }
        if (etag == null || etag.length() < 2 || etag.charAt(0) != '"' || etag.charAt(etag.length() - 1) != '"') {
            throw new IOException("WebDAV 服务器未提供可安全删除的文件版本");
        }
        try (okhttp3.Response response = HTTP.newCall(request(connection, file)
                .header("If-Match", etag).delete().build()).execute()) {
            if (!response.isSuccessful()) throw new IOException("WebDAV 删除失败（HTTP " + response.code() + "）");
        }
    }

    static String publishDownload(Context context, Uri directory, String filename, String mime, boolean allowRename,
                                  ShiyinNetwork.DownloadWriter writer) throws IOException {
        Connection connection = active;
        if (connection == null || !SCHEME.equals(directory.getScheme()) || !connection.id.equals(directory.getAuthority())
            || !"/".equals(directory.getEncodedPath())) throw new IOException("WebDAV 音乐目录已变更，请重新下载");
        File staged = File.createTempFile("webdav-download-", ".part", context.getCacheDir());
        HttpUrl temporary = connection.root.newBuilder().addPathSegment(".shiyin-" + UUID.randomUUID() + ".part").build();
        boolean attempted = false;
        boolean moved = false;
        try {
            try (var output = new java.io.FileOutputStream(staged)) { writer.write(output); }
            var put = request(connection, temporary).header("If-None-Match", "*")
                .put(RequestBody.create(staged, okhttp3.MediaType.parse(mime))).build();
            attempted = true;
            try (var response = HTTP.newCall(put).execute()) {
                if (!response.isSuccessful()) throw new IOException("WebDAV 上传失败（HTTP " + response.code() + "）");
            }
            int dot = filename.lastIndexOf('.');
            for (int index = 0; index < 100; index++) {
                String name = index == 0 ? filename : filename.substring(0, dot) + " (" + index + ")" + filename.substring(dot);
                HttpUrl destination = connection.root.newBuilder().addPathSegment(name).build();
                var move = request(connection, temporary).header("Destination", destination.toString())
                    .header("Overwrite", "F").method("MOVE", null).build();
                try (var response = HTTP.newCall(move).execute()) {
                    if (response.isSuccessful()) {
                        moved = true;
                        return name;
                    }
                    if (response.code() != 412 || !allowRename) {
                        throw new IOException("WebDAV 保存失败（HTTP " + response.code() + "）");
                    }
                }
            }
            throw new IOException("WebDAV 目录中同名文件过多");
        } finally {
            staged.delete();
            if (attempted && !moved) {
                try (var response = HTTP.newCall(request(connection, temporary).delete().build()).execute()) {
                    // The staged file may also be absent after a rejected PUT.
                } catch (IOException ignored) { }
            }
        }
    }

    private static Request.Builder request(Connection connection, HttpUrl url) {
        var request = new Request.Builder().url(url);
        if (!connection.user.isEmpty()) request.header("Authorization", connection.authorization());
        return request;
    }

    private static final class AudioBlocks extends MediaDataSource {
        private final Connection connection;
        private final String uri;
        private final long size;
        private byte[] block = new byte[0];
        private long blockStart = -1;
        private boolean failed;
        private int requests;

        AudioBlocks(Connection connection, String uri, long size) {
            this.connection = connection;
            this.uri = uri;
            this.size = size > 0 ? size : -1;
        }

        @Override public long getSize() { return size; }
        @Override public void close() {}
        @Override public int readAt(long position, byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (position < 0 || (size >= 0 && position >= size)) return -1;
            if (blockStart < 0 || position < blockStart || position - blockStart >= block.length) {
                if (++requests > 12) {
                    failed = true;
                    throw new IOException("读取 WebDAV 音频标签所需的数据过多");
                }
                int limit = 256 * 1024;
                try (var response = get(connection, uri, "bytes=" + position + "-" + (position + limit - 1))) {
                    if (response.code() == 416) return -1;
                    if (response.body() == null || !(response.code() == 206 || (response.code() == 200 && position == 0))) {
                        throw new IOException("WebDAV 不支持读取此音频位置");
                    }
                    block = readBounded(response.body().byteStream(), limit, false);
                    blockStart = position;
                } catch (IOException error) {
                    failed = true;
                    throw error;
                }
            }
            int start = (int) (position - blockStart);
            int count = Math.min(length, block.length - start);
            if (count <= 0) return -1;
            System.arraycopy(block, start, buffer, offset, count);
            return count;
        }
    }

    private static byte[] readBounded(InputStream stream, int limit, boolean complete) throws IOException {
        var output = new ByteArrayOutputStream();
        byte[] bytes = new byte[8192];
        while (output.size() < limit) {
            int count = stream.read(bytes, 0, Math.min(bytes.length, limit - output.size()));
            if (count < 0) return output.toByteArray();
            output.write(bytes, 0, count);
        }
        if (complete && stream.read() != -1) throw new IOException("WebDAV 封面文件过大");
        return output.toByteArray();
    }

    private synchronized JSObject metadata(Connection connection, JSObject file) throws Exception {
        String uri = file.getString("uri");
        String cover = file.getString("coverUri", "");
        String lyrics = file.getString("lyricUri", "");
        long size = file.optLong("size");
        long modified = file.optLong("modified");
        fileUrl(connection, Uri.parse(uri));
        String identity = new org.json.JSONArray().put(uri).put(size).put(modified)
            .put(cover).put(file.optString("coverVersion")).put(lyrics).put(file.optString("lyricVersion")).toString();
        String hash = java.util.UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        var cache = new android.util.AtomicFile(new File(getContext().getCacheDir(), "webdav-tags-" + hash));
        if (modified > 0) {
            try { return new JSObject(new String(cache.readFully(), java.nio.charset.StandardCharsets.UTF_8)); }
            catch (Exception ignored) { /* Read the current version from the NAS. */ }
        }
        JSObject result = new JSObject().put("uri", uri);
        boolean parsed = false;
        var media = new MediaMetadataRetriever();
        try (var source = new AudioBlocks(connection, uri, size)) {
            media.setDataSource(source);
            result.put("title", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE));
            result.put("artist", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
            result.put("album", media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
            String duration = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (duration != null) result.put("duration", Double.parseDouble(duration) / 1000.0);
            if (cover.isEmpty()) ShiyinSmb.putCover(result, media.getEmbeddedPicture());
            parsed = !source.failed;
        } catch (Exception ignored) { /* Keep the song available with filename metadata. */ }
        finally { try { media.release(); } catch (Exception ignored) {} }
        if (!cover.isEmpty()) {
            try (var response = get(connection, cover, null)) {
                if (response.isSuccessful() && response.body() != null) {
                    ShiyinSmb.putCover(result, readBounded(response.body().byteStream(), 8 * 1024 * 1024, true));
                }
            } catch (IOException ignored) { /* The sidecar may have been removed. */ }
        }
        String text = "";
        if (!lyrics.isEmpty()) {
            try (var response = get(connection, lyrics, null)) {
                if (response.isSuccessful() && response.body() != null) text = ShiyinSmb.readLyricText(response.body().byteStream());
            } catch (IOException ignored) { /* Fall back to embedded lyrics. */ }
        }
        if (text.isEmpty()) {
            try (var response = get(connection, uri, null)) {
                if (response.isSuccessful() && response.body() != null) text = ShiyinDownloadTags.readLyrics(response.body().byteStream());
            } catch (IOException ignored) { /* No readable embedded lyrics. */ }
        }
        result.put("text", text).put("parsed", parsed);
        if (modified > 0 && parsed) {
            java.io.FileOutputStream output = null;
            try {
                output = cache.startWrite();
                output.write(result.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                cache.finishWrite(output);
            } catch (IOException error) {
                if (output != null) cache.failWrite(output);
            }
        }
        return result;
    }

    @PluginMethod public void readMetadata(PluginCall call) {
        tags.execute(() -> {
            Connection connection = active;
            JSArray results = new JSArray();
            JSArray files = call.getArray("files", new JSArray());
            for (int index = 0; index < Math.min(files.length(), 8) && active == connection; index++) {
                try {
                    var result = metadata(connection, JSObject.fromJSONObject(files.getJSONObject(index)));
                    result.put("hasCover", !result.optString("artwork").isEmpty())
                        .put("hasLyrics", !result.optString("text").isEmpty());
                    result.remove("artwork");
                    result.remove("text");
                    results.put(result);
                } catch (Exception ignored) { /* Unavailable files can be retried on the next scan. */ }
            }
            call.resolve(new JSObject().put("entries", results));
        });
    }

    @PluginMethod public void mediaInfo(PluginCall call) {
        io.execute(() -> {
            try { call.resolve(metadata(active, call.getData())); }
            catch (Exception error) { call.reject("无法读取 WebDAV 封面或歌词"); }
        });
    }

    @Override protected void handleOnDestroy() {
        io.shutdown();
        tags.shutdown();
        super.handleOnDestroy();
    }
}
