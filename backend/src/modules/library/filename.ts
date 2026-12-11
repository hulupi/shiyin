import type { StoredTrack } from '../../db/store.js';

export function filenameIdentity(stem: string) {
  const parts = stem.split(/\s+-\s+/);
  if (parts.length === 1) return { title: stem, artist: '未知歌手' };
  const artist = parts.pop()!.trim();
  const title = parts.join(' - ').trim();
  return { title: title || stem, artist: artist || '未知歌手' };
}

const normalize = (value: string) => value.normalize('NFKC').toLowerCase().replace(/\s+/g, '');
const identityKey = (title: string, artist: string) => JSON.stringify([normalize(title), normalize(artist)]);

export function correctReversedCopies(tracks: StoredTrack[]) {
  const byIdentity = new Map<string, StoredTrack[]>();
  for (const track of tracks) {
    if (!track.available || track.artist === '未知歌手') continue;
    const key = identityKey(track.title, track.artist);
    const group = byIdentity.get(key);
    if (group) group.push(track);
    else byIdentity.set(key, [track]);
  }

  let changed = false;
  for (const track of tracks) {
    if (!track.available || track.organizerIdentity || track.artist === '未知歌手') continue;
    const artistField = track.artist.normalize('NFKC').trim();
    const withoutNumber = artistField.replace(/\s*\(\d+\)$|\s*[-_]\s*\d+$|\s*\d$/, '').trim();
    const wasNumbered = withoutNumber !== artistField;
    const reference = byIdentity.get(identityKey(withoutNumber, track.title))?.find(candidate =>
      candidate.id !== track.id && (wasNumbered || candidate.organizerIdentity) &&
      (track.duration <= 0 || candidate.duration <= 0 || Math.abs(track.duration - candidate.duration) <= 3));
    if (!reference) continue;
    track.organizerIdentity = { title: reference.title, artist: reference.artist };
    Object.assign(track, track.organizerIdentity);
    changed = true;
  }
  return changed;
}
