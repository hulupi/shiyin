import { readFile } from 'node:fs/promises';
import { parseFile } from 'music-metadata';
import { embeddedLyrics } from './embedded.js';
import { authorizedFile } from '../library/service.js';
import type { StoredTrack } from '../../db/store.js';
export async function lyrics(track: StoredTrack) {
  if (track.lyricPath) { try { const bytes = await readFile(await authorizedFile(track, true)); try { return new TextDecoder('utf-8', { fatal: true }).decode(bytes); } catch { return new TextDecoder('gb18030').decode(bytes); } } catch { /* Try embedded lyrics. */ } }
  const metadata = await parseFile(await authorizedFile(track), { skipCovers: true });
  return embeddedLyrics(metadata.common.lyrics);
}
