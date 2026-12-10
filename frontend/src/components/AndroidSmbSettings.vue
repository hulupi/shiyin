<script setup lang="ts">
import { ref } from "vue";
import { navigate } from "../services/router";
import {
  androidMusicDirectory, androidMusicFailures, androidMusicScanning, androidMusicTracks,
  androidSmb, scanAndroidMusic,
} from "../android/smb";

const type = ref<"local" | "smb">(androidMusicDirectory.value?.type ?? "local");
const host = ref("");
const user = ref("");
const password = ref("");
const folders = ref<{ uri: string; name: string }[]>([]);
const children = ref<{ uri: string; name: string }[]>([]);
const busy = ref(false);
const error = ref("");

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
    const result = await androidSmb.openShare({ host: host.value, user: user.value, password: password.value });
    folders.value = [{ uri: result.root, name: host.value.trim() }];
    children.value = result.entries;
    password.value = "";
  });
}

function browse(next: typeof folders.value) {
  return run(async () => {
    const folder = next.at(-1);
    if (!folder) return;
    children.value = (await androidSmb.browse({ uri: folder.uri })).entries;
    folders.value = next;
  });
}

function chooseLocal() {
  return run(async () => {
    const { uri } = await androidSmb.chooseLocal();
    if (uri && await scanAndroidMusic({ uri, name: decodeURIComponent(uri.split("/").at(-1) || "手机目录"), type: "local" })) {
      navigate("本地音乐");
    }
  });
}

function chooseSmb() {
  return run(async () => {
    const folder = folders.value.at(-1);
    if (folder && folders.value.length > 1 && await scanAndroidMusic({ ...folder, type: "smb" })) {
      navigate("本地音乐");
    }
  });
}
</script>

<template>
  <div class="music-directory">
    <el-radio-group v-model="type" aria-label="音乐存储类型" :disabled="busy || androidMusicScanning">
      <el-radio value="local">手机目录</el-radio>
      <el-radio value="smb">SMB 共享</el-radio>
    </el-radio-group>
    <el-button v-if="type === 'local'" :loading="busy" @click="chooseLocal">选择手机目录</el-button>
    <template v-else>
      <form class="smb-form" @submit.prevent="connect">
        <label>NAS 地址 <el-input v-model="host" placeholder="例如 192.168.1.118" autocomplete="off" /></label>
        <label>用户名 <el-input v-model="user" autocomplete="username" /></label>
        <label>密码 <el-input v-model="password" type="password" show-password autocomplete="off" /></label>
        <el-button native-type="submit" :loading="busy && !androidMusicScanning" :disabled="!host.trim() || !user.trim()">连接 SMB</el-button>
      </form>
      <div v-if="folders.length" class="smb-folders">
        <strong>{{ folders.map(folder => folder.name).join(" / ") }}</strong>
        <div v-if="folders.length > 1" class="smb-actions">
          <el-button :disabled="busy" @click="browse(folders.slice(0, -1))">上一级</el-button>
          <el-button type="primary" :loading="androidMusicScanning" :disabled="busy" @click="chooseSmb">使用此目录</el-button>
        </div>
        <p v-if="!children.length">{{ folders.length === 1 ? "没有可用的共享目录" : "没有子文件夹" }}</p>
        <el-button v-for="folder in children" :key="folder.uri" text :disabled="busy" @click="browse([...folders, folder])">
          {{ folder.name }}
        </el-button>
      </div>
    </template>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="androidMusicScanning" role="status">正在扫描音乐目录…</p>
    <p v-else-if="androidMusicDirectory">
      当前目录 {{ androidMusicDirectory.name }} · {{ androidMusicTracks.length }} 首
      <span v-if="androidMusicFailures"> · {{ androidMusicFailures }} 个子目录无法读取</span>
    </p>
  </div>
</template>

<style scoped>
.music-directory, .smb-form, .smb-folders {
  display: grid;
  gap: 12px;
  min-width: 0;
}
.smb-form label {
  display: grid;
  gap: 5px;
}
.smb-folders strong {
  overflow-wrap: anywhere;
}
.smb-folders > .el-button {
  justify-content: flex-start;
  margin: 0;
  white-space: normal;
  text-align: left;
  overflow-wrap: anywhere;
}
</style>
