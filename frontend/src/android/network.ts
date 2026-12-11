import { registerPlugin, type PluginListenerHandle } from '@capacitor/core';
import { Buffer } from 'buffer';

const legacyCatalogHosts = new Set(["c.y.qq.com","kbangserver.kuwo.cn","nmobi.kuwo.cn","nplserver.kuwo.cn","qukudata.kuwo.cn","search.kuwo.cn","songsearch.kugou.com","wapi.kuwo.cn"]);

const capacitorNetwork = registerPlugin<{
  deleteTrack(options: { directoryUri: string; fileUri: string }): Promise<void>;
  connectionStatus(): Promise<{ connected: boolean; wifi?: boolean }>;
  addListener(event: "downloadProgress", listener: (progress: AndroidDownloadProgress) => void): Promise<PluginListenerHandle>;
  download(options: AndroidDownload): Promise<{ saved: boolean; warning?: string; embeddedLyrics?: boolean; embeddedCover?: boolean; savedCover?: boolean; savedLyrics?: boolean; filename?: string; format?: string }>;
  request(options: {
    url: string; method: string; headers: Record<string, string>;
    body?: string; limit: number; timeout?: number;
  }): Promise<{ statusCode: number; headers: Record<string, string>; data: string }>;
  audio(options: { url: string }): Promise<{ path: string }>;
}>('ShiyinNetwork');
const bridge = (globalThis as unknown as { shiyinBackgroundNetwork?: typeof capacitorNetwork }).shiyinBackgroundNetwork ?? capacitorNetwork;

export async function requestPublic(url: string, options: {
  method?: string; headers?: Record<string, string>; body?: string | Uint8Array; signal?: AbortSignal; timeout?: number;
} = {}, limit = 4 * 1024 * 1024) {
  options.signal?.throwIfAborted();
  const target = new URL(url);
  if (target.protocol === 'http:' && legacyCatalogHosts.has(target.hostname)) target.protocol = 'https:';
  const response = await bridge.request({
    url: target.href, method: options.method || 'GET', headers: options.headers || {},
    body: options.body == null ? undefined : Buffer.from(options.body).toString('base64'),
    limit, timeout: options.timeout,
  });
  options.signal?.throwIfAborted();
  const text = Buffer.from(response.data, 'base64').toString('utf8').replace(/^\uFEFF/, '');
  let body: unknown = text;
  try { body = JSON.parse(text); } catch { /* Some providers return text. */ }
  return { statusCode: response.statusCode, headers: response.headers, text, body };
}

export async function loadArtworkForSampling(url: string) {
  const response = await bridge.request({
    url, method: "GET", headers: {}, limit: 2 * 1024 * 1024, timeout: 5000,
  });
  if (response.statusCode !== 200) return "";
  const contentType = Object.entries(response.headers)
    .find(([name]) => name.toLowerCase() === "content-type")?.[1].split(";")[0].trim();
  if (!contentType || !/^image\/(jpeg|png|webp|gif|avif|bmp)$/i.test(contentType)) return "";
  return `data:${contentType};base64,${response.data}`;
}

export async function isAndroidWifi() {
  return (await capacitorNetwork.connectionStatus().catch(() => null))?.wifi === true;
}

type AndroidDownloadProgress = { id: number; received: number; total: number; saving?: boolean };

export function listenAndroidDownloadProgress(listener: (progress: AndroidDownloadProgress) => void) {
  return capacitorNetwork.addListener("downloadProgress", listener);
}

type AndroidDownload = {
  id: number;
  directoryUri: string;
  path: string; filename: string; title: string; artist: string; album: string;
  lyrics: string; lyricRequestFailed: boolean; coverUrl: string; embedMetadata: boolean; saveLyrics: boolean;
};

export function saveAndroidAudio(options: AndroidDownload) {
  return capacitorNetwork.download(options);
}

export async function prepareAudio(url: string) {
  return (await bridge.audio({ url })).path;
}

export async function requireAndroidConnection(signal?: AbortSignal) {
  signal?.throwIfAborted();
  const status = await bridge.connectionStatus().catch(() => ({ connected: navigator.onLine }));
  signal?.throwIfAborted();
  if (!status.connected) throw new Error('手机未连接网络，请检查 Wi-Fi 或移动数据后重试');
}

export const deleteAndroidTrackFile = (directoryUri: string, fileUri: string) =>
  capacitorNetwork.deleteTrack({ directoryUri, fileUri });
