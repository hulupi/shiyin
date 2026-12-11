import { computed, ref, watch } from "vue";
import type { Track } from "../../../backend/src/contracts";
import { loadKuwoArtwork } from "../android/artwork";
import { androidFileUrl, loadAndroidCover } from "../android/smb";
import { trackCover } from "../services/music";
import { library } from "./library";
import { isAndroidOnline } from "../services/platform";

export function useTrackArtwork(track: () => Track | null, visible: () => boolean = () => true) {
  const direct = computed(() => {
    const item = track();
    if (!item || androidFileUrl(item.fileLocation)) return "";
    if (item.online) return trackCover(item);
    if (isAndroidOnline) return trackCover(item);
    if (!visible() || !item.available) return "";
    const version = encodeURIComponent(JSON.stringify([item.modified, item.hasCover, library.value.scan.finishedAt]));
    return trackCover(item) + "?v=" + version;
  });
  const fallback = ref("");
  const failed = ref<string[]>([]);
  const artwork = computed(() => {
    const url = direct.value && !failed.value.includes(direct.value) ? direct.value : fallback.value;
    return failed.value.includes(url) ? "" : url;
  });

  watch([() => track()?.id, direct], () => {
    fallback.value = "";
    failed.value = [];
  }, { flush: "sync" });

  watch([() => track()?.id, direct, failed, visible], ([id, initial, broken, shouldLoad], _old, onCleanup) => {
    if (!isAndroidOnline || !shouldLoad || !id?.startsWith("online:kw:") || (initial && !broken.includes(initial))) return;
    let cancelled = false;
    onCleanup(() => { cancelled = true; });
    void loadKuwoArtwork(id).then(url => {
      if (!cancelled) fallback.value = url;
    }).catch(() => {});
  }, { immediate: true });

  watch([() => track()?.fileLocation, () => track()?.modified, track, visible], ([path, modified, item, shouldLoad], _, onCleanup) => {
    const uri = androidFileUrl(path);
    if (!isAndroidOnline || !uri || !shouldLoad) return;
    if (uri.startsWith("shiyin-webdav://") && !item?.hasCover) return;
    let cancelled = false;
    onCleanup(() => { cancelled = true; });
    void loadAndroidCover(uri, modified).then(url => {
      if (!cancelled) fallback.value = url;
    });
  }, { immediate: true });

  function artworkError(event: Event) {
    const image = event.currentTarget as HTMLImageElement | null;
    if (artwork.value && image?.getAttribute("src") === artwork.value) failed.value = [...failed.value, artwork.value];
  }

  return { artwork, artworkError };
}
