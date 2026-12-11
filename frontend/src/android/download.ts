import type { Track } from "../../../backend/src/contracts";
import { androidArtworkUrl, loadKuwoArtwork } from "./artwork";
import { readAndroidDownloadSettings } from "./downloadSettings";
import { androidMusicDirectory, androidSmb, scannedSmbMatches } from "./smb";
import { loadRecords, write } from "./storage";
import { isAndroidOnline } from "../services/platform";
import { reactive, watch } from "vue";
import { listenAndroidDownloadProgress, saveAndroidAudio } from "./network";
import { requestApi as api } from "../services/api";

type DownloadTask = {
  id: number;
  track: Track;
  status: "queued" | "resolving" | "downloading" | "tagging" | "completed" | "failed" | "cancelled" | "skipped";
  received: number;
  total: number;
  detail?: string;
  quality: string;
  actualQuality?: string;
  format?: string;
  destination?: string;
  embeddedLyrics?: boolean;
  embeddedCover?: boolean;
  savedCover?: boolean;
  savedLyrics?: boolean;
};

const recordsKey = "downloads";
const isFinished = (task: DownloadTask) => ["completed", "failed", "cancelled", "skipped"].includes(task.status);
export const androidDownloads = reactive<DownloadTask[]>(
  isAndroidOnline ? loadRecords<DownloadTask>(recordsKey)
    .filter(task => Number.isSafeInteger(task.id) && task.track?.id && isFinished(task)) : [],
);
let nextId = androidDownloads.reduce((highest, task) => Math.max(highest, task.id), 0);
if (isAndroidOnline) {
  watch(() => androidDownloads.filter(isFinished), records => {
    try { write(recordsKey, records); }
    catch (error) { console.warn("Unable to save download records", error); }
  }, { flush: "sync" });
}
let queue = Promise.resolve();
let progressListener: ReturnType<typeof listenAndroidDownloadProgress> | undefined;

export function downloadAndroidTrack(track: Track) {
  const directory = androidMusicDirectory.value;
  const task = reactive<DownloadTask>({ id: ++nextId, track, status: "queued", received: 0, total: 0, quality: readAndroidDownloadSettings().quality });
  androidDownloads.unshift(task);
  const download = queue.then(async () => {
    if (task.status === "cancelled") return { saved: false, cancelled: true };
    task.status = "resolving";
    try {
      if (!directory) throw new Error("请先在「常规设置 → 音乐存储目录」设置并扫描目录");
      if (directory.type === "smb" && track.title.trim() && track.artist.trim()) {
        const names = [
          downloadName([track.title, track.artist]), downloadName([track.artist, track.title]),
        ].map(name => name.normalize("NFKC").trim().toLowerCase().replace(/\s+/g, " "));
        const { exists } = await androidSmb.findDownloadDuplicate({
          uri: directory.uri, names, candidates: scannedSmbMatches(directory.uri, track),
        });
        if (exists) {
          task.detail = "NAS 已有同名同歌手的歌曲";
          task.status = "skipped";
          return { saved: false, cancelled: false, skipped: true, warning: task.detail };
        }
      }
      progressListener ??= listenAndroidDownloadProgress(({ id, received, total, saving }) => {
        const active = androidDownloads.find(item => item.id === id);
        if (!active || active.status !== "downloading") return;
        active.received = received;
        active.total = total;
        if (saving) active.status = "tagging";
      });
      await progressListener.catch(() => { progressListener = undefined; });
      const result = await saveTrack(track, task, directory.uri);
      if (result.format && result.format !== task.format) {
        task.format = result.format;
        task.actualQuality = result.format === "flac" ? "flac" : undefined;
      }
      if (result.filename) task.destination = directory.name + " / " + result.filename;
      task.embeddedLyrics = result.embeddedLyrics;
      task.embeddedCover = result.embeddedCover;
      task.savedCover = result.savedCover;
      task.savedLyrics = result.savedLyrics;
      task.detail = result.warning;
      task.status = result.saved ? "completed" : "failed";
      return { ...result, cancelled: false };
    } catch (error) {
      task.detail = error instanceof Error ? error.message : String(error);
      task.status = "failed";
      throw error;
    }
  });
  queue = download.then(() => {}, () => {});
  return download;
}

function downloadName(parts: string[]) {
  const name = parts.filter(Boolean).join(" - ")
    .replace(/[<>:"/\\|?*\x00-\x1f]/g, "_").trim();
  let safeName = "";
  const encoder = new TextEncoder();
  for (const character of name) {
    if (encoder.encode(safeName + character).length > 200) break;
    safeName += character;
  }
  return safeName;
}

async function saveTrack(track: Track, task: DownloadTask, directoryUri: string) {
  const settings = readAndroidDownloadSettings();
  const songUrl = "/online/" + encodeURIComponent(track.id);
  const [result, lyrics, coverUrl] = await Promise.all([
    api(songUrl + "/resolve", { method: "POST", body: JSON.stringify({ quality: task.quality }) }),
    settings.embedMetadata || settings.saveLyrics
      ? api(songUrl + "/lyrics?download=1").then(result => String(result.text || "")).catch(() => null)
      : "",
    settings.embedMetadata ? downloadCoverUrl(track, songUrl) : "",
  ]);
  const extension = result.quality.startsWith("flac") ? "flac" : "mp3";
  const safeName = downloadName(settings.filenameFormat === "artist-title"
    ? [track.artist, track.title] : [track.title, track.artist]);
  task.actualQuality = result.quality;
  task.format = extension;
  task.status = "downloading";
  return saveAndroidAudio({
    id: task.id, directoryUri,
    path: result.audioUrl, filename: (safeName || "music") + "." + extension,
    title: track.title, artist: track.artist, album: track.album,
    lyrics: lyrics ?? "", lyricRequestFailed: lyrics === null,
    coverUrl, embedMetadata: settings.embedMetadata, saveLyrics: settings.saveLyrics,
  });
}

async function downloadCoverUrl(track: Track, songUrl: string) {
  const existing = androidArtworkUrl(track.image || "");
  if (existing) return existing;
  const details = await api(songUrl + "/details").catch(() => null);
  return androidArtworkUrl(details?.image || "") || loadKuwoArtwork(track.id).catch(() => "");
}
