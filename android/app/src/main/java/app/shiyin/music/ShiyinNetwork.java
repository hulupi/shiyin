package app.shiyin.music;

import android.content.Context;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.security.NetworkSecurityPolicy;
import android.util.Base64;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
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

    private static HttpUrl publicUrl(String value, boolean media) throws IOException {
        HttpUrl url = value == null ? null : HttpUrl.parse(value);
        if (url == null || !url.username().isEmpty() || !url.password().isEmpty()
                || url.host().matches("[0-9.]+") || url.host().contains(":")) {
            throw new IOException("需要公开的音频或接口地址");
        }
        if (!url.isHttps()) {
            if (!media) throw new IOException("在线接口需要 HTTPS 地址");
            if (!NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(url.host())) {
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
    public void download(PluginCall call) {
        String filename = call.getString("filename", "music.mp3");
        boolean flac = filename.endsWith(".flac");
        if (filename.trim().isEmpty() || filename.contains("/") || filename.contains("\\")
                || (!flac && !filename.endsWith(".mp3"))) {
            call.reject("无效的歌曲文件名");
            return;
        }
        IO.execute(() -> {
            File temporary = null;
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
                        if (copy(input, output) == 0) throw new IOException("Empty audio response");
                    }
                }

                String warning = "";
                ShiyinDownloadTags.Cover cover = null;
                if (embed && !coverUrl.isEmpty()) {
                    try { cover = downloadCover(coverUrl); }
                    catch (IOException | RuntimeException error) { warning = "封面获取失败"; }
                }
                if (embed && coverUrl.isEmpty()) warning = "未获取到封面";
                if ((saveLyrics || embed) && lyrics.isEmpty()) warning = appendWarning(warning, "未获取到歌词");

                String actualName;
                boolean hasLyrics = false;
                try (RandomAccessFile input = new RandomAccessFile(temporary, "r")) {
                    ShiyinDownloadTags.Header header = new ShiyinDownloadTags.Header(new byte[0], 0, false);
                    if (embed || (saveLyrics && !lyrics.isEmpty())) {
                        String title = call.getString("title", "");
                        String artist = call.getString("artist", "");
                        String album = call.getString("album", "");
                        try {
                            header = flac
                                ? ShiyinDownloadTags.flac(input, embed, title, artist, album, lyrics, cover)
                                : ShiyinDownloadTags.mp3(input, embed, title, artist, album, lyrics, cover);
                        } catch (IOException error) {
                            if (embed) warning = appendWarning(warning, "标签写入失败，已保留原音频");
                        }
                    }
                    hasLyrics = header.hasLyrics;
                    input.seek(header.offset);
                    byte[] headerBytes = header.bytes;
                    actualName = publishDownload(filename, flac ? "audio/flac" : "audio/mpeg", true, output -> {
                        output.write(headerBytes);
                        byte[] buffer = new byte[32768];
                        int count;
                        while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                    });
                }

                if (saveLyrics && !lyrics.isEmpty() && !hasLyrics) {
                    String sidecar = actualName.substring(0, actualName.lastIndexOf('.')) + ".lrc";
                    try {
                        publishDownload(sidecar, "application/octet-stream", false,
                            output -> output.write((lyrics + "\n").getBytes(StandardCharsets.UTF_8)));
                    } catch (IOException | RuntimeException error) {
                        warning = appendWarning(warning, "同名 LRC 保存失败");
                    }
                }
                call.resolve(new JSObject().put("saved", true).put("warning", warning));
            } catch (IOException | RuntimeException error) {
                call.reject("下载失败，请检查网络和手机存储空间后重试");
            } finally {
                if (temporary != null) temporary.delete();
            }
        });
    }

    private static String appendWarning(String warning, String next) {
        return warning.isEmpty() ? next : warning + "，" + next;
    }

    private static long copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[32768];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
            total += count;
        }
        return total;
    }

    private static ShiyinDownloadTags.Cover downloadCover(String url) throws IOException {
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

    private interface DownloadWriter {
        void write(OutputStream output) throws IOException;
    }

    private String publishDownload(String filename, String mime, boolean allowRename, DownloadWriter writer) throws IOException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return publishLegacyDownload(filename, allowRename, writer);
        }
        ContentResolver resolver = getContext().getContentResolver();
        ContentValues metadata = new ContentValues();
        metadata.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
        metadata.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        metadata.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/拾音");
        metadata.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri destination = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, metadata);
        if (destination == null) throw new IOException("Cannot create download");
        boolean published = false;
        try {
            String name;
            try (android.database.Cursor cursor = resolver.query(destination,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor == null || !cursor.moveToFirst()) throw new IOException("Cannot read download name");
                name = cursor.getString(0);
            }
            if (!allowRename && !filename.equals(name)) throw new IOException("Sidecar name already exists");
            try (OutputStream output = resolver.openOutputStream(destination, "w")) {
                if (output == null) throw new IOException("Cannot open destination");
                writer.write(output);
            }
            ContentValues complete = new ContentValues();
            complete.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(destination, complete, null, null) != 1) throw new IOException("Cannot publish download");
            published = true;
            return name;
        } finally {
            if (!published) {
                try { resolver.delete(destination, null, null); } catch (RuntimeException ignored) { }
            }
        }
    }

    private synchronized String publishLegacyDownload(String filename, boolean allowRename, DownloadWriter writer) throws IOException {
        File directory = getContext().getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (directory == null) throw new IOException("Storage unavailable");
        File temporary = File.createTempFile("music-", ".part", directory);
        try {
            try (OutputStream output = new java.io.FileOutputStream(temporary)) { writer.write(output); }
            File destination = new File(directory, filename);
            int extension = filename.lastIndexOf('.');
            for (int index = 1; destination.exists(); index++) {
                if (!allowRename) throw new IOException("Sidecar name already exists");
                destination = new File(directory, filename.substring(0, extension) + " (" + index + ")" + filename.substring(extension));
            }
            if (!temporary.renameTo(destination)) throw new IOException("Cannot publish download");
            return destination.getName();
        } finally {
            temporary.delete();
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
