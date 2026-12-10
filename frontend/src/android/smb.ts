import { registerPlugin } from "@capacitor/core";
import { ref } from "vue";
import type { Track } from "../../../backend/src/contracts";
import { read, write } from "./storage";

export interface MusicDirectory {
  uri: string;
  name: string;
  type: "local" | "smb";
}

interface MusicEntry {
  name: string;
  directory: boolean;
  uri: string;
  size: number;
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

export const androidSmb = registerPlugin<{
  openShare(options: { host: string; user: string; password: string }): Promise<Listing>;
  browse(options: { uri: string }): Promise<Listing>;
  scan(options: { uri: string }): Promise<Listing>;
  chooseLocal(): Promise<{ uri?: string }>;
}>("ShiyinSmb");

const storageKey = "music-directory";
const savedDirectory = read<Partial<MusicDirectory>>(storageKey, {});
export const androidMusicDirectory = ref<MusicDirectory | null>(
  savedDirectory.type === "local" && savedDirectory.uri?.startsWith("content://") && savedDirectory.name
    ? { type: "local", uri: savedDirectory.uri, name: savedDirectory.name } : null,
);
export const androidMusicTracks = ref<Track[]>([]);
export const androidMusicScanning = ref(false);
export const androidMusicFailures = ref(0);
let initialized = false;

export function androidFileUrl(path?: string) {
  return path?.startsWith("shiyin-smb://") || path?.startsWith("content://") ? path : undefined;
}

function toTrack(entry: MusicEntry): Track {
  const dot = entry.name.lastIndexOf(".");
  const fileName = entry.name.slice(0, dot);
  const [first, ...rest] = fileName.split(" - ");
  return {
    id: entry.uri,
    directoryId: "android-music",
    title: entry.title?.trim() || (rest.length ? rest.join(" - ") : fileName),
    artist: entry.artist?.trim() || (rest.length ? first : ""),
    album: entry.album?.trim() || "",
    duration: entry.duration || 0,
    format: entry.name.slice(dot + 1).toUpperCase(),
    size: entry.size,
    modified: 0,
    hasCover: false,
    hasLyrics: false,
    available: true,
    fileLocation: entry.uri,
  };
}

export async function scanAndroidMusic(directory = androidMusicDirectory.value) {
  if (!directory || androidMusicScanning.value) return false;
  androidMusicScanning.value = true;
  initialized = true;
  try {
    const result = await androidSmb.scan({ uri: directory.uri });
    write(storageKey, directory.type === "local" ? directory : {});
    androidMusicDirectory.value = directory;
    androidMusicTracks.value = result.entries.map(toTrack);
    androidMusicFailures.value = result.failures ?? 0;
    return true;
  } finally {
    androidMusicScanning.value = false;
  }
}

export function restoreAndroidMusic() {
  if (!initialized && androidMusicDirectory.value) {
    void scanAndroidMusic().catch(() => { /* The user can retry from the library. */ });
  }
}

function normalize(value: string) {
  return value.normalize("NFKC").trim().toLowerCase().replace(/\s+/g, " ");
}

export function matchingAndroidTrack(track: Track) {
  const title = normalize(track.title);
  const artist = normalize(track.artist);
  return title && artist ? androidMusicTracks.value.find(candidate =>
    normalize(candidate.title) === title && normalize(candidate.artist) === artist,
  ) : undefined;
}
