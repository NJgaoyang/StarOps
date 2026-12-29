<script setup lang="ts">
import { hasTrend } from "./trend.mjs";
import { computed, inject, ref, watch } from "vue";
import { api, colors, num, query, date } from "./api";

import { unitNotes } from "./work";
import { Chart } from "./lazy";
import Segments from "./Segments.vue";
const props = defineProps<{ nodes: any[] }>();
const { windowTime, data, nodeSelection } = inject<any>("app");
const level = ref<number | "QPS">(95),
  qps = computed(() => level.value === "QPS"),
  unit = computed(() => (qps.value ? "次/秒" : "毫秒")),
  waiting = ref(false),
  lines = ref<any[]>([]);
const visible = computed(() => lines.value.filter((s) => hasTrend(s)));
const latest = computed(() =>
  visible.value
    .filter((s) => s.last)
    .map((s) => s.last.at)
    .sort()
    .at(-1),
);
const maximum = computed(
  () =>
    visible.value
      .filter((s) => s.last && s.last.at === latest.value)
      .sort((a, b) => b.last.value - a.last.value)[0],
);
let request = 0;
watch(
  [data, () => props.nodes, level],
  async () => {
    const id = ++request;
    const metric = qps.value ? "fe_queries" : "fe_p" + level.value + "_ms";
    const times = { ...windowTime.value };
    nodeSelection.value = null;
    waiting.value = true;
    const items = await Promise.all(
      props.nodes
        .filter((n) => n.kind === "FE")
        .map(async (n, i) => {
          const row = {
            id: n.id,
            name:
              (n.displayAddress || n.host) +
              (n.httpPort ? " · " + n.httpPort : ""),
            color: colors[i % colors.length],
          };
          try {
            const [s] = await api(
              "metrics" + query({ ...times, metrics: metric, nodeId: n.id }),
              undefined,
              "GET",
              true,
            );
            return {
              ...row,
              ...s,
              last: s.points.findLast((p) => p.value != null),
            };
          } catch {
            return { ...row, failed: true };
          }
        }),
    );
    if (request === id) {
      lines.value = items;
      waiting.value = false;
    }
  },
  { immediate: true },
);
</script>
<template>
  <section class="panel compare-fe">
    <div class="list-tools">
      <h2 :title="qps ? unitNotes.fe_queries : undefined">
        {{ qps ? "FE 业务 QPS 对比" : "FE 查询耗时对比" }}
        <small>{{ unit }}</small>
      </h2>
      <Segments label="节点对比指标"
        ><button
          v-for="p in [50, 90, 95, 99, 'QPS'] as const"
          :key="p"
          :class="{ active: p === level }"
          :aria-pressed="p === level"
          @click="level = p"
        >
          {{ p === "QPS" ? p : "P" + p }}
        </button></Segments
      >
      <span class="tool-end" v-if="maximum && !waiting"
        >{{ date(latest) }} · 最大值 · {{ maximum.name }}　<b
          >{{ num(maximum.last.value) }} {{ unit }}</b
        ></span
      >
    </div>
    <template v-if="!waiting">
      <div class="fe-legend">
        <span v-for="s in lines" :key="s.id" :title="s.source"
          ><i :style="{ background: s.color }"></i>{{ s.name }}
          <strong>{{
            s.failed
              ? "读取失败"
              : !s.last
                ? s.summary.samples != null
                  ? "暂无审计样本"
                  : "暂无上报"
                : num(s.last.value) +
                  " " +
                  unit +
                  (s.last.at === latest ? "" : " · " + date(s.last.at))
          }}</strong>
          <small v-if="s.summary?.samples"
            >审计 {{ num(s.summary.samples) }} 条</small
          ></span
        >
      </div>
      <Chart
        v-if="visible.length"
        :data="{
          ...visible[0],
          lines: visible,
          semantics: qps ? '各 FE 业务 QPS' : '各 FE 查询 P' + level,
        }"
        :color="colors[0]"
      />
      <div class="empty chart" v-else>
        {{
          lines.every((s) => s.failed)
            ? "节点指标读取失败"
            : level === 50 || level === 90
              ? "暂无节点直报值或可归属到 FE 的成功业务查询审计样本"
              : "所选时段暂无节点指标"
        }}
      </div>
    </template>
    <div class="empty chart" v-else>正在读取各 FE 指标…</div>
  </section>
</template>
<style scoped>
.fe-legend {
  display: flex;
  flex-wrap: wrap;
  gap: 12px 26px;
  margin: 12px 0;
  font-size: 13px;
}
.fe-legend span {
  display: inline-flex;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
  align-items: center;
  gap: 8px;
}
.fe-legend i {
  width: 9px;
  height: 9px;
  border-radius: 50%;
}
.compare-fe :deep(.chart) {
  height: clamp(260px, 43vh, 480px);
}
</style>
