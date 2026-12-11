import { loadSetting, saveSetting } from '../../db/database.js';
import { state } from '../../db/store.js';
import { getWebDav, webDavDirectoryId } from './webdav.js';
import { networkMusicCapabilities } from '../../config/network-music.js';

export type MusicSource = 'local' | 'smb' | 'webdav';
export const isSmbPath = (path: string) => /^[\\/]{2}[^\\/]/.test(path);
export function filesystemSource(path: string) {
  return isSmbPath(path) ? 'smb' : 'local';
}
export function musicSource(): MusicSource {
  if (!networkMusicCapabilities.webdav) return 'local';
  const source = loadSetting<MusicSource>('musicSource',
    getWebDav() ? 'webdav' : filesystemSource(state.directories[0]?.path ?? ''));
  return source === 'smb' && !networkMusicCapabilities.smb ? 'local' : source;
}
export function setMusicSource(source: MusicSource) {
  saveSetting('musicSource', source);
}
export function activeMusicDirectory(id: string, source = musicSource()) {
  if (!networkMusicCapabilities.webdav) return true;
  if (id === webDavDirectoryId) return source === 'webdav';
  const directory = state.directories.find(item => item.id === id);
  return !directory || filesystemSource(directory.path) === source;
}
