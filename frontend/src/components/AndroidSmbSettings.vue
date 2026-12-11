<script setup lang="ts">
import { computed, ref, watch } from "vue";
import {
  androidMusicDirectory, androidMusicFailures, androidMusicScanned, androidMusicScanning, androidMusicTracks, androidMusicScanTime,
  androidSmbTagProgress, androidWebDavTagProgress, androidMusicType, androidSmbDirectory, androidSmb, scanAndroidMusic,
  androidWebDav, scanAndroidWebDav, type MusicDirectory,
} from "../android/smb";

const type = androidMusicType;
const tagProgress = computed(() => type.value === "webdav" ? androidWebDavTagProgress.value
  : type.value === "smb" ? androidSmbTagProgress.value : undefined);
const host = ref("");
const user = ref("");
const password = ref("");
const directory = ref("");
const localDraft = ref<MusicDirectory>();
const busy = ref(false);
const error = ref("");
const connection = ref<{ uri: string; name: string; user: string; password: string }>();
const editing = ref(false);
const webDavDraft = ref({ address: "", user: "", password: "", directory: "" });
const savedWebDav = ref<typeof webDavDraft.value>();
const webDavEditing = ref(false);
const webDavReady = ref(false);

watch(type, selected => {
  error.value = "";
  if (selected !== "webdav" || webDavReady.value) return;
  void androidWebDav.settings().then(saved => {
    webDavDraft.value = { address: "", user: "", directory: "", ...saved, password: "" };
    if (saved.address) savedWebDav.value = { ...webDavDraft.value };
    webDavEditing.value = !saved.address;
    webDavReady.value = true;
  }).catch(() => {
    error.value = "无法读取 WebDAV 设置";
  });
}, { immediate: true, flush: "post" });

const draftReady = ref(false);
void androidSmb.loadDraft().then(draft => {
  host.value = draft.host ?? "";
  user.value = draft.user ?? "";
  password.value = draft.password ?? "";
  if (draft.root && draft.host) {
    connection.value = { uri: draft.root, name: draft.host, user: user.value, password: password.value };
    const saved = androidSmbDirectory.value;
    if (saved?.uri.startsWith(draft.root + "/")) {
      directory.value = "/" + saved.uri.slice(draft.root.length + 1).split("/").map(decodeURIComponent).join("/");
    }
    editing.value = !directory.value;
  }
  draftReady.value = true;
}).catch(() => {
  error.value = "无法读取 NAS 登录信息";
  draftReady.value = true;
});

function editConnection() {
  const saved = connection.value;
  if (!saved) return;
  host.value = saved.name;
  user.value = saved.user;
  password.value = saved.password;
  error.value = "";
  editing.value = true;
}

async function run(action: () => Promise<void>) {
  if (busy.value || androidMusicScanning.value) return;
  busy.value = true;
  error.value = "";
  try {
    await action();
  } catch (reason) {
    error.value = reason instanceof Error ? reason.message : "无法读取音乐目录";
  } finally {
    busy.value = false;
  }
}

function connect() {
  return run(async () => {
    const parts = directory.value.trim().split("/").filter(Boolean);
    if (!parts.length || parts.some(part => part === "." || part === ".." || part.includes("\\"))) {
      throw new Error("请输入 SMB 目录，例如 /music");
    }
    const result = await androidSmb.openShare({
      host: host.value, user: user.value, password: password.value, directory: parts.join("/"),
    });
    const uri = result.root + "/" + parts.map(encodeURIComponent).join("/");
    if (await scanAndroidMusic({ uri, name: parts.join("/"), type: "smb" })) {
      connection.value = { uri: result.root, name: host.value.trim(), user: user.value.trim(), password: password.value };
      editing.value = false;
    }
  });
}

function chooseLocal() {
  return run(async () => {
    const { uri } = await androidSmb.chooseLocal();
    if (uri) localDraft.value = { uri, name: decodeURIComponent(uri.split("/").at(-1) || "手机目录"), type: "local" };
  });
}

function scanCurrent() {
  return run(async () => {
    const draft = type.value === "local" ? localDraft.value : undefined;
    if (await scanAndroidMusic(draft ?? androidMusicDirectory.value) && draft) {
      localDraft.value = undefined;
    }
  });
}

function saveWebDavDirectory() {
  return run(async () => {
    if (await scanAndroidWebDav(webDavDraft.value)) {
      webDavDraft.value.password = "";
      savedWebDav.value = { ...webDavDraft.value };
      webDavEditing.value = false;
    }
  });
}

function cancelWebDavEdit() {
  if (!savedWebDav.value) return;
  webDavDraft.value = { ...savedWebDav.value };
  webDavEditing.value = false;
  error.value = "";
}
</script>

<template>
  <div class="music-directory">
    <el-radio-group v-model="type" aria-label="音乐存储类型" :disabled="busy || androidMusicScanning">
      <el-radio value="local">本地</el-radio>
      <el-radio value="smb">SMB</el-radio>
      <el-radio value="webdav">WebDAV</el-radio>
    </el-radio-group>
    <template v-if="type === 'smb'">
      <div v-if="connection && !editing" class="directory-row">
        <span>{{ connection.name }}</span>
        <el-button :disabled="busy || androidMusicScanning" @click="editConnection">编辑</el-button>
      </div>
      <form v-else-if="draftReady" class="smb-form" @submit.prevent="connect">
        <label>地址<el-input v-model="host" clearable :disabled="busy || !draftReady" placeholder="例如 192.168.1.118" autocomplete="url" /></label>
        <label>账号<el-input v-model="user" clearable :disabled="busy || !draftReady" placeholder="NAS 登录账号" autocomplete="username" /></label>
        <label>密码<el-input v-model="password" clearable :disabled="busy || !draftReady" type="password" show-password placeholder="NAS 登录密码" autocomplete="current-password" /></label>
        <label>目录<el-input v-model="directory" :disabled="busy" placeholder="/music" /></label>
        <div class="smb-form-actions">
          <el-button v-if="connection" :disabled="busy" @click="editing = false; error = ''">取消</el-button>
          <el-button type="primary" native-type="submit" :loading="busy && !androidMusicScanning" :disabled="androidMusicScanning || !host.trim() || !user.trim() || !directory.trim()">保存并扫描</el-button>
        </div>
      </form>
    </template>
    <template v-if="type === 'webdav' && webDavReady">
      <form v-if="webDavEditing" class="smb-form" @submit.prevent="saveWebDavDirectory">
        <label>地址<el-input v-model="webDavDraft.address" placeholder="支持 http:// 或 https://" :disabled="busy" /></label>
        <label>账号<el-input v-model="webDavDraft.user" :disabled="busy" autocomplete="username" /></label>
        <label>密码<el-input v-model="webDavDraft.password" type="password" show-password :disabled="busy" autocomplete="current-password" /></label>
        <label>目录<el-input v-model="webDavDraft.directory" placeholder="/music" :disabled="busy" /></label>
        <div class="smb-form-actions">
          <el-button v-if="savedWebDav" :disabled="busy" @click="cancelWebDavEdit">取消</el-button>
          <el-button type="primary" native-type="submit" :loading="busy" :disabled="!webDavDraft.address.trim()">保存并扫描</el-button>
        </div>
      </form>
      <div v-else class="directory-row">
        <span>{{ webDavDraft.address }}</span>
        <el-button :disabled="busy || androidMusicScanning" @click="webDavEditing = true">编辑</el-button>
      </div>
    </template>
    <div v-if="type === 'local' || (type === 'smb' && connection) || androidMusicDirectory" class="directory-row">
      <span>
        {{ type === 'local' && localDraft ? localDraft.name : androidMusicDirectory ? '当前目录 ' + androidMusicDirectory.name + ' · ' + androidMusicTracks.length + ' 首' : '尚未选择目录' }}
        <small v-if="androidMusicFailures"> · {{ androidMusicFailures }} 个子目录无法读取</small>
      </span>
      <div class="smb-actions">
        <el-button v-if="type === 'local'" :disabled="busy || androidMusicScanning" @click="chooseLocal">选择文件夹</el-button>
        <el-button v-if="(type === 'local' && localDraft) || (androidMusicDirectory && !(type === 'smb' && editing) && !(type === 'webdav' && webDavEditing))"
          :loading="androidMusicScanning" :disabled="busy" @click="scanCurrent">扫描</el-button>
      </div>
    </div>
    <small v-if="androidMusicScanTime && !androidMusicScanning" class="scan-progress">
      最近扫描时间 {{ new Date(androidMusicScanTime).toLocaleString() }}
    </small>
    <p v-if="error" role="alert">{{ error }}</p>
    <div v-if="androidMusicScanning" class="scan-progress" role="status" aria-live="polite">
      <el-progress :percentage="100" :indeterminate="true" :show-text="false" />
      <span>正在扫描音乐目录，已发现 {{ androidMusicScanned }} 首</span>
    </div>
    <div v-else-if="tagProgress?.running" class="scan-progress" role="status">
      <el-progress :percentage="Math.floor(tagProgress.done / tagProgress.total * 100)" />
      <span>正在读取歌曲标签 · {{ tagProgress.done }} / {{ tagProgress.total }} 首</span>
    </div>
  </div>
</template>

<style scoped>
.music-directory, .smb-form {
  display: grid;
  gap: 12px;
  min-width: 0;
}
.smb-form label {
  display: grid;
  grid-template-columns: 3em minmax(0, 1fr);
  align-items: center;
  gap: 12px;
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 600;
}
.scan-progress { display: grid; gap: 8px; color: var(--text-secondary); font-size: 13px; }
.smb-form { --label-width: 39px; --field-gap: 12px; }
.smb-form label { grid-template-columns: var(--label-width) minmax(0, 1fr); column-gap: var(--field-gap); }
.smb-form-actions { display: flex; gap: 8px; margin-inline-start: calc(var(--label-width) + var(--field-gap)); }
.smb-form-actions .el-button { flex: 1 1 0; min-width: 0; margin: 0; }
.directory-row, .smb-actions { display: flex; align-items: center; gap: 8px; }
.directory-row { justify-content: space-between; flex-wrap: wrap; overflow-wrap: anywhere; }
.smb-actions .el-button { margin-left: 0; }
</style>
