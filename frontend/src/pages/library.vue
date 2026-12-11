<script setup lang="ts">
import { computed, ref } from "vue";
import type { Track } from "../../../backend/src/contracts";
import PageLayout from "../components/PageLayout.vue";
import LibraryOrganizer from "../components/LibraryOrganizer.vue";
import LibraryOrganizerSettings from "../components/LibraryOrganizerSettings.vue";
import CollectionView from "../components/CollectionView.vue";
import { library, scanLibrary } from "../stores/library";
import { isAndroidOnline } from "../services/platform";
import { androidMusicDirectory, androidMusicScanned, androidMusicScanning, androidMusicTracks, scanAndroidMusic } from "../android/smb";
import { navigate } from "../services/router";
import { androidMusicOrganizing, organizeAndroidLocalMusic } from "../android/smb";
defineProps<{ currentId?: string; playing: boolean; favoriteIds: string[] }>();
const emit = defineEmits<{
  play: [track: Track, list: Track[]];
  favorite: [track: Track];
  enqueue: [track: Track, next: boolean];
  notify: [message: string];
  navigate: [page: string];
}>();
const organizerOpen = ref(false);
const androidResult = ref<{ changes: string[]; warnings: string[] }>();
const organizerError = ref("");
async function organizeAndroid() {
  androidResult.value = undefined;
  organizerError.value = "";
  try { androidResult.value = await organizeAndroidLocalMusic(); }
  catch (error) { organizerError.value = error instanceof Error ? error.message : "整理失败"; }
}
const query = ref("");
const sort = ref<"default" | "added-desc" | "added-asc" | "modified-desc">("added-desc");
const collection = computed(() => isAndroidOnline ? androidMusicTracks.value : library.value.tracks);
async function scan() {
  if (!isAndroidOnline) {
    if (library.value.musicDirectoryConfigured === false) return navigate("设置");
    return scanLibrary();
  }
  if (!androidMusicDirectory.value) return navigate("设置");
  try { await scanAndroidMusic(); }
  catch (reason) { emit("notify", reason instanceof Error ? reason.message : "无法扫描音乐目录"); }
}
const tracks = computed(() => {
  const keyword = query.value.trim().toLowerCase();
  const filtered = keyword
    ? collection.value.filter((track) =>
        (track.title + " " + track.artist + " " + track.album)
          .toLowerCase()
          .includes(keyword),
      )
    : collection.value;
  if (sort.value === "default") return filtered;
  if (sort.value === "modified-desc") {
    return [...filtered].sort((a, b) => b.modified - a.modified);
  }
  const direction = sort.value === "added-asc" ? 1 : -1;
  return [...filtered].sort((a, b) => {
    if (a.addedAt === undefined) return b.addedAt === undefined ? 0 : 1;
    if (b.addedAt === undefined) return -1;
    return direction * (a.addedAt - b.addedAt);
  });
});
</script>
<template>
  <PageLayout
    class="library-page"
    title="本地音乐"
    local
  >
    <LibraryOrganizer v-if="!isAndroidOnline" v-model="organizerOpen" />
    <el-dialog v-else v-model="organizerOpen" title="本地音乐整理" width="min(440px, 94vw)">
      <LibraryOrganizerSettings />
      <p v-if="organizerError" role="alert">{{ organizerError }}</p>
      <template v-if="androidResult">
        <p>已更新 {{ androidResult.changes.length }} 项，{{ androidResult.warnings.length }} 条提示</p>
        <ul v-if="androidResult.changes.length">
          <li v-for="(change, index) in androidResult.changes" :key="index">{{ change }}</li>
        </ul>
        <ul v-if="androidResult.warnings.length">
          <li v-for="(warning, index) in androidResult.warnings" :key="index">{{ warning }}</li>
        </ul>
      </template>
      <template #footer>
        <el-button type="primary" :loading="androidMusicOrganizing || androidMusicScanning"
          @click="organizeAndroid">开始整理</el-button>
      </template>
    </el-dialog>
    <CollectionView
      plain-empty
      v-model:query="query"
      :tracks="tracks"
      :current-id="currentId"
      :playing="playing"
      :favorite-ids="favoriteIds"
      :scan-running="isAndroidOnline ? androidMusicScanning : library.scan.running"
      :scanned="isAndroidOnline ? (androidMusicScanning ? androidMusicScanned : collection.length) : library.scan.scanned"
      @play="(track, list) => emit('play', track, list)"
      @favorite="emit('favorite', $event)"
      @enqueue="(track, next) => emit('enqueue', track, next)"
      @notify="emit('notify', $event)"
      @navigate="emit('navigate', $event)"
      local
      :directory-count="isAndroidOnline ? Number(Boolean(androidMusicDirectory)) : library.directories.length"
      @scan="scan"
    >
      <template #sort>
        <el-button v-if="!isAndroidOnline || !androidMusicDirectory || androidMusicDirectory.type === 'local'"
          @click="organizerOpen = true">整理</el-button>
        <el-select v-model="sort" aria-label="本地音乐排序" class="library-sort">
          <el-option label="默认顺序" value="default" />
          <el-option label="添加时间 · 最新优先" value="added-desc" />
          <el-option label="添加时间 · 最早优先" value="added-asc" />
          <el-option label="文件修改时间 · 最新优先" value="modified-desc" />
        </el-select>
      </template>
    </CollectionView>
  </PageLayout>
</template>

<style scoped lang="scss">
.library-page {
  flex: 1;
  min-width: 0;
  min-height: 0;
}
.library-sort {
  flex: 0 1 210px;
  width: 210px;
  min-width: 110px;
}
.library-sort :deep(.el-select__wrapper) {
  box-sizing: border-box;
  height: 32px;
  min-height: 32px;
  padding-block: 0;
}
.library-page :deep(.song-toolbar-search .search-input) {
  box-sizing: border-box;
  height: 32px;
}
.library-page :deep(.song-toolbar) {
  flex-flow: row nowrap;
  align-items: center;
}
.library-page :deep(.song-toolbar > .song-batch-toolbar) {
  flex-wrap: nowrap;
}
.library-page :deep(.song-toolbar-search) {
  flex: 0 1 280px;
  min-width: 120px;
  margin-inline-start: auto;
}
@media (max-width: 700px) {
  .library-page :deep(.song-toolbar) {
    flex-wrap: wrap;
  }
  .library-page :deep(.song-toolbar-search) {
    flex: 1 0 100%;
  }
}
</style>
