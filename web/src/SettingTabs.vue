<script setup lang="ts">
import Segments from "./Segments.vue";
defineProps<{ label: string; items: string[] }>();
const active = defineModel<string>({ required: true });
</script>

<template>
  <div class="list-tools setting-tabs">
    <Segments :label="label">
      <button
        v-for="name in items"
        :key="name"
        :aria-pressed="active === name"
        :class="{ active: active === name }"
        @click="active = name"
      >
        {{ name }}
      </button>
    </Segments>
    <div class="tool-end" v-if="$slots.default"><slot /></div>
  </div>
</template>

<style scoped>
.setting-tabs {
  padding-bottom: 16px;
  border-bottom: 1px solid var(--line);
  margin-bottom: 0;
}
.setting-tabs .tool-end {
  margin-inline-start: auto;
}
@media (max-width: 650px) {
  .setting-tabs .segments {
    flex-wrap: wrap;
  }
  .setting-tabs .segments button {
    flex: 1 0 auto;
  }
}
</style>
