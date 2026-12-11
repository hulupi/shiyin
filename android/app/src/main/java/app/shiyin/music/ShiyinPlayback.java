package app.shiyin.music;

import android.content.ComponentName;
import android.net.Uri;
import android.os.Bundle;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionToken;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.google.common.util.concurrent.ListenableFuture;
import java.io.IOException;
import java.util.function.Consumer;

@UnstableApi
@CapacitorPlugin(name = "ShiyinPlayback")
public final class ShiyinPlayback extends Plugin {
    private ListenableFuture<MediaController> connection;
    private final Player.Listener observer = new Player.Listener() {
        @Override public void onEvents(@NonNull Player player, @NonNull Player.Events events) {
            notifyListeners("state", snapshot(player));
        }
    };

    private void withPlayer(PluginCall call, Consumer<MediaController> action) {
        getBridge().executeOnMainThread(() -> {
            if (connection == null) {
                SessionToken token = new SessionToken(getContext(), new ComponentName(getContext(), ShiyinPlaybackService.class));
                connection = new MediaController.Builder(getContext(), token).buildAsync();
                ListenableFuture<MediaController> opened = connection;
                opened.addListener(() -> {
                    try { opened.get().addListener(observer); }
                    catch (Exception ignored) { if (connection == opened) connection = null; }
                }, ContextCompat.getMainExecutor(getContext()));
            }
            ListenableFuture<MediaController> pending = connection;
            pending.addListener(() -> {
                try { action.accept(pending.get()); }
                catch (Exception error) { call.reject("安卓播放器暂不可用"); }
            }, ContextCompat.getMainExecutor(getContext()));
        });
    }

    private static JSObject snapshot(Player player) {
        JSObject state = new JSObject();
        MediaItem item = player.getCurrentMediaItem();
        state.put("id", item == null ? "" : item.mediaId);
        if (item != null && item.localConfiguration != null) {
            Uri uri = item.localConfiguration.uri;
            if ("content".equals(uri.getScheme()) || ShiyinSmb.SCHEME.equals(uri.getScheme()) || ShiyinWebDav.SCHEME.equals(uri.getScheme())) {
                state.put("localPath", uri.toString());
            }
        }
        Bundle extras = item == null ? null : item.mediaMetadata.extras;
        state.put("trackId", extras == null ? "" : extras.getString(ShiyinPlaybackService.TRACK_ID, ""));
        state.put("queueOwner", extras == null ? "" : extras.getString(ShiyinPlaybackService.QUEUE_OWNER, ""));
        state.put("serviceQueue", ShiyinPlaybackService.active != null && ShiyinPlaybackService.active.ownsQueue());
        state.put("playing", player.isPlaying());
        state.put("buffering", player.getPlayWhenReady() && player.getPlaybackState() == Player.STATE_BUFFERING);
        state.put("ended", player.getPlaybackState() == Player.STATE_ENDED);
        // Let the service finish bounded recovery before asking the UI to resolve again.
        state.put("failed", player.getPlayerError() != null
            && !player.getPlayWhenReady());
        state.put("position", player.getCurrentPosition() / 1000.0);
        state.put("duration", player.getDuration() == C.TIME_UNSET ? 0 : player.getDuration() / 1000.0);
        return state;
    }

    private static MediaItem mediaItem(PluginCall call) throws IOException {
        String trackId = call.getString("trackId", "");
        String quality = call.getString("cacheQuality", "");
        boolean offline = call.getBoolean("cached", false);
        String key = offline && ShiyinPlaybackService.active != null
            ? ShiyinPlaybackService.active.cachedAudio(trackId, quality) : null;
        if (offline && key == null) return null;
        String mediaPath = call.getString("path", "");
        Uri uri = offline ? ShiyinAudioCache.OFFLINE_URI
            : mediaPath.startsWith(ShiyinSmb.SCHEME + "://") || mediaPath.startsWith(ShiyinWebDav.SCHEME + "://") || mediaPath.startsWith("content://") ? Uri.parse(mediaPath)
            : ShiyinNetwork.mediaUri(mediaPath);
        if (!offline && !quality.isEmpty()) key = ShiyinAudioCache.streamKey(trackId, quality, uri);
        Bundle extras = new Bundle();
        extras.putString(ShiyinPlaybackService.TRACK_ID, call.getString("trackId", ""));
        MediaMetadata.Builder metadata = new MediaMetadata.Builder().setExtras(extras)
            .setTitle(call.getString("title", "")).setArtist(call.getString("artist", ""))
            .setAlbumTitle(call.getString("album", ""));
        String artwork = call.getString("artwork", "");
        setArtwork(metadata, artwork);
        return new MediaItem.Builder().setUri(uri).setCustomCacheKey(key).setMediaId(call.getString("id", ""))
            .setMediaMetadata(metadata.build()).build();
    }

    static void setArtwork(MediaMetadata.Builder metadata, String artwork) {
        if (artwork.startsWith("https://") || artwork.startsWith("http://")) {
            metadata.setArtworkUri(Uri.parse(artwork));
        }
    }

    @PluginMethod public void updateArtwork(PluginCall call) {
        withPlayer(call, player -> {
            MediaItem current = player.getCurrentMediaItem();
            if (current != null && current.mediaId.equals(call.getString("id", ""))) {
                MediaMetadata.Builder metadata = current.mediaMetadata.buildUpon();
                setArtwork(metadata, call.getString("artwork", ""));
                MediaMetadata updated = metadata.build();
                if (!updated.equals(current.mediaMetadata)) {
                    player.replaceMediaItem(player.getCurrentMediaItemIndex(),
                        current.buildUpon().setMediaMetadata(updated).build());
                }
            }
            call.resolve();
        });
    }

    @PluginMethod public void start(PluginCall call) {
        withPlayer(call, player -> {
            MediaItem item;
            try { item = mediaItem(call); }
            catch (IOException error) { call.reject("音频地址已失效，请重新播放"); return; }
            JSObject result = new JSObject();
            result.put("started", item != null);
            if (item == null) { call.resolve(result); return; }
            if (ShiyinPlaybackService.active != null) ShiyinPlaybackService.active.stopBackground();
            player.setMediaItem(item, Math.max(0, Math.round(call.getDouble("position", 0.0) * 1000)));
            player.setVolume(call.getFloat("volume", 1.0f));
            player.prepare();
            player.play();
            call.resolve(result);
        });
    }

    @PluginMethod public void cacheSettings(PluginCall call) {
        withPlayer(call, player -> {
            ShiyinPlaybackService service = ShiyinPlaybackService.active;
            ShiyinAudioCache cache = service == null ? null : service.audioCache();
            if (cache == null) { call.reject("播放缓存暂不可用"); return; }
            Long limit = call.getLong("limitBytes");
            if (limit != null) {
                if (limit < ShiyinAudioCache.DEFAULT_LIMIT / 4 || limit > ShiyinAudioCache.DEFAULT_LIMIT * 10) {
                    call.reject("缓存上限无效");
                    return;
                }
                cache.setLimit(limit);
            }
            if (call.getBoolean("clear", false)) cache.clear();
            JSObject result = new JSObject();
            result.put("limitBytes", cache.limitBytes());
            result.put("usedBytes", cache.storage.getCacheSpace());
            call.resolve(result);
        });
    }

    @PluginMethod public void configureQueue(PluginCall call) {
        withPlayer(call, player -> {
            if (ShiyinPlaybackService.active == null) { call.reject("播放服务未连接"); return; }
            ShiyinPlaybackService.active.configureQueue(call.getData());
            call.resolve();
        });
    }
    @PluginMethod public void clearUpcoming(PluginCall call) {
        withPlayer(call, player -> {
            MediaItem current = player.getCurrentMediaItem();
            boolean applied = current != null && current.mediaId.equals(call.getString("currentId"));
            if (applied) {
                int index = player.getCurrentMediaItemIndex() + 1;
                if (index < player.getMediaItemCount()) player.removeMediaItems(index, player.getMediaItemCount());
            }
            JSObject result = new JSObject();
            result.put("applied", applied);
            call.resolve(result);
        });
    }

    @PluginMethod public void append(PluginCall call) {
        MediaItem upcoming;
        try { upcoming = mediaItem(call); }
        catch (IOException error) { call.reject("下一首音频地址已失效"); return; }
        withPlayer(call, player -> {
            int count = player.getMediaItemCount();
            boolean applied = count > 0 && player.getMediaItemAt(count - 1).mediaId.equals(call.getString("afterId"));
            if (applied) {
                int previous = player.getCurrentMediaItemIndex();
                if (previous > 0) player.removeMediaItems(0, previous);
                boolean resumeAtNext = player.getPlaybackState() == Player.STATE_ENDED
                    && player.getPlayWhenReady();
                player.addMediaItem(upcoming);
                if (resumeAtNext && player.hasNextMediaItem()) {
                    player.seekToNextMediaItem();
                    player.prepare();
                    player.play();
                }
            }
            JSObject result = new JSObject();
            result.put("applied", applied);
            call.resolve(result);
        });
    }

    @PluginMethod public void control(PluginCall call) {
        withPlayer(call, player -> {
            switch (call.getString("action", "")) {
                case "pause":
                    if (ShiyinPlaybackService.active != null) ShiyinPlaybackService.active.cancelSkip();
                    player.pause();
                    break;
                case "next": if (ShiyinPlaybackService.active != null && ShiyinPlaybackService.active.ownsQueue()) ShiyinPlaybackService.active.skipBackground(); else player.seekToNextMediaItem(); break;
                case "play":
                    if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
                    if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
                    player.play();
                    break;
                case "seek": player.seekTo(Math.max(0, Math.round(call.getDouble("value", 0.0) * 1000))); break;
                case "volume": player.setVolume(call.getFloat("value", 1.0f)); break;
                case "repeat": player.setRepeatMode(call.getBoolean("enabled", false) ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF); break;
                default: break;
            }
            call.resolve(snapshot(player));
        });
    }

    @Override protected void handleOnDestroy() {
        if (connection != null) MediaController.releaseFuture(connection);
        super.handleOnDestroy();
    }
}
