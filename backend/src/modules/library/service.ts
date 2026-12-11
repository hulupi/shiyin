import { access, realpath, readdir, stat, lstat, unlink } from 'node:fs/promises';
import { constants } from 'node:fs';
import path from 'node:path';
import { createHash, randomUUID } from 'node:crypto';
import { parseFile } from 'music-metadata';
import { state, save, findStorageDirectory, downloadDirectories, type StoredTrack } from '../../db/store.js';
import { recordActivityException } from '../sources/activity.js';
import type { ScanStatus } from '../../contracts.js';
import { loadSetting, saveSetting } from '../../db/database.js';
import { getWebDav, readWebDavTags, scanWebDav, webDavDirectoryId, webDavOrganizerFiles, webDavRoot } from './webdav.js';
import { correctReversedCopies, filenameIdentity } from './filename.js';
import { activeMusicDirectory, filesystemSource, musicSource, type MusicSource } from './source.js';
function audioVariants(file:string,size:number,metadata:Awaited<ReturnType<typeof parseFile>>){const format=path.extname(file).slice(1).toUpperCase();return [{quality:format==='FLAC'?(metadata.format.bitsPerSample&&metadata.format.bitsPerSample>16?'flac24bit':'flac'):'local',format,size,bitrate:metadata.format.bitrate?Math.round(metadata.format.bitrate/1000):undefined}];}
const extensions = new Set(['.mp3','.flac','.m4a','.aac','.wav','.ogg','.opus']);
export const scan: ScanStatus = { running: false, scanned: 0, failed: 0, errors: [] };
let scanSource: MusicSource = 'local';
const scanHistoryKey = (source: MusicSource) => 'musicScan:' + source;
export function musicScanStatus(source = musicSource()): ScanStatus {
  if (scan.running && scanSource === source) return scan;
  return loadSetting<ScanStatus>(scanHistoryKey(source), { running: false, scanned: 0, failed: 0, errors: [] });
}
let cancelled = false;
let scanController: AbortController | undefined;
let deletingFile = false;
export function within(root: string, file: string) { const relative = path.relative(root, file); return relative === '' || (!relative.startsWith('..' + path.sep) && relative !== '..' && !path.isAbsolute(relative)); }
export async function addDirectory(input: string, replaceId?: string) {
  if (!path.isAbsolute(input)) throw new Error('请输入 NAS 上的绝对目录路径');
  const directory = await realpath(input);
  await access(directory, constants.R_OK);
  if (!(await stat(directory)).isDirectory()) throw new Error('路径不是目录');
  if (scan.running || deletingFile) throw new Error('扫描或文件删除正在进行，请稍后重试');

  const previous = state.directories.find(item => item.id === replaceId);
  if (replaceId && !previous) throw new Error('音乐存储目录已变更，请刷新后重试');
  if (!replaceId && state.directories.some(item => filesystemSource(item.path) === filesystemSource(directory))) {
    throw new Error('此类型已有音乐存储目录，请编辑原有目录');
  }
  if (previous?.path === directory) return previous;

  const entry = { id: randomUUID(), path: directory, addedAt: new Date().toISOString() };
  const oldDirectories = state.directories;
  const oldTracks = state.tracks;
  state.directories = oldDirectories.map(item => item.id === replaceId ? entry : item);
  if (!previous) state.directories.push(entry);
  state.tracks = oldTracks.filter(track => track.directoryId !== replaceId);
  try {
    await save();
  } catch (error) {
    state.directories = oldDirectories;
    state.tracks = oldTracks;
    throw error;
  }
  return entry;
}
export async function authorizedFile(track: StoredTrack, lyric:boolean|'cover' = false) {
  const file = await realpath(lyric==='cover'?track.coverPath||'':lyric?track.lyricPath||'':track.path);
  let allowed = false;
  for (const directory of state.directories) { if (within(await realpath(directory.path).catch(() => '\0'), file)) allowed = true; }
  const downloadDirectory = downloadDirectories.find(directory => directory.id === track.directoryId);
  if (downloadDirectory && within(downloadDirectory.path, file)) allowed = true;
  if (!allowed || !(await stat(file)).isFile()) throw new Error('文件不存在或已取消目录授权');
  return file;
}
export function cancelScan() { cancelled = true; scanController?.abort(); }
interface DownloadIndexOptions {
  track?: Pick<StoredTrack, 'title' | 'artist' | 'album' | 'duration'>;
  onWarning?: (message: string) => void;
}
export async function indexDownloadedFile(file:string,directoryId:string,options:DownloadIndexOptions={}) {
  const directory=findStorageDirectory(directoryId);
  if(!directory||!within(directory.path,await realpath(file)))throw new Error('下载目录已取消授权');
  // Retry optional artwork parsing only; never replace a parse failure with cached metadata.
  // Keep filesystem and database errors outside this metadata-only fallback.
  let metadata: Awaited<ReturnType<typeof parseFile>>;
  try { metadata = await parseFile(file); }
  catch {
    metadata = await parseFile(file, { skipCovers: true });
    options.onWarning?.('音频已保存，部分内嵌信息无法读取，已使用歌曲信息入库');
  }
  const info=await stat(file);
  const base=file.slice(0,-path.extname(file).length);
  const lyricPath=await access(base+'.lrc').then(()=>base+'.lrc').catch(()=>undefined);
  let coverPath:string|undefined;for(const extension of ['jpg','png','webp','gif','avif'])if(await access(base+'.'+extension).then(()=>true).catch(()=>false)){coverPath=base+'.'+extension;break;}
  const fallback=filenameIdentity(path.basename(file,path.extname(file)));
  const id = createHash('sha256').update(file).digest('hex').slice(0, 24);
  const previous = state.tracks.find(item => item.id === id);
  const addedAt = previous ? previous.addedAt : Date.now();
  const track:StoredTrack={identityIndexed:true,id,addedAt,directoryId,path:file,title:metadata.common.title||options.track?.title||fallback.title,artist:metadata.common.artist||options.track?.artist||fallback.artist,album:metadata.common.album||options.track?.album||'未知专辑',duration:metadata.format.duration||options.track?.duration||0,format:path.extname(file).slice(1).toUpperCase(),size:info.size,audioVariants:audioVariants(file,info.size,metadata),modified:info.mtimeMs,hasCover:Boolean(coverPath||metadata.common.picture?.length),hasEmbeddedCover:Boolean(metadata.common.picture?.length),coverPath,lyricPath,hasLyrics:Boolean(lyricPath||metadata.common.lyrics?.length),hasEmbeddedLyrics:Boolean(metadata.common.lyrics?.length),available:true};
  state.tracks=state.tracks.filter(item=>item.id!==track.id);state.tracks.push(track);await save();return track;
}
export function lockLibraryFiles() {
  if (scan.running || deletingFile) throw new Error('音乐库正在处理文件');
  deletingFile = true;
  return () => { deletingFile = false; };
}
export function startScan() {
  if (scan.running || deletingFile) throw new Error('扫描或文件删除正在进行，请稍后重试');
  const source = musicSource();
  scanSource = source;
  cancelled = false;
  scanController = new AbortController();
  Object.assign(scan, { running: true, scanned: 0, failed: 0, errors: [], startedAt: new Date().toISOString(), finishedAt: undefined, directory: undefined, metadata: undefined });
  return run(source, scanController.signal).then(() => {
    if (cancelled) return false;
    if (scan.failed) recordActivityException('音乐库扫描异常', '有 ' + scan.failed + ' 项无法读取，已扫描 ' + scan.scanned + ' 首。请检查目录权限、文件是否存在及音频格式。');
    return true;
  }).catch(error => {
    scan.errors.push(String(error.message));
    recordActivityException('音乐库扫描中断', '扫描或索引保存失败，请检查音乐目录和应用数据目录后重新扫描。');
    return false;
  }).finally(() => {
    scan.running = false;
    scan.directory = undefined;
    scanController = undefined;
    scan.finishedAt = new Date().toISOString();
    if (!cancelled) {
      try { saveSetting(scanHistoryKey(source), scan); }
      catch (error) { console.error('无法保存扫描记录', error); }
    }
  });
}
async function run(source: MusicSource, signal: AbortSignal) {
  const addedAt = Date.now();
  const found = new Map<string, StoredTrack>();
  const initialTracks = new Set(state.tracks);
  const old = new Map(state.tracks.map(t => [t.path, t]));
  const unreadableFolders = new Set<string>();
  const unreadableFiles = new Set<string>();
  const unreadableWebDavFolders = new Set<string>();
  function failure(message: string) { scan.failed++; if (scan.errors.length < 50) scan.errors.push(message); }
  for (const directory of [...state.directories]) {
    if (!activeMusicDirectory(directory.id, source)) continue;
    if (cancelled) break;
    async function walk(folder: string) {
      const entries = await readdir(folder, { withFileTypes: true });
      const lyrics = new Map(entries.filter(e => e.isFile() && path.extname(e.name).toLowerCase() === '.lrc').map(e => [path.basename(e.name, path.extname(e.name)).toLowerCase(), path.join(folder, e.name)]));
      const covers=new Map(entries.filter(e=>e.isFile()&&['.jpg','.jpeg','.png','.webp','.gif','.avif'].includes(path.extname(e.name).toLowerCase())).map(e=>[path.basename(e.name,path.extname(e.name)).toLowerCase(),path.join(folder,e.name)]));
      for (const entry of entries) {
        if (cancelled) return;
        if (entry.name.startsWith('.') || entry.isSymbolicLink()) continue;
        const file = path.join(folder, entry.name);
        if (entry.isDirectory()) { try { await walk(file); } catch { unreadableFolders.add(file); failure('无法读取子目录：' + entry.name); } continue; }
        if (!entry.isFile() || !extensions.has(path.extname(file).toLowerCase()) || found.has(file)) continue;
        try {
          const info = await stat(file); const previous = old.get(file);
          const lyricPath = lyrics.get(path.basename(file, path.extname(file)).toLowerCase());
          const coverPath = covers.get(path.basename(file,path.extname(file)).toLowerCase());
          if (previous?.identityIndexed && previous.size === info.size && previous.modified === info.mtimeMs && previous.hasEmbeddedLyrics !== undefined && previous.hasEmbeddedCover !== undefined && previous.audioVariants !== undefined) { found.set(file, { ...previous, directoryId: directory.id, lyricPath, coverPath, hasCover:Boolean(coverPath||previous.hasEmbeddedCover), hasLyrics: Boolean(lyricPath) || Boolean(previous.hasEmbeddedLyrics), available: true }); }
          else {
            const metadata = await parseFile(file).catch((error: NodeJS.ErrnoException) => {
              if (error.syscall) throw error;
              failure('无法读取音频标签：' + entry.name);
              return undefined;
            });
            const extension = path.extname(file);
            const fallback = filenameIdentity(path.basename(file, extension));
            const verified = previous?.organizerIdentity;
            const playbackDuration = previous?.size === info.size && previous.modified === info.mtimeMs
              ? previous.playbackDuration : undefined;
            found.set(file, {
              id: previous?.id ?? createHash('sha256').update(file).digest('hex').slice(0, 24),
              directoryId: directory.id,
              addedAt: previous?.addedAt ?? addedAt,
              path: file,
              title: verified?.title || metadata?.common.title || fallback.title,
              artist: verified?.artist || metadata?.common.artist || fallback.artist,
              organizerIdentity: verified,
              identityIndexed: true,
              album: metadata?.common.album || '未知专辑',
              duration: metadata?.format.duration || playbackDuration || 0,
              playbackDuration,
              format: extension.slice(1).toUpperCase(),
              size: info.size,
              audioVariants: metadata ? audioVariants(file, info.size, metadata) : undefined,
              modified: info.mtimeMs,
              coverPath,
              lyricPath,
              hasCover: Boolean(coverPath || metadata?.common.picture?.length),
              hasLyrics: Boolean(lyricPath || metadata?.common.lyrics?.length),
              hasEmbeddedCover: metadata ? Boolean(metadata.common.picture?.length) : undefined,
              hasEmbeddedLyrics: metadata ? Boolean(metadata.common.lyrics?.length) : undefined,
              available: true,
            });
          }
          scan.scanned++;
        } catch (error) {
          if ((error as NodeJS.ErrnoException).code !== 'ENOENT') unreadableFiles.add(file);
          failure('无法读取音频：' + entry.name);
        }
      }
    }
    try { await access(directory.path, constants.R_OK); await walk(directory.path); }
    catch { unreadableFolders.add(directory.path); failure('目录暂不可用：' + directory.path); }
  }
  const webDav = getWebDav();
  if (webDav && source === 'webdav' && !cancelled) {
    const previousTracks = new Map(state.tracks.filter(track => track.directoryId === webDavDirectoryId).map(track => [track.path, track]));
    await scanWebDav(webDav, track => {
      const previous = previousTracks.get(track.path);
      if (previous) {
        track.id = previous.id;
        if (previous.organizerIdentity) Object.assign(track, previous.organizerIdentity, {
          organizerIdentity: previous.organizerIdentity,
        });
      }
      const sameFile = previous && previous.size === track.size &&
        (previous.webDavEtag && track.webDavEtag
          ? previous.webDavEtag === track.webDavEtag
          : previous.modified === track.modified && (track.modified > 0 || track.size > 0));
      if (sameFile && previous.playbackDuration) {
        track.duration = previous.playbackDuration;
        track.playbackDuration = previous.playbackDuration;
      }
      if (sameFile && previous.identityIndexed && previous.webDavTagged &&
          previous.hasEmbeddedCover !== undefined && previous.hasEmbeddedLyrics !== undefined) {
        Object.assign(track, {
          title: previous.title, artist: previous.artist, album: previous.album,
          duration: previous.duration, webDavTagged: true, identityIndexed: true,
          hasEmbeddedCover: previous.hasEmbeddedCover, hasEmbeddedLyrics: previous.hasEmbeddedLyrics,
          hasCover: Boolean(track.coverPath || previous.hasEmbeddedCover),
          hasLyrics: Boolean(track.lyricPath || previous.hasEmbeddedLyrics),
        });
      }
      track.addedAt = previous?.addedAt ?? addedAt;
      found.set(track.id, track);
      scan.scanned++;
    }, (folder, error) => {
      unreadableWebDavFolders.add(folder);
      const reason = error instanceof Error && error.name === 'TimeoutError' ? '（15 秒未响应）' : '';
      failure('无法读取 WebDAV 目录：' + folder + reason);
    }, signal, folder => { scan.directory = folder; });
    scan.directory = undefined;
  }
  if (cancelled) return;
  const retained = new Map<string, StoredTrack>();
  for (const previous of initialTracks) {
    if (cancelled) return;
    if (!activeMusicDirectory(previous.directoryId, source)) {
      retained.set(previous.id, previous);
      continue;
    }
    if (previous.directoryId === webDavDirectoryId) {
      if (webDav && !found.has(previous.id) && [...unreadableWebDavFolders].some(folder =>
        previous.path.startsWith(folder === '/' ? '/' : folder + '/'))) {
        retained.set(previous.id, { ...previous, available: false });
      }
      continue;
    }
    if (found.has(previous.path)) continue;
    const downloadDirectory = downloadDirectories.find(directory => directory.id === previous.directoryId);
    if (downloadDirectory) {
      const rootReadable = await access(downloadDirectory.path, constants.R_OK).then(() => true, () => false);
      try {
        await authorizedFile(previous);
        retained.set(previous.id, { ...previous, available: true });
      } catch (error) {
        if (!rootReadable || (error as NodeJS.ErrnoException).code !== 'ENOENT') {
          retained.set(previous.id, { ...previous, available: false });
        }
      }
    } else if (unreadableFiles.has(previous.path) ||
      [...unreadableFolders].some(folder => within(folder, previous.path))) {
      retained.set(previous.id, { ...previous, available: false });
    }
  }
  if (cancelled) return;
  const active = new Set([...state.directories, ...downloadDirectories].map(directory => directory.id));
  if (webDav) active.add(webDavDirectoryId);
  const indexed = new Map([...found.values(), ...retained.values()].map(track => [track.id, track]));
  // Prefer the records written by downloads that finished during this scan.
  for (const track of state.tracks) {
    if (!initialTracks.has(track)) indexed.set(track.id, track);
  }
  const tracks = [...indexed.values()].filter(track => active.has(track.directoryId));
  if (source !== 'webdav') correctReversedCopies(tracks.filter(track => activeMusicDirectory(track.directoryId, source)));
  state.tracks = tracks; await save();
  if (webDav && source === 'webdav' && !cancelled) {
    const pending = [...found.values()].filter(track => !track.webDavTagged);
    const progress = { done: 0, total: pending.length };
    scan.metadata = progress;
    let changed = false;
    for (let offset = 0; offset < pending.length && !cancelled; offset += 4) {
      await Promise.all(pending.slice(offset, offset + 4).map(async track => {
        try {
          const tags = await readWebDavTags(webDav, track, signal);
          Object.assign(track, tags, track.organizerIdentity, {
            duration: tags.duration || track.duration,
            hasCover: Boolean(track.coverPath || tags.hasEmbeddedCover),
            hasLyrics: Boolean(track.lyricPath || tags.hasEmbeddedLyrics),
          });
          changed = true;
          if (tags.hasEmbeddedCover === undefined) failure('无法确认 WebDAV 内嵌封面：' + path.posix.basename(track.path));
        } catch (error) {
          if (!cancelled) {
            const reason = (error as Error).name === 'TimeoutError' ? '读取超时' : (error as Error).message;
            failure('无法读取 WebDAV 音频标签：' + path.posix.basename(track.path) + '（' + reason + '）');
          }
        } finally {
          progress.done++;
        }
      }));
      if (changed && progress.done % 32 === 0) {
        await save();
        changed = false;
      }
    }
    const corrected = !cancelled && correctReversedCopies(tracks.filter(track => track.directoryId === webDavDirectoryId));
    if (changed || corrected) await save();
  }
}

// Only remove regular files inside an authorized music directory, never directories or links.
export async function deleteTrackFiles(id:string) {
  if(scan.running||deletingFile)throw new Error('请等待扫描或文件删除结束后重试');
  const track=state.tracks.find(item=>item.id===id);
  if(!track)throw new Error('歌曲不存在');
  const release = lockLibraryFiles();
  try {
    const warnings: string[] = [];
    if (track.directoryId === webDavDirectoryId) {
      const connection = getWebDav();
      const expectedId = connection && createHash('sha256')
        .update(webDavRoot(connection) + '\0' + track.path).digest('hex').slice(0, 24);
      if (!connection || !activeMusicDirectory(track.directoryId) || expectedId !== id) {
        throw new Error('WebDAV 目录已变更，请刷新曲库后重试');
      }
      await webDavOrganizerFiles(connection).remove(track);
    } else {
      const audio=await authorizedFile(track);
      if(!(await lstat(track.path)).isFile())throw new Error('不支持删除符号链接');
      const folder=path.dirname(audio),stem=path.basename(audio,path.extname(audio));
      const entries=await readdir(folder,{withFileTypes:true});
      const sideExtensions=new Set(['.lrc','.jpg','.jpeg','.png','.webp','.gif','.avif']);
      const sameStem=(name:string)=>path.basename(name,path.extname(name)).toLowerCase()===stem.toLowerCase();
      // Alternate encodings of the same song may share sidecar files, even when not indexed.
      const shared=entries.some(entry=>entry.isFile()&&sameStem(entry.name)&&extensions.has(path.extname(entry.name).toLowerCase())&&path.join(folder,entry.name)!==audio);
      const candidates=shared?[]:entries.filter(entry=>entry.isFile()&&sameStem(entry.name)&&sideExtensions.has(path.extname(entry.name).toLowerCase())).map(entry=>path.join(folder,entry.name));
      const sidecars:string[]=[];
      for(const file of candidates){
        const resolved=await realpath(file);
        if(!within(folder,resolved)||!(await lstat(file)).isFile())throw new Error('关联文件路径无效');
        const used=state.tracks.some(item=>item.id!==id&&[item.coverPath,item.lyricPath].some(value=>value&&path.resolve(value)===path.resolve(file)));
        if(!used)sidecars.push(file);
      }
      await unlink(audio); // If Windows denies removal of an open file, leave metadata and sidecars intact.
      for(const file of sidecars){try{await unlink(file);}catch(error){if((error as NodeJS.ErrnoException).code!=='ENOENT')warnings.push('未能删除关联文件：'+path.basename(file));}}
    }
    state.tracks=state.tracks.filter(item=>item.id!==id);
    state.favorites=state.favorites.filter(value=>value!==id);
    state.history=state.history.filter(value=>value!==id);
    await save();
    return {ok:true,warnings};
  } finally { release(); }
}
