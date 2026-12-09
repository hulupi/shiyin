import { ref } from "vue";
import type { AlbumSearchResult } from "../../../backend/src/contracts";
import { reportError } from "../services/feedback";

export type CatalogFavorite =
  | ({ kind: "album" } & AlbumSearchResult)
  | { kind: "playlist"; platform: string; id: string; name: string; image?: string; author?: string; count?: number };

const storageKey = "shiyin.catalogFavorites";

export function catalogFavoriteKey(item: CatalogFavorite) {
  return JSON.stringify([item.kind, item.platform, item.id]);
}

function readFavorites(): CatalogFavorite[] {
  try {
    const items = JSON.parse(localStorage.getItem(storageKey) || "[]");
    return Array.isArray(items) ? items.filter(item =>
      (item?.kind === "album" || item?.kind === "playlist") &&
      typeof item.id === "string" && typeof item.platform === "string" &&
      typeof item.name === "string",
    ) : [];
  } catch {
    return [];
  }
}

export const catalogFavorites = ref(readFavorites());

export function toggleCatalogFavorite(item: CatalogFavorite) {
  const key = catalogFavoriteKey(item);
  const remaining = catalogFavorites.value.filter(saved => catalogFavoriteKey(saved) !== key);
  const next = remaining.length === catalogFavorites.value.length ? [item, ...remaining] : remaining;
  try {
    localStorage.setItem(storageKey, JSON.stringify(next));
    catalogFavorites.value = next;
  } catch (error) {
    reportError(error);
  }
}
