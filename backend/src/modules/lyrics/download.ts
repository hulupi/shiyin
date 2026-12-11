import { sameCatalogSong } from '../catalog/match.js';
import { searchPlatform, type OnlineTrack } from '../catalog/service.js';
import { platforms } from '../sources/protocol.js';
import { getOnlineLyrics } from './online.js';

export async function getDownloadLyrics(track: OnlineTrack, signal?: AbortSignal, audioDuration?: number) {
  const original = await getOnlineLyrics(track, signal).catch(() => '');
  signal?.throwIfAborted();
  if (original) return original;

  const duration = audioDuration && audioDuration > 0 ? audioDuration : track.duration;
  if (!track.title.trim() || !track.artist.trim() || track.artist === '未知歌手' || !(duration > 0)) return '';
  const timeout = AbortSignal.timeout(25000);
  const fallback = signal ? AbortSignal.any([signal, timeout]) : timeout;
  const searchTimeout = AbortSignal.any([fallback, AbortSignal.timeout(10000)]);
  const keyword = (track.title + ' ' + track.artist).slice(0, 100);
  const searches = await Promise.allSettled(platforms.filter(platform => platform !== track.platform)
    .map(platform => searchPlatform(platform, keyword, 1, searchTimeout)));

  const album = track.album.normalize('NFKC').trim().toLowerCase();
  for (const result of searches) {
    if (fallback.aborted) break;
    if (result.status !== 'fulfilled') continue;
    const matches = result.value.tracks.filter(candidate =>
      sameCatalogSong(track, candidate) && candidate.duration > 0 && Math.abs(candidate.duration - duration) <= 3);
    const unique = [...new Map(matches.map(candidate => [candidate.id, candidate])).values()];
    const sameAlbum = album && album !== '未知专辑'
      ? unique.filter(candidate => candidate.album.normalize('NFKC').trim().toLowerCase() === album) : [];
    const candidates = sameAlbum.length ? sameAlbum : unique;
    if (candidates.length !== 1) continue;
    const text = await getOnlineLyrics(candidates[0], AbortSignal.any([fallback, AbortSignal.timeout(5000)])).catch(() => '');
    signal?.throwIfAborted();
    if (text) return text;
  }
  signal?.throwIfAborted();
  return '';
}
