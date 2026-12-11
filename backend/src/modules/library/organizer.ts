import { chmod, link, lstat, mkdtemp, open, readdir, rename, rmdir, stat, unlink } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';
import path from 'node:path';
import { tmpdir } from 'node:os';
import { imageSize } from 'image-size';
import { createReadStream } from 'node:fs';
import { parseStream } from 'music-metadata';
import { loadSetting, saveSetting } from '../../db/database.js';
import { save, state } from '../../db/store.js';
import { normalizeTitle, sameCatalogSong } from '../catalog/match.js';
import { getOnlineCover } from '../catalog/cover.js';
import { cacheCatalogTracks, searchPlatform } from '../catalog/service.js';
import { saveSidecars, type DownloadAssets } from '../downloads/enrich.js';
import { embedTags, flacPreambleOffset } from '../downloads/tags.js';
import { platforms } from '../sources/protocol.js';
import { getOnlineLyrics } from '../lyrics/online.js';
import { authorizedFile, lockLibraryFiles, startScan } from './service.js';
import { filenameIdentity } from './filename.js';
import { filesystemSource, musicSource } from './source.js';
import { getWebDav, webDavDirectoryId, webDavOrganizerFiles } from './webdav.js';

export const organizerDefaults = {
  online: true, naming: 'keep', sidecars: true, embed: false, automatic: false, interval: 30,
};
export function organizerSettings() {
  return loadSetting('libraryOrganizer', organizerDefaults);
}
export function saveOrganizerSettings(input: Record<string, unknown>) {
  const interval = Number(input?.interval);
  if (!Number.isInteger(interval) || interval < 5 || interval > 86400 ||
      !['keep', 'title', 'artist'].includes(String(input?.naming)) ||
      !['online', 'sidecars', 'embed', 'automatic'].every(key => typeof input?.[key] === 'boolean')) {
    throw new Error('整理设置无效，监听间隔应为 5 至 86400 秒');
  }
  saveSetting('libraryOrganizer', {
    interval, naming: input.naming, online: input.online, sidecars: input.sidecars,
    embed: input.embed, automatic: input.automatic,
  });
  scheduleOrganizer();
  return organizerSettings();
}

export const organizerStatus = { running: false, completed: 0, total: 0, checked: 0, updated: 0, incomplete: 0, errors: [] as string[], changes: [] as { id: string; title: string; path: string; actions: string[] }[] };
const normalize = (value: string) => value.normalize('NFKC').toLowerCase().replace(/\s+/g, '');
const sideExtensions = new Set(['.lrc', '.jpg', '.jpeg', '.png', '.webp', '.gif', '.avif']);
type LocalTrack = typeof state.tracks[number];

async function renameTrack(track: LocalTrack, file: string, stem: string) {
  const ext = path.extname(file);
  const oldStem = path.basename(file, ext);
  if (oldStem.toLowerCase() === stem.toLowerCase()) return file;
  const folder = path.dirname(file);
  const entries = await readdir(folder, { withFileTypes: true });
  const sidecars = entries.filter(entry => entry.isFile() &&
    path.basename(entry.name, path.extname(entry.name)).toLowerCase() === oldStem.toLowerCase() &&
    sideExtensions.has(path.extname(entry.name).toLowerCase()));
  if (sidecars.length && state.tracks.some(other => other.id !== track.id &&
      other.path.slice(0, -path.extname(other.path).length).toLowerCase() === file.slice(0, -ext.length).toLowerCase())) {
    throw new Error('多个音频共用旁文件，已跳过重命名');
  }
  const target = path.join(folder, stem + ext);
  if (entries.some(entry => path.basename(entry.name, path.extname(entry.name)).toLowerCase() === stem.toLowerCase())) {
    throw new Error('目标名称已存在，已跳过重命名');
  }
  const moves = [[file, target], ...sidecars.map(entry => [
    path.join(folder, entry.name), path.join(folder, stem + path.extname(entry.name)),
  ])];
  const linked: string[][] = [];
  try {
    for (const [from, to] of moves) {
      await link(from, to);
      linked.push([from, to]);
    }
  } catch (error) {
    await Promise.allSettled(linked.map(([, to]) => unlink(to)));
    throw error;
  }
  const removed: string[][] = [];
  try {
    for (const [from, to] of moves) {
      await unlink(from);
      removed.push([from, to]);
    }
  } catch (error) {
    for (const [from, to] of removed) await link(to, from);
    await Promise.allSettled(linked.map(([, to]) => unlink(to)));
    throw error;
  }
  track.path = target;
  for (const key of ['lyricPath', 'coverPath'] as const) {
    track[key] = moves.find(([from]) => from === track[key])?.[1];
  }
  await save();
  return target;
}

function canVerifyIdentity(track: LocalTrack) {
  if (track.organizerIdentity) return false;
  const filePath = track.directoryId === webDavDirectoryId ? path.posix : path;
  const name = filePath.basename(track.path, filePath.extname(track.path));
  const { title, artist } = filenameIdentity(name);
  return artist !== '未知歌手' && (
    (normalize(track.title) === normalize(title) && normalize(track.artist) === normalize(artist)) ||
    (normalize(track.title) === normalize(artist) && normalize(track.artist) === normalize(title))
  );
}

async function readOrganizerAudio(file: string, mimeType?: string) {
  const size = (await stat(file)).size;
  if (!mimeType) {
    const handle = await open(file, 'r');
    try {
      if (await flacPreambleOffset(handle) !== undefined) mimeType = 'audio/flac';
    } finally {
      await handle.close();
    }
  }
  const stream = createReadStream(file);
  try {
    return await parseStream(stream, { size, mimeType }, { skipPostHeaders: true });
  } finally {
    stream.destroy();
  }
}

async function readOrganizerSidecar(track: LocalTrack, kind: true | 'cover', limit: number, remote?: RemoteFiles) {
  if (remote) return remote.read((kind === true ? track.lyricPath : track.coverPath)!, limit);
  const handle = await open(await authorizedFile(track, kind), 'r');
  try {
    const bytes = Buffer.alloc(limit + 1);
    const { bytesRead } = await handle.read(bytes);
    if (bytesRead > limit) throw new Error('旁文件大小超过限制');
    return bytes.subarray(0, bytesRead);
  } finally {
    await handle.close();
  }
}

async function organizeTrack(track: LocalTrack, settings: typeof organizerDefaults) {
  const remote = track.directoryId === webDavDirectoryId;
  const connection = remote ? getWebDav() : null;
  if (remote && !connection) throw new Error('WebDAV 目录未连接');
  const remoteFiles = connection ? webDavOrganizerFiles(connection) : undefined;
  let file = remote ? track.path : await authorizedFile(track);
  const originalPath = file;
  const original = remote ? undefined : await stat(file);
  const filePath = remote ? path.posix : path;
  const assets: DownloadAssets = {
    lyrics: '', warnings: [], embeddedLyrics: !!track.hasEmbeddedLyrics, embeddedCover: !!track.hasEmbeddedCover,
  };
  const wantLyrics = !track.hasLyrics;
  const wantCover = !track.hasCover;
  const useLyricFile = settings.embed && track.hasEmbeddedLyrics !== true && !!track.lyricPath;
  const useCoverFile = settings.embed && track.hasEmbeddedCover !== true && !!track.coverPath;
  if (useLyricFile) {
    try {
      const bytes = await readOrganizerSidecar(track, true, 1024 * 1024, remoteFiles);
      try { assets.lyrics = new TextDecoder('utf-8', { fatal: true }).decode(bytes).trim(); }
      catch { assets.lyrics = new TextDecoder('gb18030').decode(bytes).trim(); }
      if (!assets.lyrics) throw new Error('歌词文件为空');
    } catch (error) {
      assets.warnings.push('无法使用现有 LRC：' + (error as Error).message);
    }
  }
  if (useCoverFile) {
    try {
      const bytes = await readOrganizerSidecar(track, 'cover', 8 * 1024 * 1024, remoteFiles);
      const { type } = imageSize(bytes);
      const mime = type === 'jpg' ? 'image/jpeg' : 'image/' + type;
      if (!['image/jpeg', 'image/png', 'image/webp', 'image/gif', 'image/avif'].includes(mime)) {
        throw new Error('无法识别支持的封面格式');
      }
      assets.cover = { bytes, type: mime };
    } catch (error) {
      assets.warnings.push('无法使用现有封面：' + (error as Error).message);
    }
  }
  let matchedTitle = track.title;
  let matchedArtist = track.artist;
  let identityConfirmed = false;
  let lyricsMatched = false;
  let lyricsAmbiguous = false;
  let coverMatched = false;
  let searchesAnswered = 0;
  const hasDuration = Number.isFinite(track.duration) && track.duration > 0;
  const mayBeReversed = canVerifyIdentity(track);
  const wantsAssets = (settings.sidecars || settings.embed) && (wantLyrics || wantCover);
  if (settings.online && (wantsAssets || mayBeReversed) &&
      track.artist !== '未知歌手') {
    const signal = AbortSignal.timeout(25000);
    const search = (title: string, artist: string) => {
      const deadline = AbortSignal.any([signal, AbortSignal.timeout(12000)]);
      return Promise.allSettled(platforms.map(platform =>
        searchPlatform(platform, (title + ' ' + artist).slice(0, 100), 1, deadline)));
    };
    let searches = await search(track.title, track.artist);
    type SearchResult = Awaited<ReturnType<typeof searchPlatform>>;
    const matchesIdentity = (candidate: SearchResult['tracks'][number], title: string, artist: string) =>
      sameCatalogSong(candidate, { title, artist });
    const hasMatch = (title: string, artist: string) => searches.some(result =>
      result.status === 'fulfilled' && result.value.tracks.some(candidate => matchesIdentity(candidate, title, artist)));
    const hasKnownIdentity = () => hasMatch(track.title, track.artist) ||
      (mayBeReversed && hasMatch(track.artist, track.title));
    if (mayBeReversed && !hasKnownIdentity() && !signal.aborted) {
      searches = [...searches, ...await search(track.artist, track.title)];
    }
    if (mayBeReversed && !hasMatch(track.title, track.artist) && hasMatch(track.artist, track.title)) {
      matchedTitle = track.artist;
      matchedArtist = track.title;
    }

    const matchingByPlatform = new Map<string, SearchResult['tracks']>();
    for (const result of searches) {
      if (result.status !== 'fulfilled') continue;
      searchesAnswered++;
      for (const candidate of result.value.tracks) {
        if (!matchesIdentity(candidate, matchedTitle, matchedArtist)) continue;
        const group = matchingByPlatform.get(candidate.platform) ?? [];
        if (!group.some(existing => existing.id === candidate.id)) group.push(candidate);
        matchingByPlatform.set(candidate.platform, group);
      }
    }
    const sameAlbum = (candidate: SearchResult['tracks'][number]) => track.album !== '未知专辑' &&
      normalize(candidate.album) === normalize(track.album);
    const allMatches = [...matchingByPlatform.values()].flat();
    identityConfirmed = mayBeReversed && allMatches.length > 0;
    const hasAlbumMatch = allMatches.some(sameAlbum);
    const eligible = hasAlbumMatch ? allMatches.filter(sameAlbum) : allMatches;
    const durations = eligible.filter(candidate => candidate.duration > 0).map(candidate => candidate.duration);
    const albums = new Set(eligible.filter(candidate => candidate.album && candidate.album !== '未知专辑')
      .map(candidate => normalize(candidate.album)));
    const conflictingVersions = !hasDuration &&
      (albums.size > 1 || (durations.length > 1 && Math.max(...durations) - Math.min(...durations) > 3));
    for (const matches of matchingByPlatform.values()) {
      const timedMatches = matches.filter(candidate => hasDuration
        ? candidate.duration > 0 && Math.abs(candidate.duration - track.duration) <= 3
        : !hasAlbumMatch || sameAlbum(candidate));
      const timedAlbumMatches = timedMatches.filter(sameAlbum);
      const lyricCandidates = timedAlbumMatches.length ? timedAlbumMatches : timedMatches;
      const lyricCandidate = wantsAssets && wantLyrics && !assets.lyrics && !conflictingVersions && lyricCandidates.length === 1
        ? lyricCandidates[0] : undefined;
      if (wantLyrics && (conflictingVersions || lyricCandidates.length > 1)) lyricsAmbiguous = true;
      const coverCandidate = wantsAssets && wantCover && !assets.cover ? (matches.find(sameAlbum) ?? matches[0]) : undefined;

      if (lyricCandidate) lyricsMatched = true;
      if (coverCandidate) {
        coverMatched = true;
        cacheCatalogTracks([coverCandidate]);
      }
      const [lyrics, cover] = await Promise.allSettled([
        lyricCandidate ? getOnlineLyrics(lyricCandidate, AbortSignal.timeout(10000)) : Promise.resolve(''),
        coverCandidate ? getOnlineCover(coverCandidate.id, { matchDuration: false }) : Promise.resolve(undefined),
      ]);
      if (lyrics.status === 'fulfilled' && lyrics.value) assets.lyrics = lyrics.value;
      if (cover.status === 'fulfilled' && cover.value) assets.cover = cover.value;
      if ((!wantLyrics || assets.lyrics) && (!wantCover || assets.cover)) break;
    }
  }
  if ((wantLyrics && !assets.lyrics) || (wantCover && !assets.cover)) {
    const missing = [wantLyrics && !assets.lyrics && '歌词', wantCover && !assets.cover && '封面'].filter(Boolean).join('和');
    if (!settings.online) assets.warnings.push('在线刮削已关闭，未补' + missing);
    else if (!settings.sidecars && !settings.embed) assets.warnings.push('请开启旁文件保存或内嵌，才能写入' + missing);
    else if (track.artist === '未知歌手') {
      assets.warnings.push((remote && !track.webDavTagged ? 'WebDAV 音频标签读取失败，' : '') + '缺少可用的歌手，无法匹配' + missing);
    } else {
      if (wantLyrics && !assets.lyrics) {
        if (!searchesAnswered) assets.warnings.push('在线平台搜索均未成功，未补歌词');
        else if (lyricsMatched) assets.warnings.push('已匹配歌曲，但在线平台未返回可用的歌词');
        else if (lyricsAmbiguous) assets.warnings.push(hasDuration ? '有多个歌词匹配版本，未补歌词' : '音频时长未知，找到多个可能的歌词版本');
        else assets.warnings.push(hasDuration ? '未找到歌名、歌手和时长均匹配的歌词版本' : '未找到歌名和歌手均匹配的歌词');
      }
      if (wantCover && !assets.cover) {
        if (!searchesAnswered) assets.warnings.push('在线平台搜索均未成功，未补封面');
        else if (coverMatched) assets.warnings.push('已匹配歌曲，但在线平台未返回可用的封面');
        else assets.warnings.push('未找到歌名和歌手均匹配的封面');
      }
    }
  }
  if (original) {
    const current = await lstat(file);
    if (!current.isFile() || current.ino !== original.ino || current.size !== original.size ||
        current.mtimeMs !== original.mtimeMs) throw new Error('文件已变化，请重新整理');
  }

  if (settings.naming !== 'keep' && track.artist !== '未知歌手' && (!remote || track.webDavTagged || matchedTitle !== track.title)) {
    const tags = matchedTitle !== track.title
      ? { title: matchedTitle, artist: matchedArtist }
      : remote ? track : (await readOrganizerAudio(file)).common;
    if (tags.title && tags.artist) {
      const names = settings.naming === 'title' ? [tags.title, tags.artist] : [tags.artist, tags.title];
      const stem = names.map(name => name.replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').trim()).join('-').replace(/\.+$/, '');
      if (stem && !stem.startsWith('.') && Buffer.byteLength(stem) <= 240) {
        try {
          file = remoteFiles
            ? await renameWebDav(track, stem, remoteFiles)
            : await renameTrack(track, file, stem);
        } catch (error) {
          assets.warnings.push('重命名失败：' + (error as Error).message);
        }
      }
    }
  }

  let embedLyrics = track.hasEmbeddedLyrics !== true ? assets.lyrics : '';
  let embedCover = track.hasEmbeddedCover !== true ? assets.cover : undefined;
  if (settings.embed && (embedLyrics || embedCover)) {
    const stage = remoteFiles ? await mkdtemp(path.join(tmpdir(), 'shiyin-organize-')) : undefined;
    const input = stage ? path.join(stage, 'audio') : file;
    const temporary = path.join(stage ?? path.dirname(file), '.shiyin-organize-' + randomUUID() + '.part');
    try {
      const etag = remoteFiles ? await remoteFiles.download(track, input) : null;
      if (remoteFiles && !etag) throw new Error('服务器未提供文件版本');
      const { common, format } = await readOrganizerAudio(input);
      const extension = format.container === 'FLAC' ? 'flac' : /^MPEG (?:1|2|2\.5) Layer 3$/.test(format.codec ?? '') ? 'mp3' : undefined;
      if (!extension) throw new Error(`实际音频格式为 ${format.codec || format.container || '未知格式'}，仅支持 MP3 和 FLAC 内嵌`);
      assets.embeddedLyrics = Boolean(common.lyrics?.length);
      assets.embeddedCover = Boolean(common.picture?.length);
      if (assets.embeddedLyrics) embedLyrics = '';
      if (assets.embeddedCover) embedCover = undefined;
      if (embedLyrics || embedCover) {
        await embedTags(input, temporary, extension, { ...track, title: matchedTitle, artist: matchedArtist }, embedLyrics, embedCover, AbortSignal.timeout(120000));
        const verified = await readOrganizerAudio(temporary, extension === 'flac' ? 'audio/flac' : 'audio/mpeg');
        if (!verified.format.codec || (embedLyrics && !verified.common.lyrics?.length) ||
            (embedCover && !verified.common.picture?.length)) throw new Error('写入后校验失败');
        if (remoteFiles && etag) {
          await remoteFiles.replace(file, temporary, etag);
        } else if (original) {
          const latest = await lstat(file);
          if (!latest.isFile() || latest.ino !== original.ino || latest.mtimeMs !== original.mtimeMs ||
              latest.size !== original.size) throw new Error('文件已变化');
          await chmod(temporary, original.mode & 0o777);
          await rename(temporary, file);
        }
        assets.embeddedLyrics = !!verified.common.lyrics?.length;
        assets.embeddedCover = !!verified.common.picture?.length;
      }
    } catch (error) {
      assets.warnings.push('内嵌失败：' + (error as Error).message);
    } finally {
      await unlink(temporary).catch(() => {});
      if (stage) {
        await unlink(input).catch(() => {});
        await rmdir(stage).catch(() => {});
      }
    }
  }
  const newAssets = {
    ...assets,
    lyrics: wantLyrics && !assets.embeddedLyrics ? assets.lyrics : '',
    cover: wantCover && !assets.embeddedCover ? assets.cover : undefined,
  };
  const sidecars = settings.sidecars
    ? await (remoteFiles ? saveWebDavSidecars(file, newAssets, remoteFiles) : saveSidecars(file, newAssets))
    : { lyricPath: undefined, coverPath: undefined };
  const actions: string[] = [];
  if (identityConfirmed) {
    if (matchedTitle !== track.title || matchedArtist !== track.artist) actions.push('已校正歌名和歌手');
    track.organizerIdentity = { title: matchedTitle, artist: matchedArtist };
    Object.assign(track, track.organizerIdentity);
    await save();
  }
  if (file !== originalPath) actions.push('已重命名');
  if (embedLyrics && assets.embeddedLyrics) actions.push('已内嵌歌词');
  if (embedCover && assets.embeddedCover) actions.push('已内嵌封面');
  if (sidecars.lyricPath) actions.push('已保存同名 LRC');
  if (sidecars.coverPath) actions.push('已保存同名封面');
  if (wantLyrics && assets.lyrics && !assets.embeddedLyrics && !sidecars.lyricPath) assets.warnings.push('已取得歌词，未能写入文件');
  if (wantCover && assets.cover && !assets.embeddedCover && !sidecars.coverPath) assets.warnings.push('已取得封面，未能写入文件');
  return {
    actions,
    path: file,
    title: matchedTitle,
    updated: actions.length > 0,
    incomplete: assets.warnings.length > 0 || (wantLyrics && !assets.embeddedLyrics && !sidecars.lyricPath) ||
      (wantCover && !assets.embeddedCover && !sidecars.coverPath),
    warnings: assets.warnings,
  };
}

type RemoteFiles = ReturnType<typeof webDavOrganizerFiles>;

async function saveWebDavSidecars(file: string, assets: DownloadAssets, remote: RemoteFiles) {
  const base = file.slice(0, -path.posix.extname(file).length);
  const result: { lyricPath?: string; coverPath?: string } = {};
  async function saveAsset(key: 'lyricPath' | 'coverPath', target: string, bytes: Buffer, type: string) {
    try {
      await remote.save(target, bytes, type);
      result[key] = target;
    } catch (error) {
      assets.warnings.push((error as Error).message + ' · ' + target);
    }
  }
  if (assets.lyrics && !assets.embeddedLyrics) {
    await saveAsset('lyricPath', base + '.lrc', Buffer.from(assets.lyrics + '\n'), 'text/plain; charset=utf-8');
  }
  if (assets.cover && !assets.embeddedCover) {
    const extension = assets.cover.type === 'image/jpeg' ? 'jpg' : assets.cover.type.split('/')[1];
    if (sideExtensions.has('.' + extension)) {
      await saveAsset('coverPath', base + '.' + extension, assets.cover.bytes, assets.cover.type);
    }
  }
  return result;
}

async function renameWebDav(track: LocalTrack, stem: string, remote: RemoteFiles) {
  const ext = path.posix.extname(track.path);
  const base = path.posix.join(path.posix.dirname(track.path), stem);
  const currentBase = track.path.slice(0, -ext.length);
  if (base.toLowerCase() === currentBase.toLowerCase()) return track.path;
  const siblings = state.tracks.filter(other => other.directoryId === track.directoryId && other.id !== track.id);
  if (siblings.some(other => [currentBase, base].some(value => value.toLowerCase() ===
      other.path.slice(0, -path.posix.extname(other.path).length).toLowerCase()))) {
    throw new Error('目标名称已使用或旁文件由多首歌曲共用');
  }
  const target = base + ext;
  const moves = [[track.path, target]];
  for (const sidecar of [track.lyricPath, track.coverPath]) {
    if (sidecar) moves.push([sidecar, base + path.posix.extname(sidecar)]);
  }
  const completed: string[][] = [];
  try {
    for (const [from, to] of moves) {
      await remote.move(from, to);
      completed.push([from, to]);
    }
  } catch (error) {
    const rollback = await Promise.allSettled(completed.reverse().map(([from, to]) => remote.move(to, from)));
    if (rollback.some(result => result.status === 'rejected')) throw new Error('WebDAV 重命名回滚失败，请检查相关文件路径');
    throw error;
  }
  track.path = target;
  track.webDavEtag = undefined;
  for (const key of ['lyricPath', 'coverPath'] as const) {
    track[key] = moves.find(([from]) => from === track[key])?.[1];
  }
  await save();
  return target;
}

function sourceTracks(source = musicSource()) {
  const directories = new Set(source === 'webdav'
    ? [webDavDirectoryId]
    : state.directories.filter(directory => filesystemSource(directory.path) === source).map(directory => directory.id));
  return state.tracks.filter(track => track.available && directories.has(track.directoryId));
}

export function organizerOverview() {
  const tracks = sourceTracks();
  const byTitle = new Map<string, LocalTrack[]>();
  for (const track of tracks) {
    const title = normalizeTitle(track.title);
    if (!title) continue;
    const group = byTitle.get(title);
    if (group) group.push(track);
    else byTitle.set(title, [track]);
  }
  const duplicates = [...byTitle.values()].filter(group => group.length > 1).map(group =>
    group.map(({ id, directoryId, title, artist, album, duration, format, size, path }) =>
      ({ id, directoryId, title, artist, album, duration, format, size, path })),
  );
  const settings = organizerSettings();
  const durationProbes = settings.online && (settings.sidecars || settings.embed)
    ? tracks.filter(track => !(track.duration > 0) && !track.hasLyrics && track.artist !== '未知歌手')
      .map(({ id, modified, size }) => ({ id, modified, size }))
    : [];
  return {
    total: tracks.length,
    durationProbes,
    missingCover: tracks.filter(track => !track.hasCover && track.hasEmbeddedCover !== true).length,
    missingLyrics: tracks.filter(track => !track.hasLyrics && track.hasEmbeddedLyrics !== true).length,
    unreadableTags: tracks.filter(track => track.hasEmbeddedCover === undefined || track.hasEmbeddedLyrics === undefined)
      .map(({ id, title, path, coverPath, lyricPath }) => ({ id, title, path, hasCoverSidecar: !!coverPath, hasLyricSidecar: !!lyricPath })),
    duplicates,
  };
}
export async function deleteWebDavDuplicate(id: string) {
  if (musicSource() !== 'webdav' || organizerStatus.running) throw new Error('请在 WebDAV 整理面板删除重复项');
  const release = lockLibraryFiles();
  try {
    const track = sourceTracks().find(track => track.id === id);
    const connection = getWebDav();
    if (!track || !connection || !organizerOverview().duplicates.some(group => group.some(track => track.id === id))) {
      throw new Error('该文件已不在重复组中，请刷新后重试');
    }
    await webDavOrganizerFiles(connection).remove(track);
    state.tracks = state.tracks.filter(track => track.id !== id);
    state.favorites = state.favorites.filter(value => value !== id);
    state.history = state.history.filter(value => value !== id);
    await save();
    return { ok: true };
  } finally {
    release();
  }
}

export function startOrganizer(incremental = false) {
  if (organizerStatus.running) throw new Error('正在整理音乐');
  const source = musicSource();
  const scan = startScan();
  Object.assign(organizerStatus, { running: true, total: 0, checked: 0, updated: 0, incomplete: 0, errors: [], changes: [] });
  const report = (message: string) => {
    if (organizerStatus.errors.length < 30) organizerStatus.errors.push(message);
  };
  void (async () => {
    const settings = organizerSettings();
    const fingerprint = (track: LocalTrack) => JSON.stringify([
      track.path, track.modified, track.size, track.lyricPath, track.coverPath,
    ]);
    const before = new Map(sourceTracks(source).map(track => [track.id, fingerprint(track)]));
    if (!(await scan)) throw new Error('扫描已取消或中断');
    if (musicSource() !== source) throw new Error('音乐来源已切换，请重新整理');
    const release = lockLibraryFiles();
    try {
      const tracks = sourceTracks(source);
      organizerStatus.total = tracks.length;
      for (const track of tracks) {
        if (incremental && before.get(track.id) === fingerprint(track)) continue;
        const needsEmbedding = settings.embed &&
          ((track.lyricPath && track.hasEmbeddedLyrics !== true) || (track.coverPath && track.hasEmbeddedCover !== true));
        if (settings.naming === 'keep' && track.hasCover && track.hasLyrics && !needsEmbedding && !(settings.online && canVerifyIdentity(track))) continue;
        organizerStatus.checked++;
        try {
          const result = await organizeTrack(track, settings);
          if (result.updated) {
            organizerStatus.updated++;
            organizerStatus.changes.push({ id: track.id, title: result.title, path: result.path, actions: result.actions });
          }
          if (result.incomplete && !result.warnings.length) report(track.title + '：仍缺歌词或封面');
          if (result.incomplete) organizerStatus.incomplete++;
          for (const warning of result.warnings) report(result.title + '：' + warning);
        } catch (error) {
          organizerStatus.incomplete++;
          report(track.title + '：' + (error as Error).message);
        }
      }
    } finally {
      release();
      if (organizerStatus.updated) await startScan();
    }
  })().catch(error => report(error.message)).finally(() => { organizerStatus.running = false; organizerStatus.completed++; });
  return organizerStatus;
}

let timer: ReturnType<typeof setTimeout> | undefined;
export function scheduleOrganizer() {
  clearTimeout(timer);
  const settings = organizerSettings();
  if (!settings.automatic) return;
  const source = musicSource();
  timer = setTimeout(() => {
    const configured = source === "webdav" ? !!getWebDav() : state.directories.some(directory => filesystemSource(directory.path) === source);
    if (configured && source === musicSource() && !organizerStatus.running) {
      try { startOrganizer(true); } catch { /* Retry after the active library operation. */ }
    }
    scheduleOrganizer();
  }, settings.interval * 1000);
  timer.unref();
}
scheduleOrganizer();
