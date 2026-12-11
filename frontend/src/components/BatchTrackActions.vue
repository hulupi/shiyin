<script setup lang="ts">
import PlaylistDialog from "./PlaylistDialog.vue";
import { isAndroidOnline } from "../services/platform";
import { downloadAndroidTrack } from "../android/download";
import { androidMusicDirectory, canDeleteAndroidTrack, deleteAndroidMusicTrack } from "../android/smb";
import { ref } from "vue";
import { ElMessage } from "element-plus";
import type { Track } from "../../../backend/src/contracts";
import { requestApi as api } from "../services/api";
import { reportError } from "../services/feedback";
import { confirmAction } from "../services/dialog";
import { isSongFavorite, library, refreshLibrary } from "../stores/library";

const props = defineProps<{tracks: Track[]; local?: boolean; removeFavorites?: boolean; wholeAlbum?: boolean; removeFromPlaylist?: (ids: string[]) => Promise<boolean>}>();
const emit = defineEmits<{done: []}>();
const busy = ref(false), choosing = ref(false), playlistId = ref("");
const playlists = ref<{id:string;name:string}[]>([]);
async function run(work:()=>Promise<void>){
  if(busy.value || !props.tracks.length)return;
  busy.value=true;
  try { await work(); } catch(error){reportError(error);}
  finally {busy.value=false;}
}
const ids = () => props.tracks.map(track=>track.id);
const downloadableTracks = () => isAndroidOnline ? props.tracks.filter(track => track.online) : props.tracks;
async function batches(send:(trackIds:string[])=>Promise<any>, trackIds=ids()){
  const results=[];
  for(let index=0;index<trackIds.length;index+=200)results.push(await send(trackIds.slice(index,index+200)));
  return results;
}
const post=(url:string,trackIds:string[])=>api(url,{method:"POST",body:JSON.stringify({trackIds})});
function download(){
  return run(async()=>{
    if (isAndroidOnline) {
      const tracks = [...new Map(downloadableTracks().map(track => [track.id, track])).values()];
      const directory = androidMusicDirectory.value;
      if (!directory) throw new Error("请先在音乐存储目录中选择扫描文件夹");
      const hasWebDav = tracks.some(track => track.directoryId === "desktop-webdav");
    if (!tracks.length || !(await confirmAction(`将下载 ${tracks.length} 首歌曲到当前扫描目录「${directory.name}」。`, "确认批量下载"))) return;
      let saved = 0;
      let cancelled = 0;
      let skipped = 0;
      let firstWarning = "";
      await Promise.all(tracks.map(async track => {
        try {
          const result = await downloadAndroidTrack(track);
          if (result.saved) saved++;
          if (result.cancelled) cancelled++;
          if (result.skipped) skipped++;
          else if (result.warning) firstWarning ||= result.warning;
        } catch (error) {
          firstWarning ||= error instanceof Error ? error.message : String(error);
        }
      }));
      const failed = tracks.length - saved - cancelled - skipped;
      ElMessage({
        type: failed || firstWarning ? "warning" : "success",
        message: `已保存 ${saved} 首，跳过 ${skipped} 首，失败 ${failed} 首` + (cancelled ? `，已取消 ${cancelled} 首` : "") + (firstWarning ? "：" + firstWarning : ""),
      });
      emit("done");
      return;
    }
    if(!(await confirmAction("将按下载设置加入队列，跳过已有或正在下载的歌曲。","确认批量下载")))return;
    const results=await batches(chunk=>post("/downloads/batch",chunk));
    const sum=(key:string)=>results.reduce((total,item)=>total+item[key],0);
    const failure=results.find(item=>item.firstError)?.firstError;
    ElMessage({type:failure?"warning":"success",message:"已入队 "+sum("queued")+" 首，跳过 "+sum("skipped")+" 首，失败 "+sum("failed")+" 首"+(failure?"："+failure:"")});
    emit("done");
  });
}
function choose(){
  return run(async()=>{
    playlists.value=await api("/playlists");
    if(!playlists.value.length){ElMessage.info("请先在「我的歌单」新建歌单");return;}
    playlistId.value=playlists.value[0].id;
    choosing.value=true;
  });
}
function add(){
  return run(async()=>{
    await batches(chunk=>post("/playlists/"+encodeURIComponent(playlistId.value)+"/tracks",chunk));
    choosing.value=false;
    ElMessage.success("已加入歌单");
    emit("done");
  });
}
function removePlaylistTracks() {
  return run(async () => {
    if (await props.removeFromPlaylist?.(ids())) emit("done");
  });
}
const deletableTracks = () => props.tracks.filter(track =>
  !track.online && (!isAndroidOnline || canDeleteAndroidTrack(track)),
);

function deleteFiles() {
  return run(async () => {
    const tracks = deletableTracks();
    const hasWebDav = tracks.some(track => track.directoryId === "desktop-webdav");
    if (!tracks.length || !(await confirmAction(
      `永久删除选中的 ${tracks.length} 首歌曲文件？` + (isAndroidOnline ? "同名歌词和封面会保留。" : hasWebDav
        ? "WebDAV 同名歌词和封面会保留，本机专属歌词和封面会一并删除。"
        : "专属歌词和封面会一并删除。"),
      "批量删除",
    ))) return;
    let deleted = 0;
    let warning = "";
    for (const track of tracks) {
      window.dispatchEvent(new CustomEvent("track-file-deleting", { detail: track.id }));
      try {
        const result = isAndroidOnline ? await deleteAndroidMusicTrack(track)
          : await api("/tracks/" + encodeURIComponent(track.id) + "/file", { method: "DELETE" });
        window.dispatchEvent(new CustomEvent("track-file-deleted", { detail: track.id }));
        deleted++;
        warning ||= result.warnings?.[0] || "";
      } catch (error) {
        warning ||= (error as Error).message;
      }
    }
    await refreshLibrary();
    ElMessage({
      type: warning ? "warning" : "success",
      message: `已删除 ${deleted} 首，失败 ${tracks.length - deleted} 首` + (warning ? "：" + warning : ""),
    });
    if (deleted === tracks.length) emit("done");
  });
}

function favoriteTracks() {
  return run(async () => {
    let added = 0;
    let skipped = 0;
    let failure = "";
    for (const track of props.tracks) {
      if (isSongFavorite(track)) {
        skipped++;
        continue;
      }
      try {
        library.value.favorites = await api("/favorites/" + encodeURIComponent(track.id) + "?add=1", { method: "POST" });
        added++;
      } catch (error) {
        failure ||= (error as Error).message;
      }
    }
    ElMessage({
      type: failure ? "warning" : "success",
      message: `已收藏 ${added} 首，已收藏跳过 ${skipped} 首` + (failure ? "：" + failure : ""),
    });
    if (!failure) emit("done");
  });
}
function remove(){
  return run(async()=>{
    if(!(await confirmAction("确定移除选中的收藏？本地文件会保留。","批量取消收藏")))return;
    await batches(async chunk=>{library.value.favorites=await post("/favorites/remove-batch",chunk);});
    ElMessage.success("已移除选中的收藏");
    emit("done");
  });
}
</script>

<template>
  <div class="batch-track-actions">
    <el-button v-if="local && deletableTracks().length" type="danger" plain :disabled="busy" @click="deleteFiles">删除</el-button>
    <el-button v-if="local" :disabled="busy || !tracks.length" @click="favoriteTracks">收藏</el-button>
    <el-button v-if="!local && downloadableTracks().length" :disabled="busy" @click="download">{{ wholeAlbum ? "下载专辑" : "批量下载" }}</el-button>
    <el-button v-if="removeFromPlaylist" :disabled="busy || !tracks.length" @click="removePlaylistTracks">从歌单移除</el-button>
    <el-button v-else-if="!wholeAlbum" :disabled="busy || !tracks.length" @click="choose">加入歌单</el-button>
    <el-button v-if="removeFavorites" :disabled="busy || !tracks.length" @click="remove">取消收藏</el-button>
    <PlaylistDialog v-model="choosing" title="加入歌单" width="min(420px, 92vw)" append-to-body>
      <el-select v-model="playlistId" aria-label="选择歌单">
        <el-option v-for="item in playlists" :key="item.id" :label="item.name" :value="item.id" />
      </el-select>
      <template #footer>
        <div class="batch-dialog-footer">
          <el-button @click="choosing = false">取消</el-button>
          <el-button type="primary" :loading="busy" :disabled="!playlistId" @click="add">加入</el-button>
        </div>
      </template>
    </PlaylistDialog>
  </div>
</template>

<style scoped>
.batch-track-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.batch-track-actions > .el-button { margin: 0; }
.batch-dialog-footer { display: flex; justify-content: flex-end; gap: 8px; }
.batch-dialog-footer > .el-button { margin: 0; }
</style>
