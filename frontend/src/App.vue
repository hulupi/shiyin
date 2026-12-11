<script setup lang="ts">
import { App as NativeApp } from "@capacitor/app";
import { onAndroidFavoritesChanged } from "./android/favorites";
import {
  computed,
  defineAsyncComponent,
  h,
  onMounted,
  onUnmounted,
  provide,
  ref,
  watch,
} from "vue";
import type { Component } from "vue";
import type { Track } from "../../backend/src/contracts";
import { backFromAndroidDetail, canGoBack, currentPage, goBack, routeNames } from "./services/router";

import {
  library,
  preferredQuality,
  singleSourceFallback,
  refreshLibrary,
  toggleFavorite,
} from "./stores/library";
import { requestApi } from "./services/api";
import { notify, reportError } from "./services/feedback";
import { isAndroidOnline } from "./services/platform";
import { androidFileUrl, restoreAndroidMusic, startAndroidAutomaticOrganizer } from "./android/smb";
import AppSidebar from "./components/AppSidebar.vue";
import AppIcon from "./components/AppIcon.vue";
import DesktopSearch from "./components/DesktopSearch.vue";
import AppTheme from "./components/AppTheme.vue";
import { mobileMenuOpen, mobileMenuCoverage } from "./stores/theme";
import MusicPlayer from "./components/MusicPlayer.vue";
import { pausePlaybackKey } from "./stores/playbackControl";

const page = currentPage;
let menuFrame = 0;
function sampleMenuCoverage() {
  const drawer = document.querySelector(".mobile-navigation-drawer");
  const rect = drawer?.getBoundingClientRect();
  mobileMenuCoverage.value = rect?.width ? {
    width: Math.max(0, Math.min(rect.right, rect.width)),
    fullWidth: rect.width,
  } : null;
}
function stopMenuTracking() {
  cancelAnimationFrame(menuFrame);
  menuFrame = 0;
}
function trackMenuTransition() {
  stopMenuTracking();
  if (!isAndroidOnline) return;
  function frame() {
    sampleMenuCoverage();
    menuFrame = requestAnimationFrame(frame);
  }
  menuFrame = requestAnimationFrame(frame);
}
function finishMenuTransition() {
  stopMenuTracking();
  if (isAndroidOnline && mobileMenuOpen.value) sampleMenuCoverage();
  else mobileMenuCoverage.value = null;
}
onUnmounted(() => {
  stopMenuTracking();
  mobileMenuCoverage.value = null;
});
if (isAndroidOnline) {
  let subscription: ReturnType<typeof NativeApp.addListener> | undefined;
  let favoritesSubscription: ReturnType<typeof onAndroidFavoritesChanged> | undefined;
  const refreshFavoritesOnResume = () => { if (!document.hidden) void refreshLibrary(); };
  onMounted(() => {
    subscription = NativeApp.addListener("backButton", () => {
      if (mobileMenuOpen.value) {
        mobileMenuOpen.value = false;
        return;
      }
      if (!backFromAndroidDetail()) void NativeApp.minimizeApp().catch(reportError);
    });
    void subscription.catch(reportError);
    favoritesSubscription = onAndroidFavoritesChanged(() => { void refreshLibrary(); });
    void favoritesSubscription.catch(reportError);
    document.addEventListener("visibilitychange", refreshFavoritesOnResume);
  });
  onUnmounted(() => {
    void subscription?.then(handle => handle.remove()).catch(() => {});
    void favoritesSubscription?.then(handle => handle.remove()).catch(() => {});
    document.removeEventListener("visibilitychange", refreshFavoritesOnResume);
  });
}
const mobileViewport = window.matchMedia("(max-width: 700px)");
const isMobile = ref(mobileViewport.matches);
provide("isMobileViewport", isMobile);
function updateViewport() {
  isMobile.value = mobileViewport.matches;
  mobileMenuOpen.value = false;
  if (!isMobile.value) finishMenuTransition();
}
onMounted(() => mobileViewport.addEventListener("change", updateViewport));
onUnmounted(() => mobileViewport.removeEventListener("change", updateViewport));
const pages = Object.fromEntries(
  Object.entries(import.meta.glob<{ default: Component }>("./pages/*.vue")).map(
    ([path, loader]) => [
      path.split("/").pop()!.replace(".vue", ""),
      defineAsyncComponent({
        loader,
        delay: 0,
        timeout: 15000,
        loadingComponent: {
          render: () => h("p", { class: "page-load-status", role: "status" }, "正在打开页面…"),
        },
        errorComponent: {
          render: () => h("p", { class: "page-load-status", role: "alert" }, [
            "页面加载失败。请重新加载应用后再试。",
            h("button", { type: "button", onClick: () => window.location.reload() }, "重新加载"),
          ]),
        },
      }),
    ],
  ),
);
const routeComponent = computed(() => pages[routeNames[page.value]]);
const current = ref<Track | null>(null),
  playing = ref(false);
const player = ref<InstanceType<typeof MusicPlayer>>();
provide(pausePlaybackKey, () => player.value?.pause());
watch(page, () => { mobileMenuOpen.value = false; });
function play(track: Track, list: Track[]) {
  if (!isAndroidOnline || track.online || androidFileUrl(track.fileLocation)) {
    player.value?.play(track, isAndroidOnline ? list.filter(item => item.online || androidFileUrl(item.fileLocation)) : list);
  }
}
function enqueue(track: Track, next = false) {
  if (!isAndroidOnline || track.online || androidFileUrl(track.fileLocation)) player.value?.enqueue(track, next);
}
let timer: ReturnType<typeof setInterval>;
let stopAndroidOrganizer: (() => void) | undefined;
onMounted(async () => {
  if (isAndroidOnline) {
    void restoreAndroidMusic();
    stopAndroidOrganizer = startAndroidAutomaticOrganizer();
  }
  await Promise.all([
    refreshLibrary(),
    requestApi("/sources/settings")
      .then((settings) => {
        preferredQuality.value = settings.quality;
        singleSourceFallback.value = settings.singleSource === true;
      })
      .catch(reportError),
  ]);
  timer = setInterval(() => {
    if (library.value.scan.running) void refreshLibrary();
  }, 1200);
});
onUnmounted(() => {
  stopAndroidOrganizer?.();
  clearInterval(timer);
});
</script>
<template>
  <AppTheme />
  <div class="app-shell">
    <AppSidebar v-if="!isMobile" />
    <header v-if="!isMobile" class="desktop-header">
      <button type="button" aria-label="返回上一页" title="返回上一页" :disabled="!canGoBack" @click="goBack">
        <AppIcon name="back" :size="21" />
      </button>
      <DesktopSearch />
    </header>
    <header v-if="isMobile" class="mobile-header">
      <button class="menu-toggle" aria-label="打开菜单" :aria-expanded="mobileMenuOpen" aria-controls="mobile-navigation" @click="mobileMenuOpen = true">
        <AppIcon name="menu" :size="22" />
      </button>
      <template v-if="page === '首页'">
        <AppIcon name="music" :size="24" /><b>拾音</b>
      </template>
      <b v-else>{{ page }}</b>
    </header>
    <el-drawer v-if="isMobile" v-model="mobileMenuOpen" direction="ltr" size="min(270px, 80vw)" :with-header="false" class="mobile-navigation-drawer" modal-class="mobile-navigation-overlay" append-to-body aria-label="导航菜单" @open="trackMenuTransition" @close="trackMenuTransition" @opened="finishMenuTransition" @closed="finishMenuTransition">
      <AppSidebar id="mobile-navigation" mobile-drawer @navigate="mobileMenuOpen = false" />
    </el-drawer>
    <main>
      <KeepAlive
        :include="['search', 'charts', 'discover', 'favorites', 'playlists', 'downloads']"
      >
        <component
          :is="routeComponent"
          :key="page"
          :current-id="current?.id"
          :playing="playing"
          :favorite-ids="library.favorites"
          @play="play"
          @favorite="toggleFavorite"
          @enqueue="enqueue"
          @notify="notify"
          @navigate="page = $event"
        />
      </KeepAlive>
    </main>
    <MusicPlayer
      ref="player"
      @current="current = $event"
      @playing="playing = $event"
    />
  </div>
</template>

<style scoped lang="scss">
.app-shell {
  display: grid;
  grid-template-columns: var(--sidebar-width) minmax(0, 1fr);
  grid-template-rows: minmax(0, 1fr);
  height: 100dvh;
  overflow: hidden;
  background: var(--el-bg-color-page);
}

:global(html.android .app-shell) {
  box-sizing: border-box;
  height: calc(100dvh - var(--player-safe-top, 0px) - var(--player-safe-bottom, 0px));
  margin-top: var(--player-safe-top, 0px);
  margin-inline: var(--player-safe-left, 0px) var(--player-safe-right, 0px);
}

.app-shell > main {
  position: relative;
  margin: 0;
  height: 100%;
  min-height: 0;
  min-width: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

:global(.page-load-status) {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 24px;
  color: var(--day-muted, #8eaa98);
}
.mobile-header {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 16px;
}
.desktop-header {
  display: none;
}
.mobile-header > .app-icon { color: var(--green); }
.menu-toggle {
  display: grid;
  place-items: center;
  width: 36px;
  height: 40px;
  margin-inline-start: calc(var(--mobile-header-icon-inset) - 16px);
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--day-text, #dcebe1);
  cursor: pointer;
}
.menu-toggle:focus-visible { outline: 2px solid var(--green); }
:global(.mobile-navigation-overlay.el-overlay) { background-color: rgb(0 0 0 / 45%); }
:global(.mobile-navigation-drawer.el-drawer) { background: var(--sidebar-surface); }
:global(.mobile-navigation-drawer .el-drawer__body) {
  padding: var(--app-safe-top) 0 var(--app-safe-bottom);
}
:global(:root) {
  --app-safe-top: max(env(safe-area-inset-top, 0px), var(--safe-area-inset-top, 0px));
  --app-safe-bottom: max(env(safe-area-inset-bottom, 0px), var(--safe-area-inset-bottom, 0px));
}
:global(html.android) {
  --app-safe-top: var(--player-safe-top, 0px);
  --app-safe-bottom: var(--player-safe-bottom, 0px);
}
:global(html.android body) {
  background: linear-gradient(
    to bottom,
    var(--el-bg-color-page) 0 calc(100% - var(--app-safe-bottom)),
    var(--android-player-background, var(--el-bg-color-page)) 0
  );
}
@media (max-width: 700px) {
  .app-shell {
    box-sizing: border-box;
    padding-top: var(--app-safe-top);
    --mobile-header-height: 53px;
    --mobile-header-icon-inset: 8px;
    grid-template-columns: minmax(0, 1fr);
    grid-template-rows: var(--mobile-header-height) minmax(0, 1fr);
  }
  :global(html.android .app-shell) {
    padding-top: 0;
  }
  :global(.app-shell:has(> main .has-detail-toolbar)) {
    grid-template-rows: minmax(0, 1fr);
  }
  :global(.app-shell:has(> main .has-detail-toolbar) > .mobile-header) {
    display: none;
  }
  .app-shell > :deep(main:has(.route-page)) {
    padding-bottom: 0;
  }
}
@media (min-width: 701px) {
  .app-shell {
    grid-template-rows: 56px minmax(0, 1fr) auto;
    column-gap: 4px;
    padding: 12px 12px 12px 0;
    box-sizing: border-box;
    background: var(--desktop-shell-background);
  }

  .app-shell > .sidebar {
    grid-row: 1 / -1;
    background: var(--desktop-shell-background);
  }

  .app-shell > main {
    grid-area: 2 / 2;
    border-radius: 0 0 8px 8px;
    background: var(--desktop-panel-background);
  }

  .desktop-header {
    grid-area: 1 / 2;
    display: flex;
    align-items: center;
    gap: 12px;
    padding-inline: 22px;
    border-radius: 8px 8px 0 0;
    background: var(--desktop-panel-background);
    color: var(--day-muted);
  }

  .desktop-header > button {
    display: grid;
    place-items: center;
    width: 32px;
    height: 32px;
    padding: 0;
    border: 0;
    border-radius: 6px;
    color: inherit;
    background: transparent;
    cursor: pointer;
  }

  .desktop-header > button:disabled {
    opacity: 0.4;
    cursor: default;
  }

  main :deep(.playlist-detail-actions),
  main :deep(.search-detail-actions) {
    align-items: center;
    gap: 10px;
    margin-top: 16px;
  }

  main :deep(.playlist-detail-actions .el-button),
  main :deep(.search-detail-actions .el-button),
  main :deep(.chart-detail-copy .chart-play-all.el-button),
  main :deep(.detail-summary .detail-play-all.el-button) {
    min-width: 110px;
    width: auto;
    height: 32px;
    min-height: 32px;
    padding: 0 14px;
    border-radius: 999px;
  }

  main :deep(.playlist-detail-actions .el-button:not(.primary)),
  main :deep(.search-detail-actions .el-button:not(.primary)) {
    border-color: transparent;
    background: var(--day-surface-soft);
  }
}
</style>
