package app.shiyin.music;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.cache.ContentMetadata;
import androidx.media3.datasource.cache.Cache;
import androidx.media3.datasource.cache.CacheEvictor;
import androidx.media3.datasource.cache.CacheSpan;
import androidx.media3.datasource.cache.SimpleCache;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

@UnstableApi
final class ShiyinAudioCache {
    static final long DEFAULT_LIMIT = 1024L * 1024 * 1024;
    private static final String LIMIT_KEY = "limitBytes";
    static final Uri OFFLINE_URI = Uri.parse("data:application/octet-stream;base64,");
    final SimpleCache storage;

    private final SharedPreferences preferences;
    private volatile long limit;

    ShiyinAudioCache(Context context) {
        preferences = context.getSharedPreferences("playback-cache", Context.MODE_PRIVATE);
        limit = preferences.getLong(LIMIT_KEY, DEFAULT_LIMIT);
        storage = new SimpleCache(new File(context.getCacheDir(), "playback-audio"),
            new CacheEvictor() {
                @Override public boolean requiresCacheSpanTouches() { return true; }
                @Override public void onCacheInitialized() {}
                @Override public void onStartFile(Cache cache, String key, long position, long length) {
                    trim(cache, limit - Math.max(0, length));
                }
                @Override public void onSpanAdded(Cache cache, CacheSpan span) { trim(cache, limit); }
                @Override public void onSpanRemoved(Cache cache, CacheSpan span) {}
                @Override public void onSpanTouched(Cache cache, CacheSpan oldSpan, CacheSpan newSpan) {}
            }, new StandaloneDatabaseProvider(context));
    }

    long limitBytes() { return limit; }

    void setLimit(long bytes) {
        synchronized (storage) {
            limit = bytes;
            preferences.edit().putLong(LIMIT_KEY, bytes).apply();
            trim(storage, bytes);
        }
    }

    void clear() {
        synchronized (storage) {
            for (String key : storage.getKeys()) storage.removeResource(key);
        }
    }

    private static void trim(Cache cache, long limit) {
        long target = Math.max(0, limit);
        if (cache.getCacheSpace() <= target) return;
        List<CacheSpan> spans = new ArrayList<>();
        for (String key : cache.getKeys()) spans.addAll(cache.getCachedSpans(key));
        spans.sort(Comparator.comparingLong(span -> span.lastTouchTimestamp));
        for (CacheSpan span : spans) {
            if (cache.getCacheSpace() <= target) break;
            cache.removeSpan(span);
        }
    }

    private static String prefix(String trackId, String quality) {
        String identity = trackId + "\n" + quality;
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)) + ":";
    }

    static String streamKey(String trackId, String quality, Uri uri) {
        return prefix(trackId, quality)
            + UUID.nameUUIDFromBytes(uri.toString().getBytes(StandardCharsets.UTF_8));
    }

    String findComplete(String trackId, String quality) {
        String prefix = prefix(trackId, quality);
        for (String key : storage.getKeys()) {
            if (!key.startsWith(prefix)) continue;
            long length = ContentMetadata.getContentLength(storage.getContentMetadata(key));
            if (length > 0 && storage.isCached(key, 0, length)) return key;
        }
        return null;
    }
}
