<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from "vue";
import { ElDialog, ElDrawer } from "element-plus";
import "../styles/mobile-bottom-sheet.scss";

defineProps<{ width: string; alignCenter?: boolean }>();
const open = defineModel<boolean>();
const mobile = ref(false);
const viewport = window.matchMedia("(max-width: 700px)");
const syncViewport = () => { mobile.value = viewport.matches; };
syncViewport();
onMounted(() => viewport.addEventListener("change", syncViewport));
onUnmounted(() => viewport.removeEventListener("change", syncViewport));
const overlay = computed(() => mobile.value ? ElDrawer : ElDialog);
</script>

<template>
  <component
    :is="overlay"
    v-model="open"
    append-to-body
    v-bind="mobile
      ? { direction: 'btt', size: 'auto', class: 'mobile-bottom-sheet playlist-sheet' }
      : { width, alignCenter }"
  >
    <slot />
    <template v-if="$slots.footer" #footer><slot name="footer" /></template>
  </component>
</template>
