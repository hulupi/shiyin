import type { IAudioMetadata } from 'music-metadata';

export function embeddedLyrics(embedded: NonNullable<IAudioMetadata['common']['lyrics']> = []) {
  // ID3 SYLT format 2 stores milliseconds; format 1 stores MPEG frames
  // and cannot be treated as a wall-clock timestamp without frame mapping.
  const synced = embedded.find(item => item.timeStampFormat === 2 && item.syncText?.some(line => Number.isFinite(line.timestamp)));
  if (synced) {
    return synced.syncText.filter(line => typeof line.timestamp === 'number' && Number.isFinite(line.timestamp) && line.timestamp >= 0).map(line => {
      const milliseconds = Math.round(line.timestamp!);
      const minutes = Math.floor(milliseconds / 60000);
      const seconds = Math.floor(milliseconds / 1000) % 60;
      const fraction = milliseconds % 1000;
      return `[${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}.${String(fraction).padStart(3, '0')}]${line.text.replace(/\r?\n/g, ' ')}`;
    }).join('\n');
  }
  return embedded.map(item => item.text || item.syncText?.map(line => line.text).join('\n') || '').join('\n');
}
