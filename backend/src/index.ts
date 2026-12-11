import { deleteWebDavDuplicate, organizerOverview, organizerSettings, organizerStatus, saveOrganizerSettings, scheduleOrganizer, startOrganizer } from './modules/library/organizer.js';
import { recordPlaybackOutcome, sourceActivity } from './modules/sources/activity.js';
import express from 'express';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { chmodSync } from 'node:fs';
import { parseFile } from 'music-metadata';
import { state, save, publicTrack, dataDir, root } from './db/store.js';
import { deleteTrackFiles, addDirectory, authorizedFile, scan, startScan, cancelScan, musicScanStatus } from './modules/library/service.js';
import { lyrics } from './modules/lyrics/service.js';
import { playlistRouter, removeDeletedTrack } from './modules/playlists/service.js';
import { downloadRouter, cancelDirectoryDownloads, downloadOnFavorite } from './modules/downloads/service.js';
import { clearLocalBindings, onlineRouter, onlineTracks, publicOnlineTrack, getOnlineTrack, saveOnlineTrack } from './modules/playback/online.js';
import { discoverRouter } from './modules/catalog/discover-routes.js';
import { backupRouter } from './modules/backup.js';
import { chartsRouter } from './modules/catalog/charts-routes.js';
import { sameFavoriteSong, uniqueFavoriteIds } from './song-favorites.js';
import { loadSetting, saveIds, saveSetting } from './db/database.js';
import { getWebDav, saveWebDav, serveWebDav, validateWebDav, webDavDirectoryId, webDavRoot } from './modules/library/webdav.js';
import { activeMusicDirectory, filesystemSource, musicSource, setMusicSource } from './modules/library/source.js';
import { networkMusicCapabilities } from './config/network-music.js';
const favoriteSong = (id: string) => onlineTracks[id] ?? state.tracks.find(track => track.id === id);
const gatewayPrefix = process.env.SHIYIN_GATEWAY_PREFIX || '';
const socketPath = process.env.SHIYIN_SOCKET_PATH;
if (process.env.NODE_ENV === 'production' && (!socketPath || gatewayPrefix !== '/app/shiyin')) throw Error('Production requires the fnOS gateway and Unix Socket');
const app = express();
const desktopKey = process.env.SHIYIN_DESKTOP_KEY;
if (desktopKey) app.use((req,res,next) => {
  if (req.get('x-shiyin-desktop') !== desktopKey) return res.sendStatus(403);
  next();
});
if (gatewayPrefix) {
  app.use((req,res,next) => {
    if (req.path !== gatewayPrefix && !req.path.startsWith(gatewayPrefix + '/')) return res.sendStatus(404);
    if (!req.headers['x-trim-userid']) return res.sendStatus(401);
    if (req.path === gatewayPrefix) return res.redirect(308, gatewayPrefix + '/');
    req.url = req.url.slice(gatewayPrefix.length);
    next();
  });
}
app.disable('x-powered-by'); app.use('/api/sources/import', express.json({ limit: '7mb' }));
app.post('/api/playlists/import', express.json({ limit: '2mb' }));
app.use(express.json({ limit: '16kb' }));
app.use('/api', (req,res,next) => {
  const writes = !['GET','HEAD'].includes(req.method);
  // The fnOS gateway may rewrite Host. A custom header forces foreign browser
  // origins to preflight; this server deliberately does not enable CORS.
  if (writes && gatewayPrefix && (req.get('x-shiyin-request') !== '1' ||
      (req.get('sec-fetch-site') && !['same-origin','none'].includes(req.get('sec-fetch-site')!)))) {
    return res.status(403).json({ error: '请求来源无效，请刷新应用页面后重试' });
  }
  if (writes && req.headers.origin) {
    try {
      const origin = new URL(req.headers.origin);
      if (!['http:', 'https:'].includes(origin.protocol) || (!gatewayPrefix && origin.host !== req.headers.host)) {
        return res.status(403).json({ error: '请求来源无效，请从应用页面提交操作' });
      }
    } catch {
      return res.status(403).json({ error: '请求来源格式无效' });
    }
  }
  next();
});
app.use('/api', backupRouter);
app.use('/api', onlineRouter);
app.use('/api', playlistRouter);
app.use('/api', chartsRouter);
app.use('/api', discoverRouter);
app.use('/api', downloadRouter);
app.get('/api/library', (req,res) => {
  const unique = uniqueFavoriteIds(state.favorites, favoriteSong);
  if (unique.length !== state.favorites.length) {
    saveIds('favorites', unique);
    state.favorites = unique;
  }
  const onlineTracksList = Object.values(onlineTracks).map(publicOnlineTrack);
  if (req.query.onlineOnly !== '1') {
    const source = musicSource();
    const musicDirectoryConfigured = source === 'webdav' ? Boolean(getWebDav())
      : state.directories.some(directory => activeMusicDirectory(directory.id, source));
    return res.json({ ...state, tracks: state.tracks.filter(track => activeMusicDirectory(track.directoryId, source)).map(publicTrack), onlineTracks: onlineTracksList, scan: musicScanStatus(source), musicDirectoryConfigured });
  }
  const onlineIds = new Set(onlineTracksList.map(track => track.id));
  res.json({ directories: [], tracks: [], onlineTracks: onlineTracksList, favorites: state.favorites.filter(id => onlineIds.has(id)), history: state.history.filter(id => onlineIds.has(id)), scan: { running: false, scanned: 0, failed: 0, errors: [] } });
});
app.post('/api/directories', async (req,res) => { if(scan.running) return res.status(409).json({error:'请等待扫描结束'}); if(typeof req.body.path !== 'string') return res.status(400).json({error:'请输入目录'}); const entry = await addDirectory(req.body.path.trim()); startScan(); res.status(201).json(entry); });
app.put('/api/directories/:id', async (req, res) => {
  if (scan.running || organizerStatus.running) return res.status(409).json({ error: '请等待扫描或整理结束' });
  if (typeof req.body.path !== 'string') return res.status(400).json({ error: '请输入目录' });
  const entry = await addDirectory(req.body.path.trim(), req.params.id);
  if (entry.id !== req.params.id) cancelDirectoryDownloads(req.params.id);
  startScan();
  res.json(entry);
});
app.delete('/api/directories/:id', async (req,res) => { if(scan.running || organizerStatus.running) return res.status(409).json({error:'请先取消扫描并等待结束'}); cancelDirectoryDownloads(req.params.id); state.directories = state.directories.filter(d => d.id !== req.params.id); state.tracks = state.tracks.filter(t => t.directoryId !== req.params.id); await save(); res.json({ok:true}); });
app.get('/api/library/organizer/settings', (_req,res) => res.json(organizerSettings()));
app.put('/api/library/organizer/settings', (req,res) => res.json(saveOrganizerSettings(req.body)));
app.get('/api/library/organizer/overview', (_req,res) => res.json(organizerOverview()));
app.get('/api/library/organizer', (_req,res) => res.json(organizerStatus));
app.delete('/api/library/organizer/duplicates/:id', async (req,res) => {
  const result = await deleteWebDavDuplicate(req.params.id);
  await removeDeletedTrack(req.params.id);
  clearLocalBindings(req.params.id);
  res.json(result);
});
app.post('/api/library/organizer', (_req,res) => res.status(202).json(startOrganizer()));
app.post('/api/scan', (_req,res) => { startScan(); res.status(202).json(scan); });
app.post('/api/scan/cancel', (_req,res) => { cancelScan(); res.json({ok:true}); });
app.get('/api/music-source', (_req, res) => res.json({ source: musicSource(), ...networkMusicCapabilities }));
if (networkMusicCapabilities.webdav) {
  app.use(['/api/music-source', '/api/smb-directory', '/api/webdav'], (req, res, next) => {
    res.set('Cache-Control', 'private, no-store');
    if (req.method === 'POST' && req.get('x-shiyin-request') !== '1') {
      return res.status(403).json({ error: '请从拾音设置页面提交网络目录配置' });
    }
    next();
  });
  app.post('/api/music-source', (req, res) => {
    const source = req.body?.source;
    if (!['local', 'smb', 'webdav'].includes(source)) return res.status(400).json({ error: '无效的存储类型' });
    if (source === 'smb' && !networkMusicCapabilities.smb) return res.status(400).json({ error: '直接连接 SMB 需要 Windows 服务端' });
    if (scan.running || organizerStatus.running) return res.status(409).json({ error: '请等待扫描或整理结束' });
    setMusicSource(source);
    scheduleOrganizer();
    res.json({ source, scan: musicScanStatus(source) });
  });
  const smbConnectionKey = 'desktopSmbConnection';
  type SmbConnection = { host: string; username: string; password: string; directory: string; id: string };
  const smbConnection = () => loadSetting<SmbConnection | null>(smbConnectionKey, null);
  app.get('/api/smb-directory', (_req, res) => {
    if (!networkMusicCapabilities.smb) return res.sendStatus(404);
    const entry = state.directories.find(item => filesystemSource(item.path) === 'smb');
    if (!entry) return res.json(null);
    const saved = smbConnection();
    const [host, ...parts] = entry.path.split(/[\\/]/).filter(Boolean);
    res.json(saved?.id === entry.id ? {
      host: saved.host, username: saved.username, directory: saved.directory, hasPassword: Boolean(saved.password),
    } : { host, username: '', directory: '/' + parts.join('/'), hasPassword: false });
  });
  app.post('/api/smb-directory', async (req, res) => {
    if (!networkMusicCapabilities.smb) return res.status(400).json({ error: '直接连接 SMB 需要 Windows 服务端' });
    if (scan.running || organizerStatus.running) return res.status(409).json({ error: '请等待扫描或整理结束' });
    const { host, username, password, directory } = req.body ?? {};
    const previous = state.directories.find(item => filesystemSource(item.path) === 'smb');
    const saved = smbConnection();
    const savedPassword = saved && saved.id === previous?.id && saved.host === host && saved.username === username
      ? saved.password : '';
    const effectivePassword = password || savedPassword;
    const parts = typeof directory === 'string' ? directory.trim().split('/').filter(Boolean) : [];
    if (typeof host !== 'string' || !/^[a-z\d][a-z\d.-]*$/i.test(host) || !parts.length ||
        parts.some(part => ['.', '..'].includes(part) || /[\\:*?"<>|\x00-\x1f]/.test(part)) ||
        typeof username !== 'string' || typeof password !== 'string' || (password && !username) ||
        effectivePassword === '*' || (typeof effectivePassword === 'string' && effectivePassword.startsWith('/'))) {
      return res.status(400).json({ error: '请填写有效的 SMB 地址和目录，例如 /music' });
    }
    const share = '\\\\' + host + '\\' + parts[0];
    if (username) {
      try {
        await promisify(execFile)('net.exe', ['use', share, effectivePassword, '/user:' + username, '/persistent:no'],
          { windowsHide: true, timeout: 15000 });
      } catch {
        throw new Error('SMB 登录失败，请检查账号密码及 Windows 是否已使用其他账号连接此 NAS');
      }
    }
    const entry = await addDirectory(share + (parts.length > 1 ? '\\' + parts.slice(1).join('\\') : ''), previous?.id);
    saveSetting(smbConnectionKey, { host, username, password: effectivePassword, directory, id: entry.id });
    setMusicSource('smb');
    startScan();
    res.json(entry);
  });
  app.get('/api/webdav', (_req, res) => {
    const connection = getWebDav();
    res.json(connection ? { url: connection.url, directory: connection.directory ?? '', username: connection.username, hasPassword: Boolean(connection.password) } : null);
  });
  app.post('/api/webdav', async (req, res) => {
    if (scan.running || organizerStatus.running) return res.status(409).json({ error: '请等待扫描或整理结束' });
    const source = musicSource();
    const previous = getWebDav();
    const input = req.body;
    const password = !input?.password && input?.url === previous?.url && input?.username === previous?.username
      ? previous?.password : input?.password;
    const connection = input?.remove === true ? null : await validateWebDav({ ...input, password });
    if (scan.running || organizerStatus.running || musicSource() !== source || JSON.stringify(getWebDav()) !== JSON.stringify(previous)) {
      return res.status(409).json({ error: '音乐库正在更新，请稍后重试' });
    }
    if ((previous && webDavRoot(previous)) !== (connection && webDavRoot(connection))) {
      state.tracks = state.tracks.filter(track => track.directoryId !== webDavDirectoryId);
      await save();
    }
    saveWebDav(connection);
    if (connection) {
      setMusicSource('webdav');
      startScan();
    }
    res.json({ ok: true });
  });
}
app.post('/api/favorites/remove-batch',async(req,res)=>{
  const ids=req.body.trackIds;
  if(!Array.isArray(ids)||ids.length>200||ids.some(id=>typeof id!=='string'))return res.status(400).json({error:'无效的歌曲列表'});
  const selected=new Set(ids);
  state.favorites=state.favorites.filter(id=>!selected.has(id));
  await save();
  res.json(state.favorites);
});
app.post('/api/favorites/:id', async (req,res) => {
  const id = req.params.id;
  const track = state.tracks.some(item => item.id === id) ? undefined : getOnlineTrack(id);
  if (track) await saveOnlineTrack(track);
  const song = favoriteSong(id);
  const matching = new Set(state.favorites.filter(value => {
    const saved = favoriteSong(value);
    return value === id || (song && saved && sameFavoriteSong(saved, song));
  }));
  if (req.query.add === '1' && matching.size) return res.json(state.favorites);
  const added = matching.size === 0;
  state.favorites = added ? [...state.favorites,id] : state.favorites.filter(value => !matching.has(value));
  await save();
  const download = added && req.query.onlineOnly !== '1' ? await downloadOnFavorite(track) : undefined;
  res.json(req.query.feedback === '1' ? {favorites:state.favorites,download} : state.favorites);
});
app.post('/api/history/:id', async (req,res) => {
  const local = state.tracks.find(t => t.id === req.params.id);
  if (local) {
    if (req.body?.logPlayback === true)
      sourceActivity('playback', local, local.format).record('playing', { source: '本地文件', quality: local.format });
  } else {
    const track = getOnlineTrack(req.params.id);
    await saveOnlineTrack(track);
    recordPlaybackOutcome(track, req.body?.activityId, 'playing');
  }
  state.history = [req.params.id, ...state.history.filter(id => id !== req.params.id)].slice(0,1000);
  await save(); res.json(state.history);
});
app.delete('/api/history', async (_req,res) => { state.history=[]; await save(); res.json([]); });
app.delete('/api/tracks/:id/file',async(req,res)=>{if(organizerStatus.running)return res.status(409).json({error:'请等待文件整理结束'});const result=await deleteTrackFiles(req.params.id);await removeDeletedTrack(req.params.id);clearLocalBindings(req.params.id);res.json(result);});
app.post('/api/tracks/:id/playback-duration', async (req, res) => {
  const { duration, modified, size } = req.body ?? {};
  if (typeof duration !== 'number' || !Number.isFinite(duration) || duration <= 0) {
    return res.status(400).json({ error: '无效的播放时长' });
  }
  const track = state.tracks.find(item => item.id === req.params.id && item.available);
  if (!track) return res.status(404).json({ error: '歌曲不存在' });
  if (track.modified !== modified || track.size !== size) {
    return res.status(409).json({ error: '音频已更改，请重新播放' });
  }
  if (!(track.duration > 0)) {
    track.playbackDuration = duration;
    track.duration = duration;
    await save();
  }
  res.json({ duration: track.duration });
});
app.get('/api/tracks/:id/details',(req,res)=>{const track=state.tracks.find(item=>item.id===req.params.id);if(!track)return res.status(404).json({error:'歌曲不存在'});res.json({...publicTrack(track),fileLocation:track.path});});
app.get('/api/tracks/:id/download',async(req,res,next)=>{const track=state.tracks.find(item=>item.id===req.params.id);if(!track)return res.status(404).json({error:'歌曲不存在'});if(track.directoryId===webDavDirectoryId)return serveWebDav(track,'download',req,res);const file=await authorizedFile(track);
  const activity=sourceActivity('download',track,track.format);
  res.download(file,error=>{
    activity.record(error?'failed':'completed',{source:'本地文件',quality:track.format,format:track.format});
    if(error)next(error);
  });});
app.get('/api/tracks/:id/:action', async (req,res,next) => {
  const track = state.tracks.find(t => t.id === req.params.id); if(!track) return res.status(404).json({error:'歌曲不存在'});
  if(track.directoryId===webDavDirectoryId){
    if(!['audio','lyrics','cover'].includes(req.params.action)) return res.sendStatus(404);
    return serveWebDav(track,req.params.action,req,res);
  }
  const file = await authorizedFile(track);
  if(req.params.action === 'audio') { res.setHeader('Cache-Control','private, no-store'); return res.sendFile(file, error => { if(error) next(error); }); }
  if(req.params.action === 'lyrics') return res.json({ text: await lyrics(track) });
  if (req.params.action === 'cover') {
    if (track.coverPath) {
      const cover = await authorizedFile(track, 'cover').catch(() => undefined);
      if (cover) return res.sendFile(cover);
    }
    const metadata = await parseFile(file);
    const picture = metadata.common.picture?.[0];
    if (!picture) return res.sendStatus(404);
    return res.set('Content-Type', picture.format).set('Cache-Control', 'private, max-age=3600')
      .send(Buffer.from(picture.data));
  }
  res.sendStatus(404);
});
app.use(express.static(path.join(root,'frontend/dist')));
app.use((error: Error, _req: express.Request,res: express.Response,_next: express.NextFunction) => { console.error(error.message); if(!res.headersSent) res.status(400).json({error:error.name==='TimeoutError'?'音源请求超时，请重试':error.name==='AbortError'?'请求已取消':error.message || '请求失败'}); });
const port = Number(process.env.PORT || 3180); const host = process.env.HOST || '127.0.0.1';
export const server = socketPath
  ? app.listen(socketPath, () => { chmodSync(socketPath, 0o666); console.log('拾音: ' + socketPath); })
  : app.listen(port,host,() => console.log('拾音: http://' + host + ':' + port));
server.on('error', error => { console.error(error); process.exit(1); });
for (const signal of ['SIGTERM', 'SIGINT'] as const) process.on(signal, () => {
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(1), 10000).unref();
});
