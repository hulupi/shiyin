<script setup lang="ts">
import LibraryOrganizerSettings from "../components/LibraryOrganizerSettings.vue";
import { readAndroidDownloadSettings, writeAndroidDownloadSettings } from "../android/downloadSettings";
import { isAndroidOnline, isDesktop } from "../services/platform";
defineOptions({ inheritAttrs: false });
import { computed, onMounted, ref, watch } from "vue";
import { route } from "../services/router";
import PageLayout from "../components/PageLayout.vue";
import SourceManager from "../components/SourceManager.vue";
import SourceActivity from "../components/SourceActivity.vue";
import BackupSettings from "../components/BackupSettings.vue";
import ChartSettings from "../components/ChartSettings.vue";
import AndroidSmbSettings from "../components/AndroidSmbSettings.vue";
import DesktopNetworkDirectory from "../components/DesktopNetworkDirectory.vue";
import { theme } from "../stores/theme";
import { playbackDownloadSettings, type PlaybackDownloadSettings } from "../stores/playbackDownload";
import appLogo from "../../../fpk/ICON_256.PNG?url";
import {
  library,
  preferredQuality,
  wifiQuality,
  nonWifiQuality,
  singleSourceFallback,
  refreshLibrary,
  scanLibrary,
} from "../stores/library";
import { requestApi as api } from "../services/api";
import { reportError as message, inform } from "../services/feedback";
import { confirmAction } from "../services/dialog";
import { androidPlayback, type AndroidCacheSettings } from "../android/playback";
const appVersion = __APP_VERSION__;
const sections = ([
  { id: "general", label: "常规设置" },
  { id: "sources", label: "音源管理" },
  { id: "downloads", label: "下载设置" },
  { id: "organizer", label: "整理策略" },
  { id: "cache", label: "播放缓存" },
  { id: "charts", label: "榜单设置" },
  { id: "logs", label: "日志" },
  { id: "about", label: "关于" },
] as const).filter(section => isAndroidOnline ? section.id !== "about" : section.id !== "cache");
const detail = ref<HTMLElement>();
const navigation = ref<HTMLElement>();
const indicatorCenter = ref<number>();
const activeSection = computed(() =>
  sections.find(section => section.id === route.value.query.section)?.id ?? sections[0].id,
);
const cache = ref<AndroidCacheSettings>();
const cacheBusy = ref(false);
const cacheLimits = [256, 512, 1024, 2048, 5120, 10240];
const mib = 1024 * 1024;

function cacheSize(bytes: number) {
  const units = bytes >= mib * 1024 ? mib * 1024 : mib;
  if (bytes > 0 && bytes < mib / 100) return "< 0.01 MB";
  return new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 2 }).format(bytes / units)
    + (units === mib ? " MB" : " GB");
}

async function refreshCache(options: { limitBytes?: number; clear?: boolean } = {}) {
  if (cacheBusy.value) return;
  cacheBusy.value = true;
  try {
    cache.value = await androidPlayback.cacheSettings(options);
    if (options.clear) inform("播放缓存已清除");
  } catch (error) {
    message(error);
  } finally {
    cacheBusy.value = false;
  }
}

async function clearPlaybackCache() {
  if (!cache.value?.usedBytes || cacheBusy.value) return;
  if (await confirmAction("清除后，已缓存的歌曲需要联网重新缓存，正在离线播放的歌曲也可能中断。", "清除播放缓存")) {
    await refreshCache({ clear: true });
  }
}

watch([activeSection, () => route.value.page], ([section, page]) => {
  if (isAndroidOnline && section === "cache" && page === "设置") void refreshCache();
}, { immediate: true });

function positionActiveSection() {
  const nav = navigation.value;
  const active = nav?.querySelector<HTMLElement>('[aria-current="page"]');
  if (!nav || !active || !nav.clientWidth || route.value.page !== "设置") return;

  indicatorCenter.value = active.offsetLeft + active.offsetWidth / 2;
  nav.scrollTo({ left: indicatorCenter.value - nav.clientWidth / 2 });
}

watch(activeSection, () => {
  if (route.value.page !== "设置") return;
  detail.value?.scrollTo({ top: 0 });
}, { flush: "post" });

watch([activeSection, () => route.value.page], positionActiveSection, { flush: "post" });
watch(navigation, (nav, _, onCleanup) => {
  if (!nav) return;
  positionActiveSection();
  const observer = new ResizeObserver(positionActiveSection);
  observer.observe(nav);
  nav.querySelectorAll("a").forEach(link => observer.observe(link));
  onCleanup(() => observer.disconnect());
}, { flush: "post" });

type MusicSource = "local" | "smb" | "webdav";
const musicSource = ref<MusicSource>("local");
const networkMusic = ref({ smb: false, webdav: false });
const sourceChanging = ref(false);
const networkDirectoryBusy = ref(false);
const scanTime = computed(() => library.value.scan.finishedAt
  ? new Date(library.value.scan.finishedAt).toLocaleString()
  : "");
const isSmbPath = (path: string) => path.startsWith("\\\\") || path.startsWith("//");
const savedDirectory = computed(() => library.value.directories.find(item => !networkMusic.value.smb || !isSmbPath(item.path)));
const directory = ref("");
const busy = ref(false);
async function changeMusicSource(source: MusicSource) {
  if (sourceChanging.value || source === musicSource.value) return;
  sourceChanging.value = true;
  try {
    const result = await api("/music-source", { method: "POST", body: JSON.stringify({ source }) });
    library.value.scan = result.scan;
    musicSource.value = source;
    await refreshLibrary();
  } catch (error) {
    message(error);
  } finally {
    sourceChanging.value = false;
  }
}
watch(savedDirectory, (item, previous) => {
  if (item?.id !== previous?.id || item?.path !== previous?.path) {
    directory.value = item?.path ?? "";
  }
}, { immediate: true });
async function saveDirectory() {
  const path = directory.value.trim();
  if (busy.value || library.value.scan.running || path === savedDirectory.value?.path) return;
  if (!path) {
    inform("请输入音乐目录");
    return;
  }
  const current = savedDirectory.value;
  busy.value = true;
  try {
    const saved = await api(current ? "/directories/" + current.id : "/directories", {
      method: current ? "PUT" : "POST",
      body: JSON.stringify({ path }),
    });
    directory.value = saved.path;
    await refreshLibrary();
  } catch (e) {
    message(e);
  } finally {
    busy.value = false;
  }
}
const androidQualitySettings = [
  { label: "Wi-Fi 播放音质", quality: wifiQuality },
  { label: "非 Wi-Fi 播放音质", quality: nonWifiQuality },
];

async function saveQuality() {
  try {
    await api("/sources/settings", {
      method: "PATCH",
      body: JSON.stringify({ quality: preferredQuality.value }),
    });
  } catch (e) {
    message(e);
  }
}
async function saveSourceFallback(value: string | number | boolean) {
  try {
    const settings = await api("/sources/settings", {
      method: "PATCH",
      body: JSON.stringify({ singleSource: value === true }),
    });
    singleSourceFallback.value = settings.singleSource === true;
  } catch (error) {
    message(error);
  }
}
type DownloadSettings = PlaybackDownloadSettings & {
  directory: string;
  quality: string;
  filenameFormat: "artist-title" | "title-artist";
  saveLyrics: boolean;
  embedMetadata: boolean;
  autoDownloadFavorites: boolean;
};
const downloadSettings = ref<DownloadSettings>();
let savedDownloads: DownloadSettings | undefined;
let pendingDownloadSave = Promise.resolve();
const latestDownloadChanges = new Map<keyof DownloadSettings, symbol>();

onMounted(async () => {
  if (!isAndroidOnline) {
    try {
      const result = await api("/music-source");
      musicSource.value = result.source;
      networkMusic.value = { smb: result.smb, webdav: result.webdav };
    } catch (error) {
      message(error);
    }
  }
  if (isAndroidOnline) {
    downloadSettings.value = { ...readAndroidDownloadSettings(), directory: "", autoDownloadFavorites: false,
      autoDownloadPlayback: false, playbackDownloadPercent: 90 };
    return;
  }
  try {
    const saved: DownloadSettings = await api("/downloads/settings");
    savedDownloads = saved;
    playbackDownloadSettings.value = saved;
    downloadSettings.value = { ...saved };
  } catch (e) {
    message(e);
  }
});

function saveDownloadSetting<Key extends keyof DownloadSettings>(key: Key) {
  const draft = downloadSettings.value;
  if (!draft) return;
  if (isAndroidOnline) {
    try { writeAndroidDownloadSettings(draft); }
    catch (error) { Object.assign(draft, readAndroidDownloadSettings()); message(error); }
    return;
  }
  const value = draft[key];
  const change = Symbol();
  latestDownloadChanges.set(key, change);
  pendingDownloadSave = pendingDownloadSave.then(async () => {
    if (!savedDownloads || value === savedDownloads[key]) return;
    try {
      const saved: DownloadSettings = await api("/downloads/settings", {
        method: "PATCH",
        body: JSON.stringify({ [key]: value }),
      });
      savedDownloads = saved;
      playbackDownloadSettings.value = saved;
      if (latestDownloadChanges.get(key) === change && draft[key] === value) draft[key] = saved[key];
    } catch (e) {
      if (latestDownloadChanges.get(key) === change && draft[key] === value) draft[key] = savedDownloads[key];
      message(e);
    }
  });
}
const chooseDirectory = (window as Window & {
  desktopChooseDirectory?: (defaultPath: string) => Promise<string | null>;
}).desktopChooseDirectory;
const choosingDirectory = ref(false);
const windowsDesktop = isDesktop && navigator.userAgent.includes("Windows");

async function pickDirectory(target: "music" | "download") {
  if (!chooseDirectory || choosingDirectory.value) return;
  choosingDirectory.value = true;
  try {
    const path = await chooseDirectory(target === "music" ? directory.value : downloadSettings.value?.directory ?? "");
    if (path === null) return;
    if (target === "music") {
      directory.value = path;
    } else if (downloadSettings.value) {
      updateDownloadDirectory(path);
    }
  } catch (e) {
    message(e);
  } finally {
    choosingDirectory.value = false;
  }
}

function updateDownloadDirectory(path: string) {
  if (!downloadSettings.value) return;
  downloadSettings.value.directory = path;
  saveDownloadSetting("directory");
}

const networkDirectoryExample = String.raw`例如 \\NAS\Music 或 Z:\Music`;
const musicDirectoryPlaceholder = windowsDesktop
  ? `本机或 SMB 共享目录，${networkDirectoryExample}`
  : chooseDirectory
  ? "请选择本机音乐文件夹"
  : isDesktop
  ? "输入本机音乐文件夹路径，例如 D:\\Music"
  : "输入 NAS 上的音乐文件夹路径，例如 /vol1/1000/music";

</script>
<template>
  <PageLayout
    title="设置"
    settings
  >
    <div class="settings-workspace">
      <header class="settings-header">
        <h1>设置</h1>
        <nav ref="navigation" class="settings-nav" aria-label="设置分类">
          <a
            v-for="section in sections"
            :key="section.id"
            :href="'#/settings?section=' + section.id"
            :aria-current="activeSection === section.id ? 'page' : undefined"
          >{{ section.label }}</a>
          <span
            v-if="indicatorCenter !== undefined"
            class="settings-nav-indicator"
            :style="{ transform: 'translateX(' + indicatorCenter + 'px) translateX(-50%)' }"
            aria-hidden="true"
          />
        </nav>
      </header>
      <div ref="detail" class="settings-detail" tabindex="0" role="region" aria-label="当前设置">
        <div v-show="activeSection === 'general'" class="general-settings">
          <section v-if="isAndroidOnline" class="settings-panel">
            <div class="section-heading"><h2>音乐存储目录</h2></div>
            <AndroidSmbSettings />
          </section>
          <section v-if="!isAndroidOnline" class="settings-panel">
            <div class="section-heading"><h2>音乐存储目录</h2></div>
            <el-radio-group v-if="networkMusic.webdav || networkMusic.smb" :model-value="musicSource"
              :disabled="sourceChanging || busy || networkDirectoryBusy || library.scan.running"
              aria-label="音乐存储类型" @change="changeMusicSource($event as MusicSource)">
              <el-radio value="local">本地</el-radio>
              <el-radio v-if="networkMusic.smb" value="smb">SMB</el-radio>
              <el-radio v-if="networkMusic.webdav" value="webdav">WebDAV</el-radio>
            </el-radio-group>
            <el-form
              v-if="musicSource === 'local'"
              class="directory-form"
              label-position="top"
              :disabled="busy"
              @submit.prevent="saveDirectory"
            >
              <div class="music-directory-field">
                <label for="music-directory">目录</label>
                <div class="directory-controls">
                  <el-input
                    id="music-directory"
                    v-model="directory"
                    :placeholder="musicDirectoryPlaceholder"
                    :readonly="isDesktop"
                    :clearable="!isDesktop"
                  >
                    <template v-if="chooseDirectory" #append>
                      <el-button :disabled="choosingDirectory" @click="pickDirectory('music')">选择文件夹</el-button>
                    </template>
                  </el-input>
                  <el-button
                    :disabled="library.scan.running || !directory.trim() || directory.trim() === savedDirectory?.path"
                    :loading="busy"
                    native-type="submit"
                    type="primary"
                  >保存并扫描</el-button>
                </div>
              </div>
            </el-form>
            <DesktopNetworkDirectory v-if="networkMusic.smb" v-show="musicSource === 'smb'"
              protocol="smb" :disabled="sourceChanging" @busy="networkDirectoryBusy = $event" />
            <DesktopNetworkDirectory v-if="networkMusic.webdav" v-show="musicSource === 'webdav'"
              protocol="webdav" :disabled="sourceChanging" @busy="networkDirectoryBusy = $event" />
            <div class="scan-status">
              <span
                >{{
                  library.scan.running
                    ? library.scan.metadata
                      ? `正在读取音频标签 · ${library.scan.metadata.done} / ${library.scan.metadata.total} 首`
                      : library.scan.directory
                        ? `正在读取 WebDAV 目录 ${library.scan.directory}`
                        : "正在扫描"
                    : library.scan.finishedAt
                      ? "最近扫描已结束"
                      : "等待扫描"
                }}
                <template v-if="library.scan.running || scanTime">
                  · 发现 {{ library.scan.scanned }} 首 · 失败 {{ library.scan.failed }} 项
                </template>
                <small v-if="scanTime && !library.scan.running" class="scan-time">最近扫描时间 {{ scanTime }}</small></span
              ><el-button
                class="text-button"
                :disabled="busy || sourceChanging || networkDirectoryBusy"
                @click="scanLibrary(library.scan.running)"
                text
                >{{ library.scan.running ? "取消扫描" : "重新扫描" }}</el-button
              >
            </div>
            <p v-for="error in library.scan.errors" :key="error" class="error-text">
              {{ error }}
            </p>
          </section>
          <section class="settings-panel">
            <div class="setting-row">
              <h2>外观主题</h2>
              <el-select v-model="theme" aria-label="外观主题">
                <el-option value="light" label="浅色模式" />
                <el-option value="dark" label="深色模式" />
              </el-select>
            </div>
          </section>
          <section class="settings-panel">
            <div class="section-heading"><h2>播放音质</h2></div>
            <template v-if="isAndroidOnline">
              <div v-for="setting in androidQualitySettings" :key="setting.label" class="setting-row">
                <strong>{{ setting.label }}</strong>
                <el-select v-model="setting.quality.value" :aria-label="setting.label">
                  <el-option value="128k" label="128K" />
                  <el-option value="320k" label="320K" />
                  <el-option value="flac" label="FLAC" />
                  <el-option value="flac24bit" label="Hi-Res" />
                </el-select>
              </div>
            </template>
            <div v-else class="setting-row">
              <div>
                <strong>在线播放音质</strong>
              </div>
              <el-select
                v-model="preferredQuality"
                aria-label="默认在线音质"
                @change="saveQuality"
              >
                <el-option value="128k" label="128K" />
                <el-option value="320k" label="320K" />
                <el-option value="flac" label="FLAC" />
                <el-option value="flac24bit" label="Hi-Res" />
              </el-select>
            </div>
            <div class="setting-row quality-fallback">
              <strong>单音源降级</strong>
              <el-switch
                :model-value="singleSourceFallback"
                aria-label="单音源降级"
                @change="saveSourceFallback"
              />
              <p>开启后，只在优先级最高的兼容音源内降低音质。</p>
            </div>
          </section>
          <BackupSettings v-if="!isAndroidOnline && activeSection === 'general'" />
        </div>
        <section v-if="isAndroidOnline && activeSection === 'cache'" class="settings-panel">
          <div class="setting-row">
            <div>
              <strong>缓存上限</strong>
              <p>超过上限时，优先清理最久未使用的音频。</p>
            </div>
            <el-select
              :model-value="cache?.limitBytes"
              :disabled="!cache || cacheBusy"
              aria-label="播放缓存上限"
              @change="refreshCache({ limitBytes: $event })"
            >
              <el-option v-for="size in cacheLimits" :key="size" :value="size * mib" :label="cacheSize(size * mib)" />
            </el-select>
          </div>
          <div class="setting-row">
            <div>
              <strong>已缓存容量</strong>
              <p>{{ cache ? cacheSize(cache.usedBytes) : cacheBusy ? "读取中…" : "容量暂不可用" }}</p>
            </div>
            <el-button :disabled="!cache?.usedBytes || cacheBusy" @click="clearPlaybackCache">清除缓存</el-button>
          </div>
        </section>
        <section v-show="activeSection === 'downloads'" class="settings-panel">
          <el-form
            v-if="downloadSettings"
            class="download-settings-form"
            label-position="top"
            @submit.prevent="saveDownloadSetting('directory')"
          >
            <section class="settings-card">
              <div v-if="!isAndroidOnline && musicSource === 'webdav'" class="setting-row">
                <strong>下载保存目录</strong>
                <span>当前 WebDAV 音乐存储目录</span>
              </div>
              <div v-else-if="!isAndroidOnline" class="setting-row download-directory-row">
                <label for="download-directory">下载保存目录</label>
                <div class="directory-controls">
                  <el-input
                    id="download-directory"
                    v-model="downloadSettings.directory"
                    :placeholder="windowsDesktop ? `支持 SMB 共享目录，${networkDirectoryExample}` : '留空时使用音乐库目录'"
                    @change="saveDownloadSetting('directory')"
                    :readonly="!!chooseDirectory && !windowsDesktop"
                    :clearable="!chooseDirectory"
                  >
                    <template v-if="chooseDirectory" #append>
                      <el-button :disabled="choosingDirectory" @click="pickDirectory('download')">选择文件夹</el-button>
                    </template>
                  </el-input>
                  <el-button
                    v-if="chooseDirectory && downloadSettings.directory"
                    :disabled="choosingDirectory"
                    text
                    @click="updateDownloadDirectory('')"
                  >恢复默认</el-button>
                </div>
              </div>
              <div class="setting-row">
                <strong>下载音质</strong>
                <el-select v-model="downloadSettings.quality" aria-label="下载音质" @change="saveDownloadSetting('quality')">
                  <el-option value="flac24bit" label="Hi-Res" />
                  <el-option value="flac" label="FLAC" />
                  <el-option value="320k" label="320K" />
                  <el-option value="128k" label="128K" />
                </el-select>
              </div>
              <div class="setting-row">
                <strong>下载文件命名</strong>
                <el-select v-model="downloadSettings.filenameFormat" aria-label="下载文件命名" @change="saveDownloadSetting('filenameFormat')">
                  <el-option value="artist-title" label="歌手 - 歌名" />
                  <el-option value="title-artist" label="歌名 - 歌手" />
                </el-select>
              </div>
              <div class="setting-row">
                <div>
                  <strong>保存 LRC 歌词</strong>
                  <p>歌词未写入音频时，保存同名 LRC 文件。</p>
                </div>
                <el-switch v-model="downloadSettings.saveLyrics" @change="saveDownloadSetting('saveLyrics')" aria-label="未内嵌时保存 LRC 歌词" />
              </div>
              <div class="setting-row">
                <div>
                  <strong>内嵌歌词和封面</strong>
                  <p>将歌词和封面写入 MP3 或 FLAC 文件。封面内嵌失败时保存同名图片。</p>
                </div>
                <el-switch v-model="downloadSettings.embedMetadata" @change="saveDownloadSetting('embedMetadata')" aria-label="内嵌歌词和封面" />
              </div>
              <div v-if="!isAndroidOnline" class="setting-row">
                <div>
                  <strong>收藏时自动下载</strong>
                  <p>使用已保存的目录和音质，跳过本地已有的歌曲。</p>
                </div>
                <el-switch v-model="downloadSettings.autoDownloadFavorites" @change="saveDownloadSetting('autoDownloadFavorites')" aria-label="收藏时自动下载" />
              </div>
              <div v-if="!isAndroidOnline" class="setting-row">
                <div>
                  <strong>完播下载</strong>
                  <p>在线歌曲实际播放达到设定比例后自动下载，拖动进度条跳过的部分不计入。</p>
                </div>
                <el-switch v-model="downloadSettings.autoDownloadPlayback" @change="saveDownloadSetting('autoDownloadPlayback')" aria-label="完播下载" />
              </div>
              <div v-if="!isAndroidOnline && downloadSettings.autoDownloadPlayback" class="setting-row">
                <div>
                  <strong>播放比例</strong>
                  <p>设为 100% 时，需要播放完整首歌曲才会下载。</p>
                </div>
                <el-input-number
                  v-model="downloadSettings.playbackDownloadPercent"
                  :min="1"
                  :max="100"
                  :precision="0"
                  :value-on-clear="90"
                  aria-label="触发完播下载的播放比例（百分比）"
                  @change="saveDownloadSetting('playbackDownloadPercent')"
                />
              </div>
            </section>
          </el-form>
        </section>
        <section v-if="activeSection === 'organizer'" class="settings-panel">
          <LibraryOrganizerSettings class="download-settings-form" />
        </section>
        <section v-show="activeSection === 'charts'" class="settings-panel">
          <ChartSettings />
        </section>
        <section v-if="activeSection === 'about'" class="settings-panel about-panel" aria-labelledby="about-title">
          <header class="about-header">
            <img :src="appLogo" alt="" width="72" height="72">
            <div>
              <h2 id="about-title">拾音</h2>
              <p>飞牛 fnOS 音乐播放器</p>
            </div>
          </header>
          <section aria-labelledby="about-intro">
            <h3 id="about-intro">应用简介</h3>
            <p>拾音把飞牛 NAS 上分散的音乐目录整理成一个可搜索、可播放的音乐库。添加目录后，应用会扫描音频文件，读取歌曲标签、封面与同名 LRC 歌词。你可以在浏览器中听歌、整理歌单，并在找到同一首歌的本地版本时优先播放本地文件。</p>
            <p>除了本地音乐，拾音也支持搜索多个音乐平台。在线播放和下载通过你自行导入的第三方音源完成，可用曲目、音质和下载能力取决于音源及平台。</p>
          </section>
          <section aria-labelledby="about-version">
            <h3 id="about-version">版本信息</h3>
            <dl class="about-version">
              <dt>当前版本</dt><dd>v{{ appVersion }}</dd>
              <dt>应用 ID</dt><dd><code>shiyin</code></dd>
              <dt>运行平台</dt><dd>飞牛 fnOS 1.1.3100 或更高版本</dd>
              <dt>运行环境</dt><dd>Node.js 22.18 或更高版本</dd>
            </dl>
          </section>
          <section aria-labelledby="about-features">
            <h3 id="about-features">主要功能</h3>
            <ul>
              <li>扫描 NAS 音乐目录，读取歌曲标签、封面和 LRC 歌词。</li>
              <li>搜索多个音乐平台，通过自行导入的音源播放和下载。</li>
              <li>管理播放队列、收藏、歌单和播放历史，支持同步歌词。</li>
            </ul>
          </section>
          <section aria-labelledby="about-copyright">
            <h3 id="about-copyright">音乐版权与使用说明</h3>
            <p>音乐作品、录音、歌词、封面等内容的著作权及相关权利由各自权利人依法享有。拾音安装包不内置音乐曲库或第三方音源脚本。搜索结果、可播放状态及下载按钮均不代表权利人已授权相关使用。</p>
            <ul class="about-usage">
              <li><strong>本地音乐</strong>。请仅添加合法取得且有权使用的文件，并按授权范围播放、复制或备份。</li>
              <li><strong>第三方音源</strong>。请核实来源及使用许可，遵守平台条款。请勿利用音源绕过付费、账号权限、访问控制或版权保护措施。</li>
              <li><strong>下载和传播</strong>。请在权利人许可或法律允许的范围内下载及使用内容。未经许可或法律另有规定，请勿转载、分发、公开播放，或通过公网、共享链接等方式向公众提供音乐、歌词或封面。</li>
            </ul>
          </section>
        </section>
        <SourceManager v-show="activeSection === 'sources'" />
        <section v-if="route.page === '设置' && activeSection === 'logs'" class="settings-panel">
          <div class="section-heading">
            <h2>播放、下载与异常日志</h2>
          </div>
          <SourceActivity />
        </section>
      </div>
    </div>
  </PageLayout>
</template>

<style scoped lang="scss">
.about-panel {
  display: grid;
  gap: 18px;
  max-width: 720px;
  line-height: 1.65;
  overflow-wrap: anywhere;
}

.about-header {
  display: flex;
  align-items: center;
  gap: 12px;
}

.about-header img {
  flex-shrink: 0;
}

.about-panel :is(h2, p, ul) {
  margin: 0;
}

.about-panel h3 {
  margin: 0 0 6px;
}

.about-panel p + p {
  margin-top: 8px;
}

.about-version {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  gap: 4px 18px;
  margin: 0;
}

.about-version dd {
  margin: 0;
}

.about-panel .about-usage {
  margin-top: 8px;
}

.about-usage li + li {
  margin-top: 6px;
}

.about-panel ul {
  padding-inline-start: 1.3em;
}
.icon-button {
  color: var(--day-muted, #87998d);
  position: relative;
  padding: 7px;
  border-radius: 5px;
  flex-shrink: 0;
  font-size: 22px;
  line-height: 1;
}

.icon-button:hover {
  color: var(--day-text, #dcebe1);
  background: var(--day-surface-soft, #26332b);
}

.settings-workspace {
  flex: 1;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  grid-template-rows: auto minmax(0, 1fr);
  min-width: 0;
  min-height: 0;
}
.settings-header {
  min-width: 0;
  border-bottom: 1px solid var(--border);
}
.settings-header h1 {
  margin: 6px 0 8px;
  font-size: 24px;
}
@media (min-width: 701px) {
  .settings-header h1 {
    margin-top: 0;
  }
}
.settings-nav {
  position: relative;
  display: flex;
  gap: 20px;
  overflow-x: auto;
  scroll-behavior: smooth;
  overscroll-behavior-inline: contain;
  scrollbar-width: none;
}
.settings-nav::-webkit-scrollbar {
  display: none;
}
.settings-nav > a {
  transition: color 180ms ease;
  display: flex;
  align-items: center;
  flex: 0 0 auto;
  min-height: 44px;
  color: var(--day-text, #e2eae5);
  font-size: 14px;
  text-decoration: none;
  white-space: nowrap;
}
.settings-nav > a:hover,
.settings-nav > a[aria-current="page"] {
  color: var(--day-accent-text, var(--green));
}
.settings-nav-indicator {
  position: absolute;
  left: 0;
  pointer-events: none;
  transition: transform 260ms ease;
  bottom: 0;
  width: 24px;
  height: 3px;
  border-radius: 3px;
  background: var(--green);
}
.settings-nav > a:focus-visible {
  outline: 2px solid var(--green);
  outline-offset: -2px;
}
@media (prefers-reduced-motion: reduce) {
  .settings-nav {
    scroll-behavior: auto;
  }
  .settings-nav > a,
  .settings-nav-indicator {
    transition: none;
  }
}
.settings-detail {
  min-width: 0;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
  scrollbar-width: thin;
  scrollbar-color: var(--day-scrollbar, #34513e) transparent;
  padding: 24px 0;
}
.settings-detail > :deep(.source-manager) {
  padding: 0;
  margin: 0;
  border: 0;
  background: transparent;
}
.general-settings,
.download-settings-form {
  display: grid;
  gap: 12px;
}
.general-settings > :is(.settings-panel, .backup-panel),
.download-settings-form > :deep(.settings-card) {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: 12px;
  padding: 16px 20px;
  border-radius: 10px;
  background: color-mix(in srgb, var(--desktop-panel-background) 95%, var(--day-text));
}
.general-settings > :is(.settings-panel, .backup-panel) > :deep(*) {
  min-width: 0;
  margin-block: 0;
}
.general-settings :deep(.backup-actions) { justify-content: flex-end; }
.general-settings :deep(h2) {
  font-size: 14px;
  font-weight: 600;
  line-height: 1.5;
  color: var(--day-text);
}
.general-settings .setting-row,
.download-settings-form :deep(.setting-row) {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  min-height: 32px;
  gap: 8px 12px;
  padding: 0;
  border: 0;
}
.download-settings-form .download-directory-row {
  grid-template-columns: minmax(0, 1fr);
}
.download-settings-form :deep(.setting-row) :is(strong, label) {
  color: var(--day-text);
  font-size: 14px;
  font-weight: 500;
}
.download-settings-form :deep(.setting-row) p {
  color: var(--day-muted);
  font-size: 11px;
  line-height: 1.5;
}
.download-directory-row .directory-controls {
  width: min(100%, 560px);
  justify-content: start;
}
.general-settings .quality-fallback {
  row-gap: 2px;
}
.general-settings .quality-fallback > :deep(.el-switch) {
  grid-column: 2;
  grid-row: 1 / span 2;
}
.general-settings .quality-fallback > p {
  grid-column: 1;
  margin: 0;
  line-height: 1.5;
}
.general-settings .directory-controls {
  width: 100%;
  justify-content: start;
}
.music-directory-field {
  display: grid;
  grid-template-columns: 52px minmax(0, 1fr);
  align-items: center;
}
.scan-time { display: block; margin-top: 4px; }
.general-settings .scan-status {
  justify-content: start;
  flex-wrap: wrap;
  border: 0;
  padding: 0;
}
@media (max-width: 700px) {
  .general-settings > :is(.settings-panel, .backup-panel),
  .download-settings-form > :deep(.settings-card) {
    padding: 14px;
  }
}
.settings-detail > :deep(.source-manager > .section-heading),
.settings-panel > .section-heading {
  margin-bottom: 16px;
}
.settings-detail :deep(h2) {
  margin: 0;
  font-size: 18px;
}
.section-heading {
  display: flex;
  gap: 14px;
  align-items: center;
  color: var(--day-muted, #8fbd9e);
  margin-bottom: 12px;
}

.section-heading h2 {
  color: var(--day-text, #e2eae5);
  font-size: 16px;
}

.section-heading p {
  font-size: 13px;
  margin-top: 5px;
}

.directory-form {
  margin-bottom: 12px;
}







.scan-status {
  border-top: 1px solid var(--border);
  padding-top: 7px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  color: var(--day-muted, #7f9287);
  font-size: 13px;
  gap: 15px;
}

.text-button {
  color: var(--green);
  font-size: 13px;
}


.error-text {
  color: var(--day-danger-text, #e5a68c);
  font-size: 14px;
  overflow-wrap: anywhere;
}

@media (max-width: 700px) {
  .settings-header h1 {
    display: none;
  }
  .settings-nav {
    gap: 16px;
  }
  .settings-detail {
    padding: 16px 0;
  }

  .section-heading {
    gap: 10px;
  }

  .section-heading h2 {
    font-size: 14px;
  }

  .section-heading p {
    font-size: 12px;
  }

  .scan-status {
    font-size: 12px;
    align-items: flex-start;
  }
}

.settings-panel select {
  background: var(--day-surface-soft, #1b2a20);
  color: var(--day-text, #b6cebf);
  border: 1px solid var(--day-line, #3b5142);
  border-radius: 6px;
  padding: 9px 15px;
}
.icon-button.el-button {
  border: 0;
  background: none;
  margin: 0;
  height: auto;
}
.icon-button.el-button > :deep(span) {
  display: contents;
}
.icon-button.el-button {
  padding: 7px;
  color: var(--day-muted, #87998d);
}
.icon-button.el-button:hover {
  background: var(--day-surface-soft, #26332b);
  color: var(--day-text, #dcebe1);
}
.settings-detail :deep(.el-input__wrapper),
.settings-detail :deep(.el-select__wrapper),
.settings-detail :deep(.el-button:not(.el-button--small, .is-text, .is-link, .icon-button)) {
  min-height: 32px;
}
.settings-detail :deep(.el-input-group__append) { padding-inline: 10px; }
.directory-controls {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
  width: min(70%, 560px);
  min-width: 0;
}
.directory-controls > :deep(.el-input) { flex: 1 1 200px; min-width: 0; }
:deep(.setting-row) {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  padding-block: 12px;
  border-top: 1px solid var(--border);
}
:deep(.setting-row strong) { font-weight: 500; }
:deep(.setting-row p) {
  margin: 4px 0 0;
  color: var(--muted);
  font-size: 12px;
}
:deep(.setting-row:first-child) {
  border-top: 0;
  padding-top: 0;
}
:deep(.setting-row > .el-switch),
:deep(.setting-row > .el-segmented) { flex-shrink: 0; }
:deep(.setting-row > .el-select) { width: 120px; flex: 0 0 120px; }
:deep(.setting-row > .el-input-number) { width: 112px; flex: 0 0 112px; }
</style>
