<script setup lang="ts">
import { ref } from "vue";
import AppIcon from "./AppIcon.vue";
import { requestApi } from "../services/api";
import { navigate } from "../services/router";

const historyKey = "shiyin.searchHistory";
const limit = 10;
const keyword = ref("");
const open = ref(false);
const loading = ref(false);
const hotKeywords = ref<string[]>([]);
const recent = ref<string[]>(readHistory());

function readHistory() {
  try {
    const stored: unknown = JSON.parse(localStorage.getItem(historyKey) || "[]");
    if (Array.isArray(stored)) {
      return stored.filter((item): item is string => typeof item === "string" && !!item.trim()).slice(0, limit);
    }
  } catch {
    // Search remains available when local storage cannot be read.
  }
  return [];
}

function saveHistory(items: string[]) {
  recent.value = items;
  try {
    localStorage.setItem(historyKey, JSON.stringify(items));
  } catch {
    // Keep history for this session if local storage is unavailable.
  }
}

async function showPanel() {
  open.value = true;
  if (loading.value || hotKeywords.value.length) return;
  loading.value = true;
  try {
    const data = await requestApi("/catalog/hot-search");
    hotKeywords.value = data.keywords.slice(0, limit);
  } catch {
    hotKeywords.value = [];
  } finally {
    loading.value = false;
  }
}

function closeOnFocusOut(event: FocusEvent) {
  if (!(event.currentTarget as HTMLElement).contains(event.relatedTarget as Node | null)) {
    open.value = false;
  }
}

function search(text: string, platform?: string) {
  const q = text.trim();
  if (!q) return;
  keyword.value = q;
  saveHistory([q, ...recent.value.filter(item => item.toLowerCase() !== q.toLowerCase())].slice(0, limit));
  open.value = false;
  navigate("搜索", undefined, "", platform ? { q, platform } : { q });
}
</script>

<template>
  <div class="desktop-search" @focusout="closeOnFocusOut" @keydown.esc.stop="open = false">
    <form role="search" @submit.prevent="search(keyword)">
      <button type="submit" aria-label="搜索音乐"><AppIcon name="搜索" :size="17" /></button>
      <input v-model="keyword" type="search" aria-label="搜索音乐" placeholder="搜索音乐"
        autocomplete="off" @focus="showPanel" @click="!open && showPanel()" />
    </form>
    <div v-if="open" class="search-panel">
      <section aria-label="热门搜索">
        <h2>热门搜索</h2>
        <p v-if="loading">正在加载热搜…</p>
        <p v-else-if="!hotKeywords.length">暂无热搜</p>
        <ol v-else>
          <li v-for="text in hotKeywords" :key="text">
            <button type="button" @click="search(text, 'tx')">{{ text }}</button>
          </li>
        </ol>
      </section>
      <section aria-label="搜索历史">
        <div class="history-heading">
          <h2>搜索历史</h2>
          <button v-if="recent.length" type="button" @click="saveHistory([])">清空</button>
        </div>
        <p v-if="!recent.length">暂无搜索记录</p>
        <ul v-else>
          <li v-for="text in recent" :key="text"><button type="button" @click="search(text)">{{ text }}</button></li>
        </ul>
      </section>
    </div>
  </div>
</template>

<style scoped>
.desktop-search {
  position: relative;
  width: min(240px, 100%);
  min-width: 0;
}
form {
  display: flex;
  height: 32px;
  border-radius: 8px;
  background: var(--day-surface-soft);
}
form:focus-within { box-shadow: inset 0 0 0 1px var(--green); }
form :is(input, button):focus-visible { outline: none; }
input {
  flex: 1;
  min-width: 0;
  padding: 0 8px 0 0;
  border: 0;
  outline: none;
  background: transparent;
  color: var(--day-text);
  font: inherit;
}
button {
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: inherit;
  font: inherit;
  cursor: pointer;
}
form button { display: grid; place-items: center; width: 32px; }
.search-panel {
  position: absolute;
  z-index: 20;
  inset: calc(100% + 6px) auto auto 0;
  width: min(430px, calc(100vw - var(--sidebar-width) - 84px));
  max-height: calc(100dvh - 76px);
  overflow: auto;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  border: 1px solid var(--day-line);
  border-radius: 10px;
  background: var(--desktop-panel-background);
  color: var(--day-text);
  box-shadow: 0 8px 24px rgb(0 0 0 / 24%);
  font-size: 13px;
}
section { min-width: 0; padding: 10px; }
section + section { border-inline-start: 1px solid var(--day-line); }
h2 { margin: 0; font-size: 13px; }
section > h2, .history-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 28px;
  border-bottom: 1px solid var(--day-line);
}
ul, ol { margin: 4px 0 0; padding: 0; list-style: none; }
li button {
  display: block;
  width: 100%;
  padding: 6px 0;
  overflow: hidden;
  text-align: start;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.search-panel button:hover { background: var(--day-surface-soft); }
p, .history-heading button { color: var(--day-muted); }
</style>
