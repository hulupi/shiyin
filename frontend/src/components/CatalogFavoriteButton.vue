<script setup lang="ts">
import { computed } from "vue";
import AppIcon from "./AppIcon.vue";
import { catalogFavoriteKey, catalogFavorites, toggleCatalogFavorite } from "../stores/catalogFavorites";
import type { CatalogFavorite } from "../stores/catalogFavorites";

const props = defineProps<{ item: CatalogFavorite }>();
const saved = computed(() => catalogFavorites.value.some(item => catalogFavoriteKey(item) === catalogFavoriteKey(props.item)));
</script>

<template>
  <el-button :aria-pressed="saved" @click="toggleCatalogFavorite(item)">
    <AppIcon name="heart" :size="15" :fill="saved ? 'currentColor' : 'none'" />
    {{ saved ? "已收藏" : "收藏" }}
  </el-button>
</template>
