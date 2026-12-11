package app.shiyin.music;

import android.content.Context;
import android.content.ContentResolver;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.util.Base64;
import android.provider.DocumentsContract;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

@CapacitorPlugin(name = "ShiyinNetwork")
public final class ShiyinNetwork extends Plugin {
    static final String AUDIO_PREFIX = "/_shiyin_audio/";
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final ExecutorService IO = Executors.newFixedThreadPool(6);
    private static final Map<String, HttpUrl> AUDIO = new LinkedHashMap<>();
    private static final OkHttpClient NETWORK = new OkHttpClient.Builder()
        .dns(ShiyinNetwork::resolvePublic)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .callTimeout(25, TimeUnit.SECONDS)
        .build();
    private static final OkHttpClient HTTPS = NETWORK.newBuilder()
        .addInterceptor(chain -> followPublicRedirects(chain, false))
        .build();
    private static final OkHttpClient MEDIA = NETWORK.newBuilder()
        .addInterceptor(chain -> followPublicRedirects(chain, true))
        .callTimeout(0, TimeUnit.SECONDS)
        .build();
    private static final OkHttpClient PROBE = MEDIA.newBuilder().callTimeout(5000, TimeUnit.MILLISECONDS).build();

    private static List<InetAddress> resolvePublic(String host) throws UnknownHostException {
        List<InetAddress> addresses = Dns.SYSTEM.lookup(host);
        for (InetAddress address : addresses) {
            byte[] bytes = address.getAddress();
            int first = bytes[0] & 255;
            int second = bytes[1] & 255;
            boolean nonPublic = bytes.length == 4
                ? first == 0 || first >= 224 || (first == 100 && second >= 64 && second <= 127)
                : (first & 0xe0) != 0x20;
            if (nonPublic || address.isAnyLocalAddress() || address.isLoopbackAddress()
                    || address.isLinkLocalAddress() || address.isSiteLocalAddress() || address.isMulticastAddress()) {
                throw new UnknownHostException("不允许访问本地网络");
            }
        }
        return addresses;
    }

    private static boolean allowsHttpMedia(String host) {
        for (String domain : new String[] {"qq.com", "music.126.net", "kuwo.cn", "kugou.com", "migu.cn"}) {
            if (host.equals(domain) || host.endsWith("." + domain)) return true;
        }
        return false;
    }

    private static HttpUrl publicUrl(String value, boolean media) throws IOException {
        HttpUrl url = value == null ? null : HttpUrl.parse(value);
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()
                || url.host().matches("[0-9.]+") || url.host().contains(":")) {
            throw new IOException("需要公开的音频或接口地址");
        }
        if (!url.isHttps()) {
            if (!media) throw new IOException("在线接口需要 HTTPS 地址");
            if (!allowsHttpMedia(url.host())) {
                // Some sources return HTTP links for hosts that also serve the same path over HTTPS.
                url = url.newBuilder().scheme("https").build();
            }
        }
        return url;
    }

    static OkHttpClient mediaClient() { return MEDIA; }

    static Uri mediaUri(String path) throws IOException {
        if (!path.startsWith(AUDIO_PREFIX)) throw new IOException("Invalid audio path");
        synchronized (AUDIO) {
            HttpUrl url = AUDIO.get(path.substring(AUDIO_PREFIX.length()));
            if (url == null) throw new IOException("Unknown audio path");
            return Uri.parse(url.toString());
        }
    }

    private static Response followPublicRedirects(Interceptor.Chain chain, boolean media) throws IOException {
        Request request = chain.request();
        HttpUrl initialUrl = publicUrl(request.url().toString(), media);
        if (!initialUrl.equals(request.url())) request = request.newBuilder().url(initialUrl).build();
        for (int i = 0; i < 5; i++) {
            Response response = chain.proceed(request);
            String location = response.header("Location");
            int code = response.code();
            if (location == null || !(code == 301 || code == 302 || code == 303 || code == 307 || code == 308)) {
                return response;
            }
            response.close();
            HttpUrl target = request.url().resolve(location);
            target = publicUrl(target == null ? null : target.toString(), media);
            Request.Builder next = request.newBuilder().url(target);
            if (!target.host().equals(request.url().host()) || target.port() != request.url().port() || !target.scheme().equals(request.url().scheme())) {
                next.removeHeader("Authorization").removeHeader("Cookie");
            }
            if (code == 303 || ((code == 301 || code == 302) && request.method().equals("POST"))) next.get();
            request = next.build();
        }
        throw new IOException("重定向次数过多");
    }

    private static NetworkCapabilities activeCapabilities(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        return manager.getNetworkCapabilities(manager.getActiveNetwork());
    }

    static boolean isWifi(Context context) {
        NetworkCapabilities capabilities = activeCapabilities(context);
        return capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    @PluginMethod
    public void connectionStatus(PluginCall call) {
        NetworkCapabilities capabilities = activeCapabilities(getContext());
        JSObject result = new JSObject();
        result.put("wifi", capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI));
        result.put("connected", capabilities != null
            && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
        call.resolve(result);
    }

    @PluginMethod
    public void request(PluginCall call) {
        IO.execute(() -> {
            try {
                Request.Builder builder = new Request.Builder().url(publicUrl(call.getString("url"), false))
                    .header("User-Agent", "Mozilla/5.0");
                JSObject headers = call.getObject("headers", new JSObject());
                headers.keys().forEachRemaining(name -> {
                    if (!name.matches("(?i)host|connection|content-length|transfer-encoding|accept-encoding|proxy-.*")) {
                        builder.header(name, headers.optString(name));
                    }
                });
                String method = call.getString("method", "GET").toUpperCase(Locale.ROOT);
                String body = call.getString("body");
                RequestBody data = body == null ? null : RequestBody.create(Base64.decode(body, Base64.DEFAULT), null);
                if (data == null && (method.equals("POST") || method.equals("PUT") || method.equals("PATCH"))) {
                    data = RequestBody.create(new byte[0], null);
                }
                int limit = Math.max(1, Math.min(MAX_BYTES, call.getInt("limit", MAX_BYTES)));
                int timeout = Math.max(1000, Math.min(25000, call.getInt("timeout", 25000)));
                OkHttpClient client = HTTPS.newBuilder().callTimeout(timeout, TimeUnit.MILLISECONDS).build();
                try (Response response = client.newCall(builder.method(method, data).build()).execute()) {
                    JSObject responseHeaders = new JSObject();
                    for (String name : response.headers().names()) {
                        responseHeaders.put(name.toLowerCase(Locale.ROOT), response.header(name));
                    }
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    ResponseBody responseBody = response.body();
                    if (responseBody != null) {
                        try (InputStream input = responseBody.byteStream()) {
                            byte[] chunk = new byte[8192];
                            int count;
                            while ((count = input.read(chunk)) != -1) {
                                if (output.size() + count > limit) throw new IOException("在线响应过大");
                                output.write(chunk, 0, count);
                            }
                        }
                    }
                    JSObject result = new JSObject();
                    result.put("statusCode", response.code());
                    result.put("headers", responseHeaders);
                    result.put("data", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP));
                    call.resolve(result);
                }
            } catch (IOException | IllegalArgumentException error) {
                call.reject("在线请求失败，请检查网络或稍后重试");
            }
        });
    }

    @PluginMethod
    public void deleteTrack(PluginCall call) {
        Uri directory = Uri.parse(call.getString("directoryUri", ""));
        Uri file = Uri.parse(call.getString("fileUri", ""));
        IO.execute(() -> {
            try {
                if (ShiyinSmb.SCHEME.equals(directory.getScheme())) {
                    ShiyinSmb.deleteTrack(directory, file);
                } else if (ShiyinWebDav.SCHEME.equals(directory.getScheme())) {
                    ShiyinWebDav.deleteTrack(directory, file);
                } else {
                    var resolver = getContext().getContentResolver();
                    if (!"content".equals(directory.getScheme()) || !"content".equals(file.getScheme()) ||
                            !java.util.Objects.equals(directory.getAuthority(), file.getAuthority()) ||
                            !DocumentsContract.isTreeUri(directory) || !DocumentsContract.isTreeUri(file) ||
                            !DocumentsContract.isDocumentUri(getContext(), file) ||
                            !DocumentsContract.getTreeDocumentId(directory).equals(DocumentsContract.getTreeDocumentId(file)) ||
                            DocumentsContract.getTreeDocumentId(directory).equals(DocumentsContract.getDocumentId(file))) {
                        throw new IOException("歌曲不在当前手机音乐目录");
                    }
                    try (var cursor = resolver.query(file, new String[] { DocumentsContract.Document.COLUMN_MIME_TYPE },
                            null, null, null)) {
                        if (cursor == null || !cursor.moveToFirst() ||
                                DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(0))) {
                            throw new IOException("歌曲文件不存在");
                        }
                    }
                    if (!DocumentsContract.deleteDocument(resolver, file)) throw new IOException("手机存储未能删除歌曲文件");
                }
                call.resolve();
            } catch (IOException | RuntimeException error) {
                call.reject(error.getMessage() == null ? "删除失败，请检查目录权限" : error.getMessage());
            }
        });
    }

    @PluginMethod
    public void download(PluginCall call) {
        String filename = call.getString("filename", "music.mp3");
        Uri directory = Uri.parse(call.getString("directoryUri", ""));
        boolean smb = ShiyinSmb.SCHEME.equals(directory.getScheme());
        boolean webDav = ShiyinWebDav.SCHEME.equals(directory.getScheme());
        if (!smb && !webDav && !("content".equals(directory.getScheme()) && DocumentsContract.isTreeUri(directory))) {
            call.reject("请先在音乐存储目录中选择扫描文件夹");
            return;
        }
        if (!smb && !webDav && getContext().checkUriPermission(directory, android.os.Process.myPid(),
                android.os.Process.myUid(), android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            call.reject("扫描目录没有写入权限，请在设置中重新选择该文件夹");
            return;
        }
        boolean requestedFlac = filename.endsWith(".flac");
        if (filename.trim().isEmpty() || filename.contains("/") || filename.contains("\\")
                || (!requestedFlac && !filename.endsWith(".mp3"))) {
            call.reject("无效的歌曲文件名");
            return;
        }
        IO.execute(() -> {
            File temporary = null;
            boolean saving = false;
            try {
                String lyrics = call.getString("lyrics", "").trim();
                boolean embed = call.getBoolean("embedMetadata", true);
                boolean saveLyrics = call.getBoolean("saveLyrics", true);
                String coverUrl = call.getString("coverUrl", "");
                Uri source = mediaUri(call.getString("path", ""));
                Request request = new Request.Builder().url(source.toString())
                    .header("User-Agent", "Mozilla/5.0").build();
                temporary = File.createTempFile("music-", ".part", getContext().getCacheDir());
                try (Response response = MEDIA.newCall(request).execute()) {
                    if (response.code() != 200 || !isAudio(response)) throw new IOException("Invalid audio response");
                    try (InputStream input = response.body().byteStream();
                         OutputStream output = new java.io.FileOutputStream(temporary)) {
                        int id = call.getInt("id", 0);
                        long total = response.body().contentLength();
                        long received = copyDownload(input, output, id, total);
                        if (received == 0) throw new IOException("Empty audio response");
                        reportDownloadProgress(id, received, total, true);
                    }
                }

                String warning = "";
                if ((saveLyrics || embed) && lyrics.isEmpty()) {
                    try (InputStream original = new java.io.FileInputStream(temporary)) {
                        lyrics = ShiyinDownloadTags.readLyrics(original);
                    } catch (IOException | RuntimeException ignored) { /* The original may have no readable tags. */ }
                }
                ShiyinDownloadTags.Cover cover = null;
                boolean originalHasCover = false;
                if (embed && !coverUrl.isEmpty()) {
                    try { cover = downloadCover(coverUrl); }
                    catch (IOException | RuntimeException ignored) { /* Fall back to the downloaded audio. */ }
                }
                if (embed && cover == null) {
                    cover = embeddedCover(temporary);
                    originalHasCover = cover != null;
                    if (cover == null) warning = coverUrl.isEmpty() ? "音源未提供封面" : "在线封面获取失败";
                }

                saving = true;
                String actualName;
                boolean hasLyrics = false;
                boolean embeddedCover = originalHasCover;
                boolean savedCover = false;
                boolean savedLyrics = false;
                String format;
                try (RandomAccessFile input = new RandomAccessFile(temporary, "r")) {
                    ShiyinDownloadTags.AudioFormat detected;
                    try { detected = ShiyinDownloadTags.audioFormat(input); }
                    catch (IOException ignored) { detected = null; }
                    if (detected == null) {
                        call.reject("无法识别音源返回的音频格式，下载文件未保存");
                        return;
                    }
                    format = detected.extension();
                    if (requestedFlac && !format.equals("flac")) {
                        warning = appendWarning(warning, "音源返回 " + format.toUpperCase(java.util.Locale.ROOT) + "，已按实际格式保存");
                    }
                    String outputFilename = filename.substring(0, filename.lastIndexOf('.') + 1) + format;
                    String mime = detected.mime();
                    ShiyinDownloadTags.Header header = new ShiyinDownloadTags.Header(new byte[0], 0, false);
                    if (embed || (saveLyrics && !lyrics.isEmpty())) {
                        String title = call.getString("title", "");
                        String artist = call.getString("artist", "");
                        String album = call.getString("album", "");
                        try {
                            if (!(format.equals("flac") || format.equals("mp3"))) {
                                if (embed) warning = appendWarning(warning, "当前音频格式不支持写入标签，已保留原音频");
                            } else {
                                input.seek(format.equals("flac") ? detected.offset() : 0);
                                header = format.equals("flac")
                                    ? ShiyinDownloadTags.flac(input, embed, title, artist, album, lyrics, cover)
                                    : ShiyinDownloadTags.mp3(input, embed, title, artist, album, lyrics, cover);
                                embeddedCover = embed && cover != null;
                            }
                        } catch (IOException error) {
                            android.util.Log.w("ShiyinDownload", "Unable to write " + format + " tags", error);
                            if (embed) warning = appendWarning(warning, "标签写入失败，已保留原音频");
                        }
                    }
                    hasLyrics = header.hasLyrics;
                    input.seek(header.offset);
                    byte[] headerBytes = header.bytes;
                    actualName = publishDownload(directory, outputFilename, mime, true, output -> {
                        output.write(headerBytes);
                        byte[] buffer = new byte[32768];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                    });
                }

                if ((saveLyrics || embed) && lyrics.isEmpty() && !hasLyrics) {
                    warning = appendWarning(warning, call.getBoolean("lyricRequestFailed", false)
                        ? "在线歌词请求失败，音频中未找到内嵌歌词" : "音源未提供歌词");
                }
                if (saveLyrics && !lyrics.isEmpty() && !hasLyrics) {
                    String sidecar = actualName.substring(0, actualName.lastIndexOf('.')) + ".lrc";
                    byte[] lrc = (lyrics + "\n").getBytes(StandardCharsets.UTF_8);
                    try {
                        publishDownload(directory, sidecar, "application/octet-stream", false,
                            output -> output.write(lrc));
                        savedLyrics = true;
                        if (embed) warning = appendWarning(warning, "歌词未内嵌，已保存同名 LRC");
                    } catch (IOException | RuntimeException error) {
                        warning = appendWarning(warning, "同名 LRC 保存失败");
                    }
                }
                if (embed && cover != null && !embeddedCover) {
                    String suffix = switch (cover.mime) {
                        case "image/png" -> ".png";
                        case "image/webp" -> ".webp";
                        case "image/gif" -> ".gif";
                        case "image/avif" -> ".avif";
                        case "image/jpeg" -> ".jpg";
                        default -> "";
                    };
                    if (!suffix.isEmpty()) {
                        String sidecar = actualName.substring(0, actualName.lastIndexOf('.')) + suffix;
                        byte[] artwork = cover.bytes;
                        try {
                            publishDownload(directory, sidecar, cover.mime, false, output -> output.write(artwork));
                            savedCover = true;
                            warning = appendWarning(warning, "封面未内嵌，已保存同名图片");
                        } catch (IOException | RuntimeException error) {
                            warning = appendWarning(warning, "同名封面保存失败");
                        }
                    }
                }
                call.resolve(new JSObject().put("saved", true).put("warning", warning)
                    .put("embeddedLyrics", hasLyrics).put("embeddedCover", embeddedCover)
                    .put("savedCover", savedCover).put("savedLyrics", savedLyrics).put("filename", actualName).put("format", format));
            } catch (IOException | RuntimeException error) {
                if (saving && webDav) {
                    String detail = error instanceof IOException ? error.getMessage() : null;
                    call.reject((detail == null ? "无法写入 WebDAV 音乐目录" : detail) + "，请检查 NAS 写入和重命名权限");
                    return;
                }
                call.reject(saving
                    ? (smb ? "无法写入 SMB 扫描目录，请检查 NAS 连接及共享目录写入权限"
                           : "无法写入手机扫描目录，请检查写入权限和剩余空间")
                    : "下载失败，请检查网络和手机存储空间后重试");
            } finally {
                if (temporary != null) temporary.delete();
            }
        });
    }

    private static String appendWarning(String warning, String next) {
        return warning.isEmpty() ? next : warning + "，" + next;
    }

    private void reportDownloadProgress(int id, long received, long total, boolean saving) {
        notifyListeners("downloadProgress", new JSObject().put("id", id)
            .put("received", received).put("total", total).put("saving", saving));
    }

    private long copyDownload(InputStream input, OutputStream output, int id, long total) throws IOException {
        byte[] buffer = new byte[32768];
        long received = 0;
        long nextReport = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
            received += count;
            long now = android.os.SystemClock.elapsedRealtime();
            if (now >= nextReport) {
                reportDownloadProgress(id, received, total, false);
                nextReport = now + 250;
            }
        }
        return received;
    }

    static ShiyinDownloadTags.Cover downloadCover(String url) throws IOException {
        Request request = new Request.Builder().url(publicUrl(url, false))
            .header("User-Agent", "Mozilla/5.0").build();
        try (Response response = HTTPS.newCall(request).execute()) {
            if (!response.isSuccessful() || response.body() == null) throw new IOException("Unavailable cover");
            try (InputStream input = response.body().byteStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (bytes.size() + count > MAX_BYTES) throw new IOException("Cover too large");
                    bytes.write(buffer, 0, count);
                }
                return new ShiyinDownloadTags.Cover(bytes.toByteArray());
            }
        }
    }

    static ShiyinDownloadTags.Cover embeddedCover(File audio) {
        var media = new android.media.MediaMetadataRetriever();
        try {
            media.setDataSource(audio.getAbsolutePath());
            byte[] picture = media.getEmbeddedPicture();
            return picture == null ? null : new ShiyinDownloadTags.Cover(picture);
        } catch (IOException | RuntimeException error) {
            return null;
        } finally {
            try { media.release(); } catch (Exception ignored) {}
        }
    }

    interface DownloadWriter {
        void write(OutputStream output) throws IOException;
    }

    private String publishDownload(Uri directory, String filename, String mime, boolean allowRename,
                                   DownloadWriter writer) throws IOException {
        if (ShiyinSmb.SCHEME.equals(directory.getScheme())) {
            return ShiyinSmb.publishDownload(directory, filename, allowRename, writer);
        }
        if (ShiyinWebDav.SCHEME.equals(directory.getScheme())) {
            return ShiyinWebDav.publishDownload(getContext(), directory, filename, mime, allowRename, writer);
        }
        ContentResolver resolver = getContext().getContentResolver();
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(directory, DocumentsContract.getTreeDocumentId(directory));
        Uri destination = DocumentsContract.createDocument(resolver, parent, mime, filename);
        if (destination == null) throw new IOException("Cannot create download");
        boolean published = false;
        try {
            String name;
            try (android.database.Cursor cursor = resolver.query(destination,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst()) throw new IOException("Cannot read download name");
                name = cursor.getString(0);
            }
            if (!allowRename && !filename.equals(name)) throw new IOException("Sidecar name already exists");
            try (OutputStream output = resolver.openOutputStream(destination, "w")) {
                if (output == null) throw new IOException("Cannot open destination");
                writer.write(output);
            }
            published = true;
            return name;
        } finally {
            if (!published) {
                try { DocumentsContract.deleteDocument(resolver, destination); }
                catch (IOException | RuntimeException ignored) { }
            }
        }
    }

    @PluginMethod
    public void audio(PluginCall call) {
        IO.execute(() -> probeAudio(call));
    }

    private static void probeAudio(PluginCall call) {
        try {
            HttpUrl url = publicUrl(call.getString("url"), true);
            Request request = new Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0")
                .header("Range", "bytes=0-1")
                .header("Accept-Encoding", "identity")
                .build();
            try (Response response = PROBE.newCall(request).execute()) {
                if (!isAudio(response)) throw new IOException("链接无法播放");
            }
            String id = UUID.randomUUID().toString();
            synchronized (AUDIO) {
                AUDIO.put(id, url);
                while (AUDIO.size() > 16) AUDIO.remove(AUDIO.keySet().iterator().next());
            }
            JSObject result = new JSObject();
            result.put("path", AUDIO_PREFIX + id);
            call.resolve(result);
        } catch (IOException error) {
            call.reject(error.getMessage());
        }
    }

    private static boolean isAudio(Response response) {
        String type = response.header("Content-Type", "application/octet-stream");
        return response.isSuccessful() && response.body() != null
            && !type.matches("(?i)text/.*|.*(?:json|xml|html).*");
    }
}
