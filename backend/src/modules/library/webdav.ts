import { createReadStream, createWriteStream } from 'node:fs';
import { stat } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { posix } from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import type { ReadableStream as NodeReadableStream } from 'node:stream/web';
import type { Request, Response } from 'express';
import { createClient } from 'webdav';
import { parseStream } from 'music-metadata';
import { embeddedLyrics } from '../lyrics/embedded.js';
import { loadSetting, saveSetting } from '../../db/database.js';
import type { StoredTrack } from '../../db/store.js';
import { filenameIdentity } from './filename.js';
import { networkMusicCapabilities } from '../../config/network-music.js';

interface Connection {
  url: string;
  directory?: string;
  username: string;
  password: string;
}

const setting = 'desktopWebDav';
const extensions = new Set(['.mp3', '.flac', '.m4a', '.aac', '.wav', '.ogg', '.opus']);
const coverExtensions = new Set(['.jpg', '.jpeg', '.png', '.webp', '.gif', '.avif']);
export const webDavDirectoryId = 'desktop-webdav';
export const getWebDav = () => networkMusicCapabilities.webdav
  ? loadSetting<Connection | null>(setting, null)
  : null;

export function webDavRoot(connection: Connection) {
  const base = connection.url.replace(/\/*$/, '/');
  const directory = connection.directory?.split('/').filter(Boolean) ?? [];
  return base + directory.map(encodeURIComponent).join('/') + (directory.length ? '/' : '');
}

const clientFor = (connection: Connection) => createClient(webDavRoot(connection), {
  username: connection.username || undefined,
  password: connection.password || undefined,
});

export async function validateWebDav(body: Partial<Connection>) {
  if (typeof body?.url !== 'string' || typeof body.username !== 'string' || typeof body.password !== 'string') {
    throw new Error('请输入 WebDAV 地址和登录信息');
  }
  let url: URL;
  try { url = new URL(body.url.trim()); }
  catch { throw new Error('请输入完整的 WebDAV 地址'); }
  if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || url.search || url.hash) {
    throw new Error('请输入不含账号、查询参数或片段的 HTTP(S) WebDAV 地址');
  }
  if (body.username.includes(':') || (body.password && !body.username)) {
    throw new Error('请输入有效的 WebDAV 用户名');
  }
  const directory = typeof body.directory === 'string' ? body.directory.trim() : '';
  if (directory.split('/').some(segment => segment === '.' || segment === '..') || directory.includes('\\')) {
    throw new Error('请输入 WebDAV 目录，例如 /music');
  }
  url.pathname = url.pathname.replace(/\/*$/, '/');
  const connection = { url: url.href, directory, username: body.username, password: body.password };
  try {
    await clientFor(connection).getDirectoryContents('/', { signal: AbortSignal.timeout(15000) });
  } catch {
    throw new Error('无法读取 WebDAV 目录，请检查地址、账号权限和服务器证书（如使用 HTTPS）');
  }
  return connection;
}

export function saveWebDav(connection: Connection | null) {
  saveSetting(setting, connection);
}

function fileRequest(connection: Connection, file: string) {
  const root = new URL(webDavRoot(connection));
  const url = new URL(file.split('/').slice(1).map(encodeURIComponent).join('/'), root);
  if (url.origin !== root.origin || !url.pathname.startsWith(root.pathname)) {
    throw new Error('WebDAV 文件路径无效');
  }
  const headers = new Headers({ 'Accept-Encoding': 'identity' });
  if (connection.username) {
    headers.set('Authorization', 'Basic ' + Buffer.from(connection.username + ':' + connection.password).toString('base64'));
  }
  return { url, headers };
}

export async function uploadWebDavAudio(connection: Connection, file: string, input: string, signal: AbortSignal) {
  const { url, headers } = fileRequest(connection, file);
  headers.set('Content-Length', String((await stat(input)).size));
  headers.set('If-None-Match', '*');
  const body = createReadStream(input);
  try {
    const options = {
      method: 'PUT', headers, body: body as unknown as RequestInit['body'], duplex: 'half',
      redirect: 'error' as const, signal: AbortSignal.any([signal, AbortSignal.timeout(600000)]),
    };
    const response = await fetch(url, options);
    await response.body?.cancel();
    if (response.status === 412) return false;
    if (!response.ok) throw new Error('WebDAV 上传失败（HTTP ' + response.status + '）');
    return true;
  } finally {
    body.destroy();
  }
}

export async function readWebDavTags(connection: Connection, track: StoredTrack, signal?: AbortSignal) {
  let metadata;
  let skipCovers = false;
  try {
    metadata = await parseWebDavTags(connection, track, skipCovers, signal);
  } catch (error) {
    signal?.throwIfAborted();
    if (!(error instanceof WebDavTagParseError)) throw error;
    skipCovers = true;
    metadata = await parseWebDavTags(connection, track, skipCovers, signal);
  }
  const { common, format } = metadata;
  return {
    title: common.title?.trim() || track.title,
    artist: common.artist?.trim() || track.artist,
    album: common.album?.trim() || track.album,
    duration: format.duration ?? track.duration,
    webDavTagged: true,
    identityIndexed: true,
    hasEmbeddedLyrics: Boolean(common.lyrics?.length),
    hasEmbeddedCover: skipCovers ? undefined : Boolean(common.picture?.length),
  };
}

class WebDavTagParseError extends Error {}

async function parseWebDavTags(connection: Connection, track: Pick<StoredTrack, 'path'> & { size?: number }, skipCovers: boolean, signal?: AbortSignal) {
  const { url, headers } = fileRequest(connection, track.path);
  const timeout = AbortSignal.timeout(15000);
  const response = await fetch(url, { headers, redirect: 'error', signal: signal ? AbortSignal.any([signal, timeout]) : timeout });
  if (!response.ok || !response.body) {
    await response.body?.cancel();
    throw new Error('HTTP ' + response.status);
  }
  const stream = Readable.fromWeb(response.body as NodeReadableStream<Uint8Array>);
  try {
    const metadata = await parseStream(stream, { path: track.path, size: track.size || undefined },
      { skipCovers, skipPostHeaders: true });
    if (!metadata.format.codec && !metadata.format.container) throw new Error('无法识别音频格式');
    return metadata;
  } catch (error) {
    signal?.throwIfAborted();
    timeout.throwIfAborted();
    throw new WebDavTagParseError((error as Error).message);
  } finally {
    stream.destroy();
  }
}

export async function scanWebDav(
  connection: Connection,
  onTrack: (track: StoredTrack) => void,
  onFailure: (folder: string, error: unknown) => void,
  signal: AbortSignal,
  onDirectory: (folder: string) => void,
) {
  const client = clientFor(connection);
  const pending = ['/'];
  while (pending.length && !signal.aborted) {
    const folder = pending.pop()!;
    onDirectory(folder);
    try {
      const timeout = AbortSignal.timeout(15000);
      const entries = (await client.getDirectoryContents(folder, { signal: AbortSignal.any([signal, timeout]) }))
        .filter(entry => entry.basename && !entry.basename.startsWith('.') &&
          !/[\/\\]/.test(entry.basename) && posix.normalize(entry.filename) === posix.join(folder, entry.basename));
      const sidecars = new Map(entries.filter(entry => entry.type === 'file')
        .map(entry => [entry.basename.toLowerCase(), posix.join(folder, entry.basename)]));
      for (const entry of entries) {
        if (signal.aborted) return;
        const file = posix.join(folder, entry.basename);
        if (entry.type === 'directory') { pending.push(file); continue; }
        const suffix = posix.extname(file);
        if (!extensions.has(suffix.toLowerCase())) continue;
        const name = posix.basename(file, suffix);
        const identity = filenameIdentity(name);
        const stem = name.toLowerCase();
        const lyricPath = sidecars.get(stem + '.lrc');
        const coverPath = [...coverExtensions].map(ext => sidecars.get(stem + ext)).find(Boolean);
        const format = suffix.slice(1).toUpperCase();
        onTrack({
          id: createHash('sha256').update(webDavRoot(connection) + '\0' + file).digest('hex').slice(0, 24),
          directoryId: webDavDirectoryId, path: file, ...identity, album: '未知专辑', duration: 0, format,
          size: entry.size || 0, modified: Date.parse(entry.lastmod) || 0, available: true,
          webDavEtag: entry.etag || undefined,
          lyricPath, coverPath, hasLyrics: Boolean(lyricPath), hasCover: Boolean(coverPath),
        });
      }
    } catch (error) {
      if (!signal.aborted) onFailure(folder, error);
    }
  }
}

async function serveEmbeddedWebDav(connection: Connection, track: Pick<StoredTrack, 'path'> & { size?: number },
  action: 'lyrics' | 'cover', res: Response, signal: AbortSignal) {
  const { common } = await parseWebDavTags(connection, track, action === 'lyrics', signal);
  if (action === 'lyrics') return res.json({ text: embeddedLyrics(common.lyrics) });
  const picture = common.picture?.[0];
  if (!picture) return res.sendStatus(404);
  return res.set('Content-Type', picture.format).set('Cache-Control', 'private, no-store').send(Buffer.from(picture.data));
}

export async function serveWebDav(track: Pick<StoredTrack, 'path' | 'coverPath' | 'lyricPath'> & { size?: number }, action: string, req: Request, res: Response, connection = getWebDav()) {
  const file = action === 'cover' ? track.coverPath : ['lyrics', 'download-lyrics'].includes(action) ? track.lyricPath : track.path;
  if (!connection) return action === 'lyrics' ? res.json({ text: '' }) : res.sendStatus(404);
  const controller = new AbortController();
  const abort = () => controller.abort();
  res.once('close', abort);
  const timeout = setTimeout(abort, 15000);
  try {
    if (!file) {
      if (action === 'lyrics' || action === 'cover') {
        return await serveEmbeddedWebDav(connection, track, action, res, controller.signal);
      }
      return res.sendStatus(404);
    }
    const { url, headers } = fileRequest(connection, file);
    const range = req.get('range');
    if (range && action === 'audio') headers.set('Range', range);
    const response = await fetch(url, { headers, method: req.method, redirect: 'error', signal: controller.signal });
    clearTimeout(timeout);
    if (![200, 206, 416].includes(response.status)) {
      await response.body?.cancel();
      if (response.status === 404 && (action === 'lyrics' || action === 'cover')) {
        return await serveEmbeddedWebDav(connection, track, action, res, controller.signal);
      }
      return res.sendStatus(response.status === 404 ? 404 : 502);
    }
    if (action === 'lyrics') {
      const bytes = await response.arrayBuffer();
      let text: string;
      try { text = new TextDecoder('utf-8', { fatal: true }).decode(bytes); }
      catch { text = new TextDecoder('gb18030').decode(bytes); }
      return res.json({ text });
    }
    res.status(response.status).set('Cache-Control', 'private, no-store');
    if (action === 'download' || action === 'download-lyrics') res.attachment(posix.basename(file));
    else res.type(posix.extname(file));
    for (const header of ['content-length', 'content-range', 'accept-ranges']) {
      const value = response.headers.get(header);
      if (value) res.set(header, value);
    }
    if (!response.body) return res.end();
    await pipeline(Readable.fromWeb(response.body as NodeReadableStream<Uint8Array>), res);
  } catch {
    if (!res.headersSent) return res.status(502).json({ error: '无法读取 WebDAV 文件' });
    res.destroy();
  } finally {
    clearTimeout(timeout);
    res.off('close', abort);
  }
}

function strongEntityTag(value: string | null | undefined) {
  const tag = value?.trim();
  if (!tag || tag.startsWith('W/')) return undefined;
  if (/^"[^"]*"$/.test(tag)) return tag;
  // Directory entries from the WebDAV client omit the quotes required by If-Match.
  return /^[!#-~]+$/.test(tag) ? '"' + tag + '"' : undefined;
}

export function webDavOrganizerFiles(connection: Connection) {
  async function request(file: string, method: string, options: {
    headers?: Record<string, string>; body?: Buffer | Readable; timeout?: number;
  } = {}) {
    const { url, headers } = fileRequest(connection, file);
    for (const [key, value] of Object.entries(options.headers ?? {})) headers.set(key, value);
    const init = {
      method, headers, body: options.body as RequestInit['body'], duplex: 'half',
      redirect: 'error' as const, signal: AbortSignal.timeout(options.timeout ?? 15000),
    };
    const response = await fetch(url, init);
    if (!response.ok) {
      await response.body?.cancel();
      throw new Error('WebDAV ' + method + ' 失败（HTTP ' + response.status + '）');
    }
    return response;
  }
  return {
    async read(file: string, limit: number) {
      const response = await request(file, 'GET');
      if (!response.body) throw new Error('WebDAV 旁文件无法读取');
      const stream = Readable.fromWeb(response.body as NodeReadableStream<Uint8Array>);
      const chunks: Buffer[] = [];
      let size = 0;
      try {
        for await (const chunk of stream) {
          size += chunk.length;
          if (size > limit) throw new Error('旁文件大小超过限制');
          chunks.push(Buffer.from(chunk));
        }
        return Buffer.concat(chunks, size);
      } finally {
        stream.destroy();
      }
    },
    async remove(track: StoredTrack) {
      const response = await request(track.path, 'HEAD');
      const etag = response.headers.get('etag');
      const indexedTag = strongEntityTag(track.webDavEtag);
      if (!etag || !/^"[^"]*"$/.test(etag) || (track.webDavEtag && indexedTag !== etag)) {
        throw new Error('无法确认 WebDAV 文件版本，请重新扫描后再删除');
      }
      const deleted = await request(track.path, 'DELETE', { headers: { 'If-Match': etag } });
      await deleted.body?.cancel();
    },
    async download(track: StoredTrack, target: string) {
      const indexedTag = strongEntityTag(track.webDavEtag);
      const response = await request(track.path, 'GET', {
        headers: indexedTag ? { 'If-Match': indexedTag } : {}, timeout: 120000,
      });
      if (!response.body) throw new Error('WebDAV 音频无法读取');
      await pipeline(Readable.fromWeb(response.body as NodeReadableStream<Uint8Array>), createWriteStream(target, { flags: 'wx' }));
      return response.headers.get('etag');
    },
    async replace(file: string, input: string, etag: string) {
      if (!/^"[^"]*"$/.test(etag)) throw new Error('服务器未提供可用于安全更新的文件版本');
      const { size } = await stat(input);
      const body = createReadStream(input);
      try {
        const response = await request(file, 'PUT', {
          body, headers: { 'If-Match': etag, 'Content-Length': String(size) }, timeout: 120000,
        });
        await response.body?.cancel();
      } finally { body.destroy(); }
    },
    async save(file: string, body: Buffer, type: string) {
      const response = await request(file, 'PUT', {
        body, headers: { 'If-None-Match': '*', 'Content-Type': type },
      });
      await response.body?.cancel();
    },
    async move(from: string, to: string) {
      const response = await request(from, 'MOVE', {
        headers: { Destination: fileRequest(connection, to).url.href, Overwrite: 'F' },
      });
      await response.body?.cancel();
    },
  };
}
