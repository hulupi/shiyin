import { registerPlugin } from "@capacitor/core";
import { computed, ref, shallowReactive } from "vue";
import type { Track } from "../../../backend/src/contracts";
import { read, write } from "./storage";
import { deleteAndroidTrackFile } from "./network";
import { sameCatalogSong } from "../../../backend/src/modules/catalog/match";
import { androidArtworkUrl, loadKuwoArtwork } from "./artwork";

export interface MusicDirectory {
  uri: string;
  name: string;
  type: "local" | "smb" | "webdav";
}

interface WebDavFile {
  uri: string;
  size: number;
  modified?: number;
  coverUri?: string;
  coverVersion?: string;
  lyricUri?: string;
  lyricVersion?: string;
}

interface MusicEntry extends WebDavFile {
  name: string;
  directory: boolean;
  title?: string;
  artist?: string;
  album?: string;
  duration?: number;
}

interface Listing {
  root: string;
  entries: MusicEntry[];
  failures?: number;
}

interface ScanProgress { scanned: number }

export const androidSmb = registerPlugin<{
  findDownloadDuplicate(options: { uri: string; candidates: string[]; names: string[] }): Promise<{ exists: boolean }>;
  loadDraft(): Promise<{ host?: string; user?: string; password?: string; root?: string }>;
  saveDraft(options: { host: string; user: string; password: string }): Promise<void>;
  openShare(options: { host: string; user: string; password: string; directory?: string }): Promise<Listing>;
  browse(options: { uri: string }): Promise<Listing>;
  scan(options: { uri: string }): Promise<Listing>;
  organizeLocal(options: { uri: string; naming: AndroidOrganizerNaming; sidecars: boolean; embed: boolean; tracks: string[];
    assets: Record<string, { lyrics: string; coverUrl: string }> }): Promise<{ changes: string[]; warnings: string[] }>;
  readSmbMetadata(options: { uri: string; files: { uri: string; size: number }[] }): Promise<{ entries: Pick<MusicEntry, "uri" | "title" | "artist" | "album" | "duration">[] }>;
  mediaInfo(options: { uri: string; cover: boolean; lyrics: boolean }): Promise<{ artwork?: string; text?: string }>;
  chooseLocal(): Promise<{ uri?: string }>;
  addListener(eventName: "scanProgress", listener: (event: ScanProgress) => void): Promise<{ remove: () => Promise<void> }>;
}>("ShiyinSmb");

export interface AndroidWebDavSettings {
  address: string;
  directory: string;
  user: string;
  password: string;
}
export const androidWebDav = registerPlugin<{
  settings(): Promise<Partial<AndroidWebDavSettings>>;
  scan(options: Partial<AndroidWebDavSettings>): Promise<Listing & { name: string }>;
  readMetadata(options: { files: WebDavFile[] }): Promise<{ entries: (Pick<MusicEntry, "uri" | "title" | "artist" | "album" | "duration">
    & { parsed: boolean; hasCover: boolean; hasLyrics: boolean })[] }>;
  mediaInfo(options: WebDavFile): Promise<{ artwork?: string; text?: string }>;
  addListener(eventName: "scanProgress", listener: (event: ScanProgress) => void): Promise<{ remove: () => Promise<void> }>;
}>("ShiyinWebDav");

type DirectoryType = MusicDirectory["type"];
interface ScanRecord {
  uri: string;
  tracks: Track[];
  failures: number;
  finishedAt?: string;
  tagged?: string[];
  webDavFiles?: Record<string, WebDavFile>;
}

const savedDirectory = read<Partial<MusicDirectory>>("music-directory", {});
const directories = shallowReactive(read<Partial<Record<DirectoryType, MusicDirectory>>>(
  "music-directories",
  savedDirectory.type === "local" && savedDirectory.uri?.startsWith("content://") && savedDirectory.name
    ? { local: { type: "local", uri: savedDirectory.uri, name: savedDirectory.name } } : {},
));
const savedType = read<string>("music-directory-type", "local");
const selectedType = ref<DirectoryType>(savedType === "smb" || savedType === "webdav" ? savedType : "local");
export const androidMusicType = computed({
  get: () => selectedType.value,
  set(type: DirectoryType) {
    write("music-directory-type", type);
    selectedType.value = type;
  },
});
const scans = shallowReactive<Partial<Record<DirectoryType, ScanRecord>>>({});
export const androidMusicDirectory = computed(() => directories[selectedType.value] ?? null);
export const androidSmbDirectory = computed(() => directories.smb ?? null);
const currentScan = computed(() => {
  const record = scans[selectedType.value];
  return record?.uri === androidMusicDirectory.value?.uri ? record : undefined;
});
export const androidMusicTracks = computed(() => currentScan.value?.tracks ?? []);
export const androidScannedTracks = computed(() => [...(scans.local?.tracks ?? []), ...(scans.smb?.tracks ?? []), ...(scans.webdav?.tracks ?? [])]);
export const androidMusicFailures = computed(() => currentScan.value?.failures ?? 0);
export const androidMusicScanTime = computed(() => currentScan.value?.finishedAt);
export const androidMusicScanning = ref(false);
export const androidMusicScanned = ref(0);
export const androidSmbTagProgress = ref<{ done: number; total: number; running: boolean }>();
export const androidWebDavTagProgress = ref<{ done: number; total: number; running: boolean }>();
let initialized = false;
let metadataGeneration = 0;
let webDavMetadataGeneration = 0;
let database: Promise<IDBDatabase> | undefined;

async function scanStore(mode: IDBTransactionMode) {
  database ??= new Promise((resolve, reject) => {
    const request = indexedDB.open("shiyin-android-music", 1);
    request.onupgradeneeded = () => { request.result.createObjectStore("scans"); };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  return (await database).transaction("scans", mode);
}

async function loadScan(type: DirectoryType) {
  const transaction = await scanStore("readonly");
  return await new Promise<ScanRecord | undefined>((resolve, reject) => {
    const request = transaction.objectStore("scans").get(type);
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

async function saveScan(type: DirectoryType, record: ScanRecord) {
  const transaction = await scanStore("readwrite");
  await new Promise<void>((resolve, reject) => {
    transaction.oncomplete = () => resolve();
    transaction.onabort = () => reject(transaction.error ?? new Error("无法保存扫描记录"));
    transaction.objectStore("scans").put(record, type);
  });
}

let deletingTrack = false;
export const androidMusicOrganizing = ref(false);
export type AndroidOrganizerNaming = "keep" | "title" | "artist";
export interface AndroidOrganizerSettings {
  naming: AndroidOrganizerNaming;
  online: boolean;
  sidecars: boolean;
  embed: boolean;
  automatic: boolean;
  interval: number;
}
const organizerDefaults: AndroidOrganizerSettings = {
  naming: read("organizer-naming", "keep"), online: true, sidecars: true, embed: false, automatic: false, interval: 30,
};
export const androidOrganizerSettings = ref({ ...organizerDefaults, ...read("organizer-settings", organizerDefaults) });

export function saveAndroidOrganizerSettings(settings: AndroidOrganizerSettings) {
  const updated = { ...settings, interval: Math.max(5, Math.min(86400, Math.round(settings.interval || 30))) };
  write("organizer-settings", updated);
  androidOrganizerSettings.value = updated;
  return updated;
}

export async function organizeAndroidLocalMusic(tracks?: Track[]) {
  const directory = androidMusicDirectory.value;
  if (!directory || directory.type !== "local") throw new Error("请先选择手机本地音乐目录");
  if (androidMusicScanning.value || deletingTrack || androidMusicOrganizing.value) {
    throw new Error("请等待当前音乐目录操作完成");
  }
  if (!tracks) {
    await scanAndroidMusic(directory);
    tracks = scans.local?.uri === directory.uri ? scans.local.tracks : [];
  }
  if (androidMusicDirectory.value?.uri !== directory.uri) throw new Error("音乐目录已切换");
  const settings = { ...androidOrganizerSettings.value };
  const warnings: string[] = [];
  const assets: Record<string, { lyrics: string; coverUrl: string }> = {};
  androidMusicOrganizing.value = true;
  try {
    if (settings.online && (settings.sidecars || settings.embed)) {
      const { requestApi } = await import("../services/api");
      for (const track of tracks) {
        if (!track.fileLocation || (track.hasLyrics && track.hasCover) || !track.artist || track.artist === "未知歌手") continue;
        try {
          const existing = await readAndroidMediaInfo(track.fileLocation, !track.hasCover, !track.hasLyrics).catch(() => null);
          const hasLyrics = track.hasLyrics || Boolean(existing?.text);
          const hasCover = track.hasCover || Boolean(existing?.artwork);
          if (hasLyrics && hasCover) continue;
          const query = encodeURIComponent(track.title + " " + track.artist);
          const result = await requestApi("/catalog/search?q=" + query + "&pageSize=30") as { tracks: Track[] };
          const match = result.tracks.find(item => item.online && sameCatalogSong(item, track) &&
            (!(item.duration > 0 && track.duration > 0) || Math.abs(item.duration - track.duration) <= 5));
          if (!match) { warnings.push(track.title + "：未找到匹配的音源"); continue; }
          const endpoint = "/online/" + encodeURIComponent(match.id);
          const [lyric, details] = await Promise.all([
            hasLyrics ? null : requestApi(endpoint + "/lyrics?download=1").catch(() => null),
            hasCover || match.image ? null : requestApi(endpoint + "/details").catch(() => null),
          ]);
          const lyrics = String(lyric?.text || "");
          const coverUrl = hasCover ? "" : androidArtworkUrl(match.image || details?.image || "") ||
            await loadKuwoArtwork(match.id).catch(() => "");
          if (lyrics || coverUrl) assets[track.fileLocation] = { lyrics, coverUrl };
          if ((!hasLyrics && !lyrics) || (!hasCover && !coverUrl)) warnings.push(track.title + "：部分歌词或封面未找到");
        } catch (error) {
          warnings.push(track.title + "：在线匹配失败：" + (error as Error).message);
        }
      }
    }
    if (androidMusicDirectory.value?.uri !== directory.uri) throw new Error("音乐目录已切换");
    const result = await androidSmb.organizeLocal({ uri: directory.uri, naming: settings.naming,
      sidecars: settings.sidecars, embed: settings.embed, assets,
      tracks: tracks.flatMap(track => track.fileLocation ? [track.fileLocation] : []) });
    return { changes: result.changes, warnings: [...warnings, ...result.warnings] };
  } finally {
    androidMusicOrganizing.value = false;
    if (androidMusicDirectory.value?.uri === directory.uri) await scanAndroidMusic(directory);
  }
}

export function startAndroidAutomaticOrganizer() {
  let elapsed = 0;
  let polling = false;
  const timer = window.setInterval(async () => {
    const settings = androidOrganizerSettings.value;
    const directory = androidMusicDirectory.value;
    if (!settings.automatic || document.hidden || directory?.type !== "local") { elapsed = 0; return; }
    if (polling || androidMusicScanning.value || androidMusicOrganizing.value || deletingTrack) return;
    if (++elapsed < settings.interval) return;
    elapsed = 0;
    polling = true;
    try {
      const previous = new Map(currentScan.value?.tracks.map(track => [track.id, track]));
      if (!await scanAndroidMusic(directory) || !androidOrganizerSettings.value.automatic) return;
      if (androidMusicDirectory.value?.uri !== directory.uri) return;
      const changed = (currentScan.value?.tracks ?? []).filter(track => {
        const old = previous.get(track.id);
        return !old || old.modified !== track.modified || old.size !== track.size;
      });
      if (changed.length) await organizeAndroidLocalMusic(changed);
    } catch (error) {
      console.warn("Android automatic music organization failed", error);
    } finally {
      polling = false;
    }
  }, 1000);
  return () => window.clearInterval(timer);
}

export function canDeleteAndroidTrack(track: Track) {
  return Boolean(track.fileLocation && currentScan.value?.tracks.some(item => item.id === track.id));
}

export async function deleteAndroidMusicTrack(track: Track): Promise<{ warnings?: string[] }> {
  const directory = androidMusicDirectory.value;
  if (!directory || !track.fileLocation || !canDeleteAndroidTrack(track)) {
    throw new Error("歌曲不在当前音乐目录，请重新扫描后重试");
  }
  if (deletingTrack || androidMusicScanning.value || androidMusicOrganizing.value) throw new Error("请等待当前音乐目录操作完成");
  deletingTrack = true;
  try {
    await deleteAndroidTrackFile(directory.uri, track.fileLocation);
    const record = scans[directory.type];
    if (record?.uri !== directory.uri) return {};
    if (directory.type === "smb") {
      metadataGeneration++;
      androidSmbTagProgress.value = undefined;
    }
    if (directory.type === "webdav") {
      webDavMetadataGeneration++;
      androidWebDavTagProgress.value = undefined;
    }
    const webDavFiles = record.webDavFiles && { ...record.webDavFiles };
    if (webDavFiles) delete webDavFiles[track.fileLocation];
    const updated = {
      ...record, webDavFiles, tracks: record.tracks.filter(item => item.id !== track.id),
      tagged: record.tagged?.filter(id => id !== track.id),
    };
    scans[directory.type] = updated;
    try {
      await saveScan(directory.type, updated);
      return {};
    } catch {
      return { warnings: ["扫描缓存未能保存，请重新扫描音乐目录"] };
    }
  } finally {
    deletingTrack = false;
  }
}

export function androidFileUrl(path?: string) {
  return path?.startsWith("shiyin-smb://") || path?.startsWith("shiyin-webdav://") || path?.startsWith("content://") ? path : undefined;
}

function toTrack(entry: MusicEntry): Track {
  const dot = entry.name.lastIndexOf(".");
  const fileName = entry.name.slice(0, dot);
  return {
    id: entry.uri,
    directoryId: "android-music",
    title: entry.title?.trim() || fileName,
    artist: entry.artist?.trim() || "",
    album: entry.album?.trim() || "",
    duration: entry.duration || 0,
    format: entry.name.slice(dot + 1).toUpperCase(),
    size: entry.size,
    modified: entry.modified ?? 0,
    hasCover: Boolean(entry.coverUri),
    hasLyrics: Boolean(entry.lyricUri),
    available: true,
    fileLocation: entry.uri,
  };
}

function smbScanRecord(directory: MusicDirectory, result: Listing): ScanRecord {
  const previous = scans.smb;
  const cached = new Map(previous?.tracks.map(track => [track.id, track]));
  const ready = new Set(previous?.tagged);
  const tagged: string[] = [];
  const tracks = result.entries.map(entry => {
    const track = cached.get(entry.uri);
    if (track && ready.has(track.id) && entry.modified && track.modified === entry.modified && track.size === entry.size) {
      tagged.push(track.id);
      return track;
    }
    return toTrack(entry);
  });
  return { uri: directory.uri, tracks, failures: result.failures ?? 0, tagged };
}

async function fillSmbMetadata(record: ScanRecord, generation: number) {
  // Older scan records already include tags read by the original scanner.
  if (!record.tagged) return;
  const tagged = new Set(record.tagged);
  const pending = record.tracks.filter(track => !tagged.has(track.id));
  androidSmbTagProgress.value = { done: tagged.size, total: record.tracks.length, running: pending.length > 0 };
  try {
    for (let offset = 0; offset < pending.length && generation === metadataGeneration; offset += 16) {
      const files = pending.slice(offset, offset + 16).map(track => ({ uri: track.id, size: track.size }));
      const result = await androidSmb.readSmbMetadata({ uri: record.uri, files });
      if (generation !== metadataGeneration) return;
      const tagsByUri = new Map(result.entries.map(tags => [tags.uri, tags]));
      if (!tagsByUri.size) continue;
      const tracks = record.tracks.map(track => {
        const tags = tagsByUri.get(track.id);
        if (!tags) return track;
        tagged.add(track.id);
        return {
          ...track,
          title: tags.title?.trim() || track.title,
          artist: tags.artist?.trim() || track.artist,
          album: tags.album?.trim() || track.album,
          duration: tags.duration ?? track.duration,
        };
      });
      record = { ...record, tracks, tagged: [...tagged] };
      await saveScan("smb", record);
      if (generation !== metadataGeneration) return;
      scans.smb = record;
      androidSmbTagProgress.value = { done: tagged.size, total: tracks.length, running: true };
    }
  } catch (error) {
    console.warn("Unable to complete SMB music metadata", error);
  } finally {
    if (generation === metadataGeneration) androidSmbTagProgress.value = { done: tagged.size, total: record.tracks.length, running: false };
  }
}

async function saveDirectoryScan(directory: MusicDirectory, record: ScanRecord) {
  record.finishedAt = new Date().toISOString();
  await saveScan(directory.type, record);
  write("music-directories", { ...directories, [directory.type]: directory });
  directories[directory.type] = directory;
  scans[directory.type] = record;
}

function webDavFileVersion(file: WebDavFile) {
  return JSON.stringify([file.size, file.modified, file.coverUri, file.coverVersion, file.lyricUri, file.lyricVersion]);
}

async function fillWebDavMetadata(record: ScanRecord, generation: number) {
  if (!record.webDavFiles) return;
  const tagged = new Set(record.tagged);
  const files = Object.values(record.webDavFiles).filter(file => !tagged.has(file.uri));
  const progress = { done: record.tracks.length - files.length, total: record.tracks.length, running: files.length > 0 };
  androidWebDavTagProgress.value = { ...progress };
  try {
    for (let offset = 0; offset < files.length && generation === webDavMetadataGeneration; offset += 8) {
      const batch = files.slice(offset, offset + 8);
      const result = await androidWebDav.readMetadata({ files: batch });
      if (generation !== webDavMetadataGeneration) return;
      const tagsByUri = new Map(result.entries.map(tags => [tags.uri, tags]));
      const tracks = record.tracks.map(track => {
        const tags = tagsByUri.get(track.id);
        if (!tags) return track;
        if (tags.parsed) tagged.add(track.id);
        return {
          ...track,
          title: tags.title?.trim() || track.title,
          artist: tags.artist?.trim() || track.artist,
          album: tags.album?.trim() || track.album,
          duration: tags.duration ?? track.duration,
          hasCover: tags.hasCover || track.hasCover,
          hasLyrics: tags.hasLyrics || track.hasLyrics,
        };
      });
      record = { ...record, tracks, tagged: [...tagged] };
      await saveScan("webdav", record);
      if (generation !== webDavMetadataGeneration) return;
      scans.webdav = record;
      progress.done += batch.length;
      androidWebDavTagProgress.value = { ...progress };
    }
  } catch (error) {
    console.warn("Unable to complete WebDAV music metadata", error);
  } finally {
    if (generation === webDavMetadataGeneration) androidWebDavTagProgress.value = { ...progress, running: false };
  }
}

export async function scanAndroidWebDav(settings?: AndroidWebDavSettings) {
  if (androidMusicScanning.value || deletingTrack || androidMusicOrganizing.value) return false;
  const generation = ++webDavMetadataGeneration;
  androidWebDavTagProgress.value = undefined;
  androidMusicScanning.value = true;
  androidMusicScanned.value = 0;
  try {
    const progress = await androidWebDav.addListener("scanProgress", event => {
      androidMusicScanned.value = event.scanned;
    });
    try {
      const result = await androidWebDav.scan(settings ?? {});
      const previous = scans.webdav;
      const cached = new Map(previous?.tracks.map(track => [track.id, track]));
      const previouslyTagged = new Set(previous?.tagged);
      const tagged: string[] = [];
      const webDavFiles: Record<string, WebDavFile> = {};
      const tracks = result.entries.map(entry => {
        const { uri, size, modified, coverUri, coverVersion, lyricUri, lyricVersion } = entry;
        const file = { uri, size, modified, coverUri, coverVersion, lyricUri, lyricVersion };
        webDavFiles[uri] = file;
        const saved = cached.get(uri);
        const earlier = previous?.webDavFiles?.[uri];
        if (saved && earlier && modified && previouslyTagged.has(uri) && webDavFileVersion(earlier) === webDavFileVersion(file)) {
          tagged.push(uri);
          return saved;
        }
        return toTrack(entry);
      });
      androidMusicScanned.value = tracks.length;
      const record = { uri: result.root, tracks, failures: result.failures ?? 0, tagged, webDavFiles };
      await saveDirectoryScan({ uri: result.root, name: result.name, type: "webdav" }, record);
      void fillWebDavMetadata(record, generation);
      return true;
    } finally {
      await progress.remove();
    }
  } finally {
    androidMusicScanning.value = false;
  }
}

export async function scanAndroidMusic(directory = androidMusicDirectory.value) {
  if (!directory || androidMusicScanning.value || deletingTrack || androidMusicOrganizing.value) return false;
  if (directory.type === "webdav") return scanAndroidWebDav();
  const generation = directory.type === "smb" ? ++metadataGeneration : metadataGeneration;
  if (directory.type === "smb") androidSmbTagProgress.value = undefined;
  androidMusicScanning.value = true;
  androidMusicScanned.value = 0;
  try {
    const progress = await androidSmb.addListener("scanProgress", event => {
      androidMusicScanned.value = event.scanned;
    });
    try {
      const result = await androidSmb.scan({ uri: directory.uri });
      const record = directory.type === "smb" ? smbScanRecord(directory, result)
        : { uri: directory.uri, tracks: result.entries.map(toTrack), failures: result.failures ?? 0 };
      androidMusicScanned.value = record.tracks.length;
      await saveDirectoryScan(directory, record);
      if (directory.type === "smb") void fillSmbMetadata(record, generation);
      return true;
    } finally {
      await progress.remove();
    }
  } finally {
    androidMusicScanning.value = false;
  }
}

export async function restoreAndroidMusic() {
  if (initialized) return;
  initialized = true;
  try {
    await Promise.all((["local", "smb", "webdav"] as const).map(async type => {
      const record = await loadScan(type);
      if (!scans[type] && record && record.uri === directories[type]?.uri) {
        if (type === "smb" && record.tagged) {
          const tagged = new Set(record.tagged);
          record.tracks = record.tracks.map(track => {
            if (tagged.has(track.id)) return track;
            const name = decodeURIComponent(track.id.split("/").at(-1) ?? "");
            return { ...track, title: name.slice(0, name.lastIndexOf(".")), artist: "" };
          });
        }
        scans[type] = record;
      }
    }));
    const record = currentScan.value;
    if (androidMusicDirectory.value && !record) await scanAndroidMusic();
    else if (selectedType.value === "smb" && record && !androidMusicScanning.value) {
      void fillSmbMetadata(record, ++metadataGeneration);
    } else if (selectedType.value === "webdav" && record && !androidMusicScanning.value) {
      if (record.webDavFiles) void fillWebDavMetadata(record, ++webDavMetadataGeneration);
      else await scanAndroidWebDav();
    }
  } catch (error) {
    console.warn("Unable to restore Android music scan", error);
  }
}

function normalize(value: string) {
  return value.normalize("NFKC").trim().toLowerCase().replace(/\s+/g, " ");
}

export function currentAndroidTrack(track: Track) {
  if (!androidFileUrl(track.fileLocation)) return track;
  return Object.values(scans).flatMap(record => record?.tracks ?? []).find(item => item.id === track.id) ?? track;
}

const localCovers = new Map<string, Promise<string>>();
export function readAndroidMediaInfo(uri: string, cover: boolean, lyrics: boolean) {
  if (!uri.startsWith("shiyin-webdav://")) return androidSmb.mediaInfo({ uri, cover, lyrics });
  const file = scans.webdav?.webDavFiles?.[uri] ?? { uri, size: 0 };
  return androidWebDav.mediaInfo(file);
}

export function loadAndroidCover(uri: string, modified = 0) {
  const file = scans.webdav?.webDavFiles?.[uri];
  const key = JSON.stringify([uri, file ? webDavFileVersion(file) : modified]);
  const cached = localCovers.get(key);
  if (cached) return cached;
  const task = readAndroidMediaInfo(uri, true, false).then(info => info.artwork ?? "").catch(() => {
    localCovers.delete(key);
    return "";
  });
  localCovers.set(key, task);
  if (localCovers.size > 80) localCovers.delete(localCovers.keys().next().value!);
  return task;
}

export function matchingAndroidTrack(track: Track) {
  return androidMusicTracks.value.find(candidate => sameAndroidSong(track, candidate));
}

export function sameAndroidSong(track: Track, candidate: Track) {
  const title = normalize(track.title);
  const artist = normalize(track.artist);
  return Boolean(title && artist && normalize(candidate.title) === title && normalize(candidate.artist) === artist);
}

export function scannedSmbMatches(uri: string, track: Track) {
  const scan = scans.smb;
  if (scan?.uri !== uri) return [];
  return scan.tracks.filter(candidate => candidate.fileLocation && sameAndroidSong(track, candidate))
    .map(candidate => candidate.fileLocation!);
}
