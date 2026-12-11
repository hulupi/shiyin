const normalize = (value: string) => value.normalize('NFKC').toLowerCase().replace(/\s+/g, '');
export const normalizeTitle = (value: string) => normalize(value).replace(/[‘’]/g, "'").replace(/[“”]/g, '"').replace(/[‐‑–—]/g, '-');
const normalizeArtist = (value: string) => value.normalize('NFKC').toLowerCase()
  .split(/\s*(?:[&,、;；]|\s+(?:and|feat\.?|ft\.?)\s+)\s*/i).map(normalize).filter(Boolean).sort().join(',');
export function sameCatalogSong(a: { title: string; artist: string }, b: { title: string; artist: string }) {
  return normalizeTitle(a.title) === normalizeTitle(b.title) && normalizeArtist(a.artist) === normalizeArtist(b.artist);
}

