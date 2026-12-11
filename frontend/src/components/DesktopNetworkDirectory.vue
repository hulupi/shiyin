<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { requestApi as api } from "../services/api";
import { reportError } from "../services/feedback";
import { library, refreshLibrary } from "../stores/library";

const props = defineProps<{ protocol: "smb" | "webdav"; disabled: boolean }>();
const emit = defineEmits<{ busy: [value: boolean] }>();

interface DirectorySettings {
  host?: string;
  url?: string;
  username: string;
  directory: string;
  hasPassword: boolean;
}

const endpoint = computed(() => props.protocol === "smb" ? "/smb-directory" : "/webdav");
const saved = ref<DirectorySettings | null>(null);
const draft = ref({ address: "", username: "", password: "", directory: "" });
const loading = ref(true);
const editing = ref(false);
const saving = ref(false);

function resetDraft() {
  const settings = saved.value;
  draft.value = {
    address: settings?.host ?? settings?.url ?? "",
    username: settings?.username ?? "",
    password: "",
    directory: settings?.directory ?? "",
  };
}

async function load() {
  saved.value = await api(endpoint.value);
  resetDraft();
  editing.value = !saved.value;
}

onMounted(async () => {
  try { await load(); }
  catch (error) { editing.value = true; reportError(error); }
  finally { loading.value = false; }
});

async function save() {
  if (saving.value || props.disabled || library.value.scan.running) return;
  saving.value = true;
  emit("busy", true);
  try {
    const { address, ...fields } = draft.value;
    const target = props.protocol === "smb" ? { host: address.trim() } : { url: address.trim() };
    await api(endpoint.value, { method: "POST", body: JSON.stringify({ ...target, ...fields }) });
    await Promise.all([load(), refreshLibrary()]);
  } catch (error) {
    reportError(error);
  } finally {
    saving.value = false;
    emit("busy", false);
  }
}
</script>

<template>
  <div>
    <div v-if="saved && !editing" class="connection-summary">
      <div>
        <div>{{ saved.host ?? saved.url }}</div>
        <small v-if="saved.directory">当前目录 {{ saved.directory }}</small>
      </div>
      <el-button :disabled="disabled || library.scan.running" @click="editing = true">编辑</el-button>
    </div>
    <el-form v-else-if="!loading" class="connection-form" label-width="52px" label-position="left"
      :disabled="disabled || saving || library.scan.running" @submit.prevent="save">
      <el-form-item label="地址">
        <el-input v-model="draft.address" :placeholder="protocol === 'smb' ? 'nas.example.com' : 'https://nas.example.com/webdav/'" />
      </el-form-item>
      <el-form-item label="账号">
        <el-input v-model="draft.username" autocomplete="username" />
      </el-form-item>
      <el-form-item label="密码">
        <el-input v-model="draft.password" type="password" show-password autocomplete="current-password"
          :placeholder="saved?.hasPassword ? '已保存，留空继续使用' : ''" />
      </el-form-item>
      <el-form-item label="目录">
        <el-input v-model="draft.directory" placeholder="/music" />
      </el-form-item>
      <el-form-item class="connection-buttons">
        <el-button v-if="saved" @click="resetDraft(); editing = false">取消</el-button>
        <el-button type="primary" native-type="submit" :loading="saving"
          :disabled="!draft.address.trim() || (protocol === 'smb' && !draft.directory.trim())">保存并扫描</el-button>
      </el-form-item>
    </el-form>
  </div>
</template>

<style scoped>
.connection-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  overflow-wrap: anywhere;
}
.connection-summary small { color: var(--day-muted); }
.connection-form :deep(.el-form-item__content) { gap: 8px; }
.connection-buttons .el-button {
  flex: 1;
  margin: 0;
}
</style>
