<script setup lang="ts">
import { onMounted, ref, watch } from "vue";
import { ElMessage } from "element-plus";
import { requestApi } from "../services/api";
import { isAndroidOnline } from "../services/platform";
import { androidOrganizerSettings, saveAndroidOrganizerSettings, type AndroidOrganizerSettings } from "../android/smb";

const settings = ref<AndroidOrganizerSettings>({
  online: true, naming: "keep", sidecars: true, embed: false, automatic: false, interval: 30,
});
let saved = { ...settings.value };
const ready = ref(false);
const saving = ref(false);

onMounted(async () => {
  if (isAndroidOnline) {
    settings.value = saved = { ...androidOrganizerSettings.value };
    ready.value = true;
    return;
  }
  try {
    saved = await requestApi("/library/organizer/settings");
    settings.value = { ...saved };
    ready.value = true;
  } catch (error) {
    ElMessage.error((error as Error).message);
  }
});

watch(androidOrganizerSettings, updated => {
  if (isAndroidOnline) settings.value = saved = { ...updated };
});

async function saveSettings() {
  if (!ready.value || saving.value) return;
  saving.value = true;
  try {
    saved = isAndroidOnline ? saveAndroidOrganizerSettings(settings.value) : await requestApi("/library/organizer/settings", {
      method: "PUT", body: JSON.stringify(settings.value),
    });
  } catch (error) {
    ElMessage.error((error as Error).message);
  } finally {
    settings.value = { ...saved };
    saving.value = false;
  }
}
</script>

<template>
  <el-form :disabled="!ready || saving" @submit.prevent>
    <section class="settings-card">
      <div class="setting-row">
        <div>
          <strong>在线刮削歌词与封面</strong>
          <p>从网易云、QQ 音乐、酷我、酷狗和咪咕匹配，可从不同平台补全歌词和封面。</p>
        </div>
        <el-switch v-model="settings.online" aria-label="在线刮削歌词与封面" @change="saveSettings" />
      </div>
      <div class="setting-row">
        <strong>文件命名规则</strong>
        <el-select v-model="settings.naming" aria-label="文件命名规则" @change="saveSettings">
          <el-option label="原文件名" value="keep" />
          <el-option label="歌名 - 歌手" value="title" />
          <el-option label="歌手 - 歌名" value="artist" />
        </el-select>
      </div>
      <div class="setting-row">
        <div>
          <strong>保存 LRC 歌词或封面</strong>
          <p>歌词或封面未写入音频时，保存同名 LRC 或封面文件。</p>
        </div>
        <el-switch v-model="settings.sidecars" aria-label="保存 LRC 歌词或封面" @change="saveSettings" />
      </div>
      <div class="setting-row">
        <div>
          <strong>内嵌歌词和封面</strong>
          <p>将歌词和封面写入 MP3 或 FLAC 文件。</p>
        </div>
        <el-switch v-model="settings.embed" aria-label="内嵌歌词和封面" @change="saveSettings" />
      </div>
      <div class="setting-row">
        <div>
          <strong>自动整理</strong>
          <p v-if="isAndroidOnline">应用在前台时，自动扫描手机本地目录并整理新增或变化的文件。</p>
          <p v-else>音乐目录中的文件新增或变化时，自动入库并补全歌词和封面。</p>
        </div>
        <el-switch v-model="settings.automatic" aria-label="自动整理" @change="saveSettings" />
      </div>
      <div class="setting-row">
        <div>
          <strong>监听间隔（秒）</strong>
          <p>轮询目录发现新文件的间隔，最小 5 秒。</p>
        </div>
        <el-input-number v-model="settings.interval" :min="5" :max="86400" :precision="0"
          :value-on-clear="30" aria-label="监听间隔（秒）" @change="saveSettings" />
      </div>
    </section>
  </el-form>
</template>
