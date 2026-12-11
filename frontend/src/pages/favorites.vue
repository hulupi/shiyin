<script setup lang="ts">
import { computed, onDeactivated, onUnmounted, ref } from "vue";
import type { Track } from "../../../backend/src/contracts";
import { androidScannedTracks } from "../android/smb";
import PageLayout from "../components/PageLayout.vue";
import CollectionView from "../components/CollectionView.vue";
import CatalogCover from "../components/CatalogCover.vue";
import AppIcon from "../components/AppIcon.vue";
import { requestApi } from "../services/api";
import { appUrl } from "../services/urls";
import { loadPlaybackList } from "../services/playbackList";
import { library } from "../stores/library";
import { navigate } from "../services/router";
import { catalogFavoriteKey, catalogFavorites, toggleCatalogFavorite } from "../stores/catalogFavorites";
import type { CatalogFavorite } from "../stores/catalogFavorites";
defineProps<{ currentId?: string; playing: boolean; favoriteIds: string[] }>();
const emit = defineEmits<{
  play: [track: Track, list: Track[]];
  favorite: [track: Track];
  enqueue: [track: Track, next: boolean];
  notify: [message: string];
  navigate: [page: string];
}>();
const query = ref("");
const categories = [
  { label: "歌曲", value: "song" },
  { label: "歌单", value: "playlist" },
  { label: "专辑", value: "album" },
];
const category = ref("song");
const categoryIndex = computed(() => categories.findIndex(item => item.value === category.value));
const savedItems = computed(() => catalogFavorites.value.filter(item => item.kind === category.value));
function coverImage(item: CatalogFavorite) {
  if (item.image) return item.image;
  return item.kind === "album" && item.coverTrackId
    ? appUrl("/api/tracks/" + encodeURIComponent(item.coverTrackId) + "/cover")
    : "";
}
function openFavorite(item: CatalogFavorite) {
  if (item.kind === "playlist") navigate("发现歌单", item.platform, item.id, {
    name: item.name, image: item.image || "", author: item.author || "",
  });
  else navigate("搜索", undefined, "", { favorite: catalogFavoriteKey(item) });
}
let playbackRequest: AbortController | undefined;
const pendingKey = ref("");
function cancelPlaybackRequest() {
  playbackRequest?.abort();
}
onDeactivated(cancelPlaybackRequest);
onUnmounted(cancelPlaybackRequest);

async function playFavorite(item: CatalogFavorite) {
  cancelPlaybackRequest();
  const request = new AbortController();
  playbackRequest = request;
  pendingKey.value = catalogFavoriteKey(item);
  const platform = encodeURIComponent(item.platform);
  const id = encodeURIComponent(item.id);
  const playlistPath = `/discover/${platform}/${id}`;
  const path = item.kind === "playlist" ? playlistPath + "?page=1"
    : `/catalog/albums/${platform}/tracks?` + new URLSearchParams({ id: item.id, name: item.name, artist: item.artist });
  try {
    const data: { tracks: Track[]; hasMore?: boolean } = await requestApi(path, { signal: request.signal });
    const tracks = item.kind === "playlist" && data.hasMore
      ? await loadPlaybackList(playlistPath, data.tracks, 1, request.signal)
      : data.tracks;
    if (request.signal.aborted) return;
    if (tracks.length) emit("play", tracks[0], tracks);
    else emit("notify", "暂无可播放歌曲");
  } catch (error) {
    if (!request.signal.aborted) emit("notify", error instanceof Error ? error.message : "歌曲加载失败");
  } finally {
    if (playbackRequest === request) {
      playbackRequest = undefined;
      pendingKey.value = "";
    }
  }
}
const collection = computed(() => {
  const ids = new Set(library.value.favorites);
  return [
    ...library.value.tracks,
    ...androidScannedTracks.value,
    ...(library.value.onlineTracks || []),
  ].filter((track) => ids.has(track.id));
});
const tracks = computed(() => {
  const keyword = query.value.trim().toLowerCase();
  return keyword
    ? collection.value.filter((track) =>
        (track.title + " " + track.artist + " " + track.album)
          .toLowerCase()
          .includes(keyword),
      )
    : collection.value;
});
</script>
<template>
  <PageLayout
    floating
    title="我的收藏"
  >
    <div class="favorite-categories" role="group" aria-label="收藏类型" :style="{ '--category-index': categoryIndex }">
      <button v-for="item in categories" :key="item.value" type="button"
        :aria-pressed="category === item.value" @click="category = item.value">
        {{ item.label }}
      </button>
    </div>
    <Transition name="favorite-content">
    <CollectionView
      v-if="category === 'song'"
      key="song"
      v-model:query="query"
      :tracks="tracks"
      :current-id="currentId"
      :playing="playing"
      :favorite-ids="favoriteIds"
      :scan-running="library.scan.running"
      :scanned="library.scan.scanned"
      @play="(track, list) => emit('play', track, list)"
      @favorite="emit('favorite', $event)"
      @enqueue="(track, next) => emit('enqueue', track, next)"
      @notify="emit('notify', $event)"
      @navigate="emit('navigate', $event)"
      favorites
    />
    <div v-else :key="category" class="saved-catalog">
      <p v-if="!savedItems.length">暂无收藏{{ category === 'playlist' ? '歌单' : '专辑' }}</p>
      <div v-else class="saved-playlists">
        <article v-for="item in savedItems" :key="catalogFavoriteKey(item)" class="saved-playlist">
          <button type="button" class="playlist-link" :aria-label="'打开 ' + item.name" @click="openFavorite(item)">
            <CatalogCover :name="item.name" :image="coverImage(item)" compact-title />
          </button>
          <div class="playlist-actions">
            <el-button circle type="primary" :aria-label="'播放 ' + item.name" title="播放"
              :loading="pendingKey === catalogFavoriteKey(item)" @click="playFavorite(item)">
              <AppIcon name="play" :size="16" fill="currentColor" />
            </el-button>
          </div>
          <div class="playlist-title">
            <button type="button" class="playlist-link" :title="item.name" @click="openFavorite(item)">
              <strong>{{ item.name }}</strong>
            </button>
            <button type="button" class="remove-favorite" aria-label="取消收藏" title="取消收藏" @click="toggleCatalogFavorite(item)">
              <AppIcon name="trash" :size="16" />
            </button>
          </div>
          <small>
            <span>{{ item.kind === 'playlist' ? item.author || '未知作者' : item.artist || '未知歌手' }}</span>
            <span v-if="item.kind === 'playlist' && item.count">{{ item.count }} 首</span>
          </small>
        </article>
      </div>
    </div>
    </Transition>
  </PageLayout>
</template>

<style scoped>
.favorite-categories {
  --tab-width: 3em;
  position: relative;
  display: flex;
  flex-shrink: 0;
  gap: 20px;
  margin: 0 var(--list-right-inset, 16px) 14px 0;
}
.favorite-categories button {
  width: var(--tab-width);
  padding: 0 0 12px;
  border: 0;
  background: transparent;
  color: var(--day-text);
  font: inherit;
  font-weight: 600;
  cursor: pointer;
  transition: color 160ms ease;
}
.favorite-categories button:hover,
.favorite-categories button[aria-pressed="true"] {
  color: var(--day-accent-text, var(--green));
}
.favorite-categories::after {
  position: absolute;
  inset-block-end: 0;
  inset-inline-start: calc((var(--tab-width) - 24px) / 2);
  width: 24px;
  height: 3px;
  border-radius: 3px;
  background: var(--green);
  transform: translateX(calc(var(--category-index) * (var(--tab-width) + 20px)));
  transition: transform 180ms ease;
  content: "";
}
.favorite-content-enter-active { transition: opacity 160ms ease; }
.favorite-content-enter-from { opacity: 0; }
.saved-catalog { flex: 1; min-height: 0; overflow-y: auto; margin-inline-end: var(--list-right-inset, 16px); }
.saved-playlists { display: grid; grid-template-columns: repeat(auto-fill, minmax(150px, 1fr)); gap: 22px 16px; }
.saved-playlist { position: relative; min-width: 0; }
.playlist-link { display: block; width: 100%; padding: 0; border: 0; background: transparent; color: inherit; text-align: start; cursor: pointer; }
.playlist-title { display: flex; align-items: center; gap: 6px; margin-top: 8px; }
.playlist-title .playlist-link { min-width: 0; }
.playlist-link strong { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.playlist-link:hover strong { color: var(--green); }
.saved-playlist small { display: flex; justify-content: space-between; gap: 6px; margin-top: 4px; color: var(--day-muted); }
.saved-playlist small span:first-child { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.saved-playlist small span:last-child { white-space: nowrap; }
.remove-favorite { display: grid; flex: 0 0 24px; height: 24px; place-items: center; padding: 0; border: 0; border-radius: 4px; background: transparent; color: var(--day-muted); cursor: pointer; }
.remove-favorite:hover { color: var(--day-text); background: var(--day-surface-soft); }
.playlist-actions { position: absolute; inset: 0 0 auto; aspect-ratio: 1; display: flex; justify-content: flex-end; align-items: flex-end; gap: 6px; padding: 10px; box-sizing: border-box; pointer-events: none; }
.playlist-actions > .el-button { margin: 0; pointer-events: auto; }
@media (hover: hover) and (pointer: fine) {
  .playlist-link :deep(.chart-cover img) { transition: transform 180ms ease; }
  .playlist-actions > .el-button,
  .remove-favorite { transition: opacity 180ms ease, transform 180ms ease; }
  .saved-playlist:hover .playlist-link :deep(.chart-cover img) { transform: scale(1.045); }
  .saved-playlist:not(:hover):not(:focus-within) :is(.playlist-actions > .el-button, .remove-favorite) {
    opacity: 0;
    transform: translateY(5px);
    pointer-events: none;
  }
}
@media (prefers-reduced-motion: reduce) {
  .favorite-categories::after,
  .favorite-categories button,
  .favorite-content-enter-active,
  .playlist-link :deep(.chart-cover img),
  .playlist-actions > .el-button,
  .remove-favorite { transition: none; }
}
@media (max-width: 700px) {
  .saved-playlists { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
