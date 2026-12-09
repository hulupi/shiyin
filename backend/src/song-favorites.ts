type Song = { title: string; artist: string; duration: number };

function identity(song: Song) {
  const normalize = (text: string) => text.normalize("NFKC").toLowerCase().replace(/[\s、,&]/g, "");
  return JSON.stringify([normalize(song.title), normalize(song.artist)]);
}

export function sameFavoriteSong(a: Song, b: Song) {
  return a.duration > 0 && b.duration > 0 && Math.abs(a.duration - b.duration) < 4 &&
    Boolean(a.title.trim() && a.artist.trim()) && identity(a) === identity(b);
}

export function uniqueFavoriteIds(ids: string[], lookup: (id: string) => Song | undefined) {
  const seen = new Set<string>();
  const groups = new Map<string, Song[]>();
  return ids.filter(id => {
    if (seen.has(id)) return false;
    seen.add(id);
    const song = lookup(id);
    if (!song) return true;
    const key = identity(song);
    const group = groups.get(key) ?? [];
    if (group.some(previous => sameFavoriteSong(previous, song))) return false;
    group.push(song);
    groups.set(key, group);
    return true;
  });
}
