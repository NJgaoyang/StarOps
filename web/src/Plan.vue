<script setup lang="ts">
import { computed, ref, watch, onMounted, onUnmounted, nextTick } from "vue";
import Segments from "./Segments.vue";
import Table from "./Table.vue";
import { Maximize2, ZoomIn, ZoomOut } from "lucide-vue-next";
const props = defineProps<{ plan: any; focus?: string }>();
const mode = ref("图形"),
  chosen = ref(""),
  fold = ref<string[]>([]),
  zoom = ref(1),
  full = ref(false);
const root = ref<HTMLElement>();
function escape(e: KeyboardEvent) {
  if (e.key === "Escape" && full.value) {
    e.stopImmediatePropagation();
    full.value = false;
  }
}
onMounted(() => window.addEventListener("keydown", escape, true));
onUnmounted(() => window.removeEventListener("keydown", escape, true));
const parent = (id: string) =>
  props.plan.edges.find((e: any) => e.from === id)?.to;
function ancestors(id: string) {
  let path: string[] = [];
  while (parent(id) && !path.includes(parent(id))) {
    id = parent(id);
    path.push(id);
  }
  return path;
}
const visible = computed(() =>
  props.plan.nodes.filter(
    (n: any) => !ancestors(n.id).some((k) => fold.value.includes(k)),
  ),
);
const node = computed(() =>
  props.plan.nodes.find((n: any) => n.id === chosen.value),
);
function select(id: string) {
  chosen.value = id;
  nextTick(() =>
    Array.from(
      root.value?.querySelectorAll<HTMLElement>("[data-operator]") || [],
    )
      .find((el) => el.dataset.operator === id)
      ?.scrollIntoView({ block: "center" }),
  );
  fold.value = fold.value.filter((k) => !ancestors(id).includes(k));
}
watch(
  () => props.focus,
  (k) => {
    if (k) {
      select(k);
      mode.value = "图形";
    }
  },
  { immediate: true },
);
async function fit() {
  fold.value = [];
  zoom.value = 1;
  await nextTick();
  const tree = root.value?.querySelector<HTMLElement>(".tree");
  if (tree && tree.scrollWidth)
    zoom.value = Math.max(
      0.35,
      Math.min(1, tree.clientWidth / tree.scrollWidth),
    );
}
function toggle(k: string) {
  fold.value = fold.value.includes(k)
    ? fold.value.filter((a) => a !== k)
    : [...fold.value, k];
}
</script>
<template>
  <section class="plan-view" ref="root" :class="{ fullscreen: full }">
    <div class="head">
      <h2>执行计划 · {{ plan.kind }}</h2>
      <div class="row">
        <Segments label="执行计划视图"
          ><button
            v-for="v of ['图形', '表格', '文本']"
            :aria-pressed="mode === v"
            :class="{ active: mode === v }"
            @click="mode = v"
          >
            {{ v }}
          </button></Segments
        ><button class="btn" @click="fit">适配 / 展开</button
        ><button title="放大" @click="zoom += 0.1"><ZoomIn /></button
        ><button title="缩小" @click="zoom = Math.max(0.5, zoom - 0.1)">
          <ZoomOut /></button
        ><button :title="full ? '退出全屏' : '全屏'" @click="full = !full">
          <Maximize2 />
        </button>
      </div>
    </div>
    <p class="note" v-if="plan.reason">{{ plan.reason }}</p>
    <div v-if="mode === '文本' && plan.nodes.length" class="row tools">
      <button
        v-for="n in visible"
        class="btn"
        :class="{ active: chosen === n.id }"
        @click="select(n.id)"
      >
        {{ n.id }} · {{ n.type }}
      </button>
    </div>
    <pre v-if="mode === '文本' || !plan.nodes.length">{{
      plan.maskedText || "暂无 Profile"
    }}</pre>
    <Table
      v-else-if="mode === '表格'"
      :rows="visible"
      :cols="{
        id: '标识',
        type: '算子',
        actualRows: '实际行数',
        maxWallMs: '最长耗时',
        peakMemBytes: '峰值内存',
      }"
      v-slot="{ row }"
      ><button class="link" @click="select(row.id)">
        {{ chosen === row.id ? "已选中" : "选择" }}
      </button></Table
    >
    <div class="tree" v-else>
      <div :style="{ zoom }">
        <div
          v-for="n in visible"
          :data-operator="n.id"
          :style="{ marginLeft: ancestors(n.id).length * 54 + 'px' }"
        >
          <span v-if="parent(n.id)">└── </span
          ><button
            class="btn"
            :class="{ active: n.id === chosen }"
            @click="select(n.id)"
          >
            {{ n.id }} · {{ n.type }}
          </button>
          <button
            v-if="plan.edges.some((e: any) => e.to === n.id)"
            @click="toggle(n.id)"
          >
            {{ fold.includes(n.id) ? "展开" : "折叠" }}
          </button>
        </div>
      </div>
    </div>
    <p v-if="node">
      {{ node.type }}　实际行数 {{ node.actualRows ?? "—" }}　最长耗时
      {{ node.maxWallMs ?? "—" }} ms　{{ node.advice }}
    </p>
  </section>
</template>
