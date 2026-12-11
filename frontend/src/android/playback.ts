import { registerPlugin, type PluginListenerHandle } from "@capacitor/core";

export interface AndroidPlaybackItem {
  id: string;
  trackId: string;
  path: string;
  title: string;
  artist: string;
  album: string;
  artwork?: string;
}

export interface AndroidPlaybackState {
  id: string;
  trackId?: string;
  localPath?: string;
  serviceQueue?: boolean;
  queueOwner?: string;
  playing: boolean;
  buffering: boolean;
  ended: boolean;
  failed: boolean;
  position: number;
  duration: number;
}

export interface AndroidCacheSettings {
  limitBytes: number;
  usedBytes: number;
}

export const androidPlayback = registerPlugin<{
  start(item: AndroidPlaybackItem & { position: number; volume: number; cacheQuality?: string; cached?: boolean }): Promise<{ started: boolean }>;
  updateArtwork(options: { id: string; artwork: string }): Promise<void>;
  cacheSettings(options: { limitBytes?: number; clear?: boolean }): Promise<AndroidCacheSettings>;
  configureQueue(options: { currentId: string; tracks: unknown[]; sources: unknown[]; wifiQuality: string; nonWifiQuality: string; mode: string; singleSource: boolean; nextId?: string }): Promise<void>;
  clearUpcoming(options: { currentId: string }): Promise<{ applied: boolean }>;
  append(options: { afterId: string } & AndroidPlaybackItem): Promise<{ applied: boolean }>;
  control(options: { action: "play" | "pause" | "next" | "seek" | "volume" | "repeat" | "state"; value?: number; enabled?: boolean }): Promise<AndroidPlaybackState>;
  addListener(event: "state", callback: (state: AndroidPlaybackState) => void): Promise<PluginListenerHandle>;
}>("ShiyinPlayback");
