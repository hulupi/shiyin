import { computed, ref, shallowRef } from "vue";

import { isAndroidOnline } from "./platform";

const defaultPage = isAndroidOnline ? "榜单" : "本地音乐";
const unavailable = new Set(isAndroidOnline ? ["本地音乐", "下载管理"] : []);

export const routeNames: Record<string, string> = {
  首页: "home",
  搜索: "search",
  榜单: "charts",
  发现歌单: "discover",
  本地音乐: "library",
  我的收藏: "favorites",
  我的歌单: "playlists",
  下载管理: "downloads",
  播放历史: "history",
  设置: "settings",
};
function readRoute() {
  const url = new URL(
    window.location.hash.slice(1) || "/" + routeNames[defaultPage],
    window.location.origin,
  );
  const parts = url.pathname
    .split("/")
    .filter(Boolean)
    .map((part) => {
      try {
        return decodeURIComponent(part);
      } catch {
        return part;
      }
    });
  const matchedPage =
    Object.keys(routeNames).find((key) => routeNames[key] === parts[0]) ||
    defaultPage;
  const page = unavailable.has(matchedPage) ? defaultPage : matchedPage;
  return {
    page,
    platform: parts[1] || "wy",
    id: (page === "我的歌单" ? parts[1] : parts[2]) || "",
    query: Object.fromEntries(url.searchParams),
  };
}
export const route = ref(readRoute());
const canGoBackInHistory = ref(false);
export const searchDetailBack = shallowRef<() => void>();
export const canGoBack = computed(() => Boolean(searchDetailBack.value) || canGoBackInHistory.value);
const rememberedPages = new Set(["榜单", "发现歌单", "我的歌单"]);
const lastRoutes = new Map<string, ReturnType<typeof readRoute>>();

function directoryRoute(detail: ReturnType<typeof readRoute>) {
  const query = Object.fromEntries(
    ["q", "sort", "category"].filter(key => key in detail.query).map(key => [key, detail.query[key]]),
  );
  return { ...detail, id: "", query };
}

function syncRoute() {
  const next = readRoute();
  canGoBackInHistory.value = !isAndroidOnline && Boolean(window.history.state?.shiyinRouteBack || next.id);
  if (rememberedPages.has(next.page)) {
    const rememberDirectory = isAndroidOnline || next.page === "榜单" || next.page === "发现歌单";
    lastRoutes.set(next.page, rememberDirectory && next.id ? directoryRoute(next) : next);
  }
  route.value = next;
}

syncRoute();
export function navigate(
  page: string,
  platform = "wy",
  id = "",
  query: Record<string, string> = {},
  replace = false,
) {
  if (unavailable.has(page) || !routeNames[page]) page = defaultPage;
  const path = routeNames[page];
  const detail = ["榜单", "发现歌单"].includes(page)
    ? "/" +
      encodeURIComponent(platform) +
      (id ? "/" + encodeURIComponent(id) : "")
    : page === "我的歌单" && id
      ? "/" + encodeURIComponent(id)
      : "";
  const search = new URLSearchParams(query).toString();
  const hash = "#/" + path + detail + (search ? "?" + search : "");
  if (window.location.hash === hash) return;
  if (replace || isAndroidOnline) {
    window.history.replaceState(window.history.state, "", hash);
  } else {
    window.history.pushState({ shiyinRouteBack: true }, "", hash);
  }
  syncRoute();
}

export function goBack() {
  if (searchDetailBack.value) {
    searchDetailBack.value();
    return true;
  }
  if (!canGoBackInHistory.value) return false;
  if (window.history.state?.shiyinRouteBack) {
    window.history.back();
  } else {
    const { page, platform, query } = directoryRoute(route.value);
    navigate(page, platform, "", query, true);
  }
  return true;
}

export function backFromDetailRoute() {
  return Boolean(route.value.id) && goBack();
}

export function backFromAndroidDetail() {
  const current = route.value;
  if (!current.id || !rememberedPages.has(current.page)) return false;
  const { page, platform, query } = directoryRoute(current);
  navigate(page, platform, "", query, true);
  return true;
}

window.addEventListener("hashchange", syncRoute);
window.addEventListener("popstate", syncRoute);
if (!window.location.hash) navigate(defaultPage, "wy", "", {}, true);
export const currentPage = computed({
  get: () => route.value.page,
  set: (page: string) => {
    const last = lastRoutes.get(page);
    if (last) navigate(page, last.platform, last.id, last.query);
    else navigate(page);
  },
});
