<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from "vue";
import { ElMessage, ElMessageBox } from "element-plus";
import { requestApi } from "../services/api";
import { library, refreshLibrary } from "../stores/library";

interface DuplicateTrack {
  id: string;
  directoryId: string;
  title: string;
  artist: string;
  album: string;
  duration: number;
  format: string;
  size: number;
  path: string;
}
interface Overview {
  total: number;
  missingCover: number;
  missingLyrics: number;
  unreadableTags: { id: string; title: string; path: string; hasCoverSidecar: boolean; hasLyricSidecar: boolean }[];
  duplicates: DuplicateTrack[][];
}
interface OrganizerStatus {
  running: boolean;
  completed: number;
  checked: number;
  updated: number;
  incomplete: number;
  errors: string[];
  changes: { id: string; title: string; path: string; actions: string[] }[];
}

const open = defineModel<boolean>({ required: true });
const overview = ref<Overview>();
const status = ref<OrganizerStatus>();
const loading = ref(false);
const starting = ref(false);
const deleting = ref("");
const error = ref("");
const busy = computed(() => starting.value || !!status.value?.running || library.value.scan.running);
let timer: ReturnType<typeof setTimeout> | undefined;
let disposed = false;

function schedulePoll() {
  clearTimeout(timer);
  if (!disposed && (open.value || status.value?.running)) {
    timer = setTimeout(() => void refresh(), status.value?.running ? 1500 : 5000);
  }
}

async function refresh() {
  try {
    const previous = status.value;
    const next: OrganizerStatus = await requestApi("/library/organizer");
    status.value = next;
    if (previous && previous.completed !== next.completed) void refreshLibrary();
    if (open.value) overview.value = await requestApi("/library/organizer/overview");
    error.value = "";
  } catch (reason) {
    error.value = (reason as Error).message;
  } finally {
    schedulePoll();
  }
}

watch(open, async (visible) => {
  if (!visible) return;
  loading.value = !overview.value;
  await refresh();
  loading.value = false;
});

onUnmounted(() => {
  disposed = true;
  clearTimeout(timer);
});

async function organize() {
  starting.value = true;
  try {
    status.value = await requestApi("/library/organizer", { method: "POST" });
    schedulePoll();
  } catch (reason) {
    ElMessage.error((reason as Error).message);
  } finally {
    starting.value = false;
  }
}

async function remove(track: DuplicateTrack) {
  deleting.value = track.id;
  const remote = track.directoryId === "desktop-webdav";
  try {
    await ElMessageBox.confirm(
      remote
        ? "将永久删除 WebDAV 上的此音频，保留同名歌词和封面。请确认保留组内的其他版本。"
        : "将永久删除此音频及其独有的关联文件。请确认保留组内的其他版本。",
      "删除 " + track.path,
      { confirmButtonText: "删除文件", cancelButtonText: "取消", type: "warning" },
    );
    window.dispatchEvent(new CustomEvent("track-file-deleting", { detail: track.id }));
    const id = encodeURIComponent(track.id);
    const result = await requestApi(remote ? "/library/organizer/duplicates/" + id : "/tracks/" + id + "/file", { method: "DELETE" });
    window.dispatchEvent(new CustomEvent("track-file-deleted", { detail: track.id }));
    if (result.warnings?.length) ElMessage.warning(result.warnings.join("、"));
    else ElMessage.success("已删除文件");
    await Promise.all([refresh(), refreshLibrary()]);
  } catch (reason) {
    if (reason instanceof Error) ElMessage.error(reason.message);
  } finally {
    deleting.value = "";
  }
}

function duration(seconds: number) {
  const rounded = Math.round(seconds);
  return Math.floor(rounded / 60) + ":" + String(rounded % 60).padStart(2, "0");
}
</script>

<template>
  <el-dialog v-model="open" title="本地音乐整理" width="min(820px, 94vw)">
    <div v-loading="loading" class="organizer">
      <el-alert v-if="error" :title="error" type="error" :closable="false" />

      <dl v-if="overview" class="statistics">
        <div><dt>音乐文件</dt><dd>{{ overview.total }}</dd></div>
        <div><dt>确认缺封面</dt><dd>{{ overview.missingCover }}</dd></div>
        <div><dt>确认缺歌词</dt><dd>{{ overview.missingLyrics }}</dd></div>
        <div><dt>疑似重复组</dt><dd>{{ overview.duplicates.length }}</dd></div>
      </dl>

      <details v-if="overview?.unreadableTags?.length" class="results">
        <summary>标签读取不完整 · {{ overview.unreadableTags.length }} 首</summary>
        <p>标签读取不完整的项目，按已确认的内容计入统计。可在这里查看检查到的同名文件。</p>
        <ul>
          <li v-for="track in overview.unreadableTags" :key="track.id">
            <strong>{{ track.title }}</strong>
            · {{ track.hasCoverSidecar ? '有同名封面' : '无同名封面' }}
            · {{ track.hasLyricSidecar ? '有同名歌词' : '无同名歌词' }}
            <small>{{ track.path }}</small>
          </li>
        </ul>
      </details>

      <section class="task">
        <div>
          <h3>整理任务</h3>
          <p v-if="status?.running">正在整理 · 已处理 {{ status.checked }} 首</p>
          <p v-else-if="status?.completed">已处理 {{ status.checked }} 首 · 更新 {{ status.updated }} 首 · 未完成 {{ status.incomplete }} 首</p>
        </div>
        <el-button type="primary" :loading="starting || !!status?.running"
          :disabled="busy || !!deleting || !overview" @click="organize">开始整理</el-button>
      </section>

      <section v-if="status?.completed || status?.changes?.length || status?.errors.length" class="results">
        <h3>整理明细</h3>
        <p v-if="!status.changes?.length && !status.errors.length">本次没有文件更新</p>
        <ul v-if="status.changes?.length">
          <li v-for="change in status.changes" :key="change.id">
            <strong>{{ change.title }}</strong> · {{ change.actions.join('、') }}
            <small>{{ change.path }}</small>
          </li>
        </ul>
        <ul v-if="status.errors.length">
          <li v-for="(message, index) in status.errors" :key="index">{{ message }}</li>
        </ul>
      </section>

      <section v-if="overview" class="results">
        <h3>疑似重复歌曲</h3>
        <p v-if="overview.duplicates.length">按歌名归组，可能包含不同歌手或版本。</p>
        <p v-else>当前音乐库未发现疑似重复歌曲。</p>
        <article v-for="group in overview.duplicates" :key="group[0].id" class="duplicate-group">
          <h4>{{ group[0].title }} · {{ group.length }} 个文件</h4>
          <ul>
            <li v-for="track in group" :key="track.id" class="duplicate-track">
              <div>
                <div class="file-path">{{ track.path }}</div>
                <small>{{ track.artist }} · {{ track.album }} · {{ track.format }} · {{ track.duration > 0 ? duration(track.duration) : '时长未知' }} · {{ (track.size / 1048576).toFixed(1) }} MB</small>
              </div>
              <el-button type="danger" plain size="small" :loading="deleting === track.id"
                :disabled="busy || !!deleting" @click="remove(track)">删除</el-button>
            </li>
          </ul>
        </article>
      </section>
    </div>
  </el-dialog>
</template>

<style scoped>
.organizer { display: grid; gap: 16px; max-height: 70vh; overflow: auto; padding: 2px; }
.statistics { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; margin: 0; }
.statistics > div, .task, .results { border: 1px solid var(--el-border-color); border-radius: 10px; padding: 12px; }
.statistics dt, small, p { color: var(--el-text-color-secondary); }
.statistics dd { margin: 3px 0 0; font-size: 25px; font-weight: 650; }
.task, .duplicate-track { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
h3, h4, p { margin: 0; }
p, small { margin-top: 4px; }
ul { list-style: none; padding: 0; margin: 8px 0 0; }
li { padding: 8px 0; overflow-wrap: anywhere; }
li + li { border-top: 1px solid var(--el-border-color-lighter); }
small { display: block; }
.duplicate-group { margin-top: 12px; padding: 10px; background: var(--el-fill-color-light); border-radius: 8px; }
.duplicate-track > div { min-width: 0; }
.file-path { overflow-wrap: anywhere; }
@media (max-width: 500px) {
  .statistics { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
