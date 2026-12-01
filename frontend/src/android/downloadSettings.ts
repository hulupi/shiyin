import { read, write } from "./storage";

const defaults = {
  quality: "flac24bit",
  filenameFormat: "title-artist" as "title-artist" | "artist-title",
  saveLyrics: true,
  embedMetadata: true,
};

export function readAndroidDownloadSettings() {
  return { ...defaults, ...read("downloadSettings", defaults) };
}

export function writeAndroidDownloadSettings({ quality, filenameFormat, saveLyrics, embedMetadata }: typeof defaults) {
  write("downloadSettings", { quality, filenameFormat, saveLyrics, embedMetadata });
}
