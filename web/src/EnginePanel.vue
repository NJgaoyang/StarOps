<script setup lang="ts">
import Segments from "./Segments.vue";
import { computed, inject, onMounted, onUnmounted, ref, watch } from "vue";
import { Maximize2, Minimize2 } from "lucide-vue-next";
import { metrics } from "../../contracts/monitoring.json";
import { unitNotes } from "./work";
import { api, colors, query, date, num } from "./api";
import { validPeriods, format, unit } from "./trend.mjs";
import { Chart } from "./lazy";
const props = defineProps<{ kind: string; nodes: any[] }>();
const { data, windowTime, nodeSelection } = inject<any>("app");
const catalog: Record<string, typeof metrics.fe_down> = metrics;
const entries = Object.entries(catalog).filter(
  ([, s]) => s.kind === props.kind,
);
const groups = [...new Set(entries.map(([, s]) => s.group))];
const group = ref(groups[0]),
  selected = ref(""),
  expanded = ref(""),
  series = ref<any[]>([]),
  failed = ref(false);
const choices = computed(() =>
  props.nodes.filter((n) => n.kind === props.kind),
);
const current = computed(
  () => choices.value.find((n) => n.id === selected.value) || choices.value[0],
);
const keys = computed(() =>
  entries
    .filter(([, s]) => s.group === group.value)
    .map(([k]) => k)
    .join(","),
);
let seq = 0;
watch(
  [data, current, keys],
  async () => {
    const id = ++seq;
    const nodeId = current.value?.id;
    if (!nodeId) {
      nodeSelection.value = null;
      series.value = [];
      return;
    }
    const pick = { nodeId, metrics: keys.value };
    if (
      pick.nodeId !== nodeSelection.value?.nodeId ||
      pick.metrics !== nodeSelection.value?.metrics
    ) {
      series.value = [];
      expanded.value = "";
    }
    nodeSelection.value = pick;
    failed.value = false;
    try {
      const response = await api(
        "metrics" + query({ ...windowTime.value, ...pick }),
      );
      if (id === seq)
        series.value = response.map((s: any) => ({
          ...s,
          last: s.summary.samples
            ? s.points.findLast((p: any) => p.value != null)
            : undefined,
        }));
    } catch {
      if (id === seq) {
        failed.value = true;
        series.value = [];
      }
    }
  },
  { immediate: true },
);
function exitFullScreen(event: KeyboardEvent) {
  if (
    event.key === "Escape" &&
    !event.defaultPrevented &&
    !document.querySelector(".dialog,.el-message-box")
  )
    expanded.value = "";
}
onMounted(() => window.addEventListener("keydown", exitFullScreen));
onUnmounted(() => {
  window.removeEventListener("keydown", exitFullScreen);
  seq++;
  nodeSelection.value = null;
});
function display(s: any, v: any) {
  if (v == null) return "—";
  if (catalog[s.metric].mode === "down" && (v === 0 || v === 1))
    return v ? "不可用" : "可用";
  return format(s, v);
}
</script>
<template>
  <section v-if="current" class="head tools engine-controls">
    <select
      aria-label="监控节点"
      :value="current.id"
      @change="selected = ($event.target as HTMLSelectElement).value"
    >
      <option v-for="node of choices" :key="node.id" :value="node.id">
        {{ node.kind }} · {{ node.displayAddress || node.host }}
      </option>
    </select>
    <Segments label="指标分组">
      <button
        v-for="g in groups"
        :aria-pressed="g === group"
        :class="{ active: g === group }"
        @click="group = g"
      >
        {{ g }}
      </button>
    </Segments>
  </section>
  <p class="panel empty" v-if="!current">暂无可用节点</p>
  <p class="panel empty" v-else-if="!series.length">
    {{ failed ? "采集数据读取失败，请刷新重试" : "正在读取指标…" }}
  </p>
  <div v-else class="pair">
    <section
      v-for="(s, i) in series"
      :key="s.metric"
      :data-indicator="s.metric"
      class="panel engine-chart"
      :class="{ fullscreen: expanded === s.metric }"
    >
      <div class="head">
        <h2 :title="unitNotes[s.metric] || s.source">
          <i :style="{ background: colors[i % colors.length] }"></i
          >{{ s.semantics }}
        </h2>
        <div class="row">
          <small v-if="s.last" :title="date(s.last.at)"
            >最近 {{ date(s.last.at).slice(-8) }}</small
          >
          <strong>{{
            display(s, s.last?.value ?? s.summary.current)
          }}</strong><small>{{ unit(s) }}</small>
          <button
            class="link"
            aria-label="切换全屏"
            @click="expanded = expanded ? '' : s.metric"
          >
            <Minimize2 v-if="expanded" /><Maximize2 v-else />
          </button>
        </div>
      </div>
      <Chart
        v-if="s.summary.max != null"
        :data="s"
        :color="colors[i % colors.length]"
      />
      <div class="empty" v-else>{{ s.source }}</div>
      <div v-if="s.summary.max != null" class="head">
        <small
          >峰值 {{ display(s, s.summary.max) }}　均值
          {{ display(s, s.summary.average) }}</small
        ><small v-if="s.last">{{ num(s.summary.samples) }} 条查询</small
        ><small>有效时段 {{ validPeriods(s) }} / {{ s.points.length }}</small>
      </div>
    </section>
  </div>
</template>
<style scoped>
.engine-controls {
  justify-content: flex-start;
  gap: 16px;
  flex-wrap: wrap;
}
.engine-controls select {
  max-width: 100%;
}
.engine-controls .segments {
  flex-wrap: wrap;
}
.engine-controls small {
  margin-left: auto;
}
.engine-chart strong {
  font-size: 20px;
  font-variant-numeric: tabular-nums;
}
.engine-chart .empty {
  min-height: 185px;
  display: grid;
  place-items: center;
}
.engine-chart .head:last-child {
  margin: 10px 0 0;
}
</style>
