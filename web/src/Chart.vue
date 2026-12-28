<script setup lang="ts">
import { computed, ref, shallowRef, onMounted, onUnmounted, watch } from "vue";
import * as ec from "echarts/core";
import { BarChart, LineChart } from "echarts/charts";
import {
  GridComponent,
  MarkLineComponent,
  TooltipComponent,
} from "echarts/components";
import { CanvasRenderer } from "echarts/renderers";
import { Info } from "lucide-vue-next";
import { ElPopover } from "element-plus";
import "element-plus/es/components/popover/style/css";
import { beijingIso } from "./time.mjs";
import { date } from "./api";
import {
  lineData,
  missingPeriods,
  symbolSize,
  scale,
  unit,
  format,
} from "./trend.mjs";
ec.use([
  BarChart,
  LineChart,
  MarkLineComponent,
  GridComponent,
  TooltipComponent,
  CanvasRenderer,
]);
const props = defineProps<{ data: any; color: string; small?: boolean }>();
const host = ref<HTMLDivElement>();
const touch = window.matchMedia("(hover: none)").matches;
const interrupted = shallowRef(false);
const lines = computed(() => {
  const s = props.data;
  return s.lines || [{ name: "当前", points: s.points, color: props.color }];
});
const gaps = computed(() =>
  lines.value
    .filter((line) =>
      line.points.some(
        (p) => p.value != null || p.interrupted || p.quality === "RESET",
      ),
    )
    .map((line) => ({
      name: line.name,
      color: line.color,
      ...missingPeriods(line.points, props.data.stepSec),
    }))
    .filter((line) => line.count),
);
function timeRange(span) {
  const start = beijingIso(span.start),
    end = beijingIso(span.end);
  const sameDay = start.slice(0, 10) === end.slice(0, 10);
  return (
    start.slice(0, 19).replace("T", " ") +
    " – " +
    end.slice(sameDay ? 11 : 0, 19).replace("T", " ")
  );
}

const description = computed(() => {
  const { semantics, metric, summary } = props.data;
  const values = summary
    ? [
        ["当前", summary.current],
        ["峰值", summary.max],
        ["平均", summary.average],
      ]
    : [];
  return [
    semantics || metric || "趋势",
    ...values
      .filter(([, v]) => v != null)
      .map(
        ([name, value]) =>
          name + " " + format(props.data, value) + unit(props.data),
      ),
  ].join("，");
});
let chart: ec.ECharts, observer: ResizeObserver;
function paint() {
  const s = props.data,
    small = props.small;
  if (!chart || !s) return;

  const series: any[] = lines.value.map(({ name, points, color }) => {
    const { values, links } = lineData(points, s.stepSec, scale(s));

    return {
      name,
      type: "line",
      data: values,
      showSymbol: true,
      showAllSymbol: true,
      symbol: "circle",
      symbolSize: (_, ctx) => symbolSize(values, ctx.dataIndex, small),
      itemStyle: { color },
      lineStyle: {
        width: small ? 1.5 : 2,
      },
      markLine: links.length
        ? {
            silent: true,
            animation: false,
            symbol: "none",
            label: { show: false },
            lineStyle: { color, type: "dashed", width: 1.5, opacity: 0.8 },
            data: links,
          }
        : undefined,
      areaStyle: s.lines
        ? undefined
        : {
            color: new ec.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: color + "20" },
              { offset: 1, color: color + "00" },
            ]),
          },
    };
  });
  const interruptions = s.points.map((_, i) =>
    (s.lines || [s]).some((l) => l.points[i]?.interrupted) ? 1 : null,
  );
  interrupted.value = interruptions.includes(1);
  if (!small && interrupted.value)
    series.push({
      type: "bar",
      silent: true,
      z: 0,
      yAxisIndex: 1,
      barWidth: "100%",
      barMinWidth: 3,
      itemStyle: { color: "rgba(202,55,41,.15)" },
      data: interruptions,
      tooltip: { show: false },
    });
  chart.setOption(
    {
      animation: false,
      grid: small
        ? { top: 4, bottom: 1, left: 0, right: 0 }
        : { top: 15, left: 55, right: 22, bottom: 28 },
      tooltip: {
        show: !small,
        confine: true,
        trigger: "axis",
        renderMode: "richText",
        formatter: (items: any[]) => {
          const i = items[0].dataIndex;
          return lines.value
            .map(({ name, points }) => {
              const p = points[i];
              const value =
                p?.value == null ? "—" : format(s, p.value) + " " + unit(s);
              const detail = p?.interrupted
                ? ["采集中断", p.reason].filter(Boolean).join(" · ")
                : p?.reason;
              return [name, value, detail].filter(Boolean).join("  ");
            })
            .join("\n");
        },
      },
      xAxis: {
        show: !small,
        type: "category",
        boundaryGap: false,
        axisLine: { show: false },
        axisTick: { show: false },
        axisLabel: {
          color: "#66748e",
          fontSize: 12,
          hideOverlap: true,
          formatter: (v: string) =>
            v.slice(
              s.stepSec * s.points.length > 86400 ? 5 : 12,
              s.stepSec < 60 && s.points.length <= 60 ? 20 : 17,
            ),
        },
        data: s.points.map((r: any) => date(r.at)),
      },
      yAxis: [
        {
          show: !small,
          type: "value",
          max: s.metric === "online_pct" ? 100 : undefined,
          splitNumber: 4,
          splitLine: { lineStyle: { color: "#e6eaf1", type: "dashed" } },
          axisLabel: { color: "#66748e", fontSize: 12 },
        },
        { show: false, min: 0, max: 1 },
      ],
      series,
    },
    true,
  );
}
onMounted(() => {
  chart = ec.init(host.value);
  observer = new ResizeObserver(() => chart.resize());
  observer.observe(host.value!);
  paint();
});
watch(() => [props.data, props.color], paint);
onUnmounted(() => {
  observer?.disconnect();
  chart?.dispose();
});
</script>
<template>
  <div
    ref="host"
    :role="small ? undefined : 'img'"
    :aria-hidden="small"
    :aria-label="small ? undefined : description"
    class="chart"
    :class="{ small }"
  ></div>
  <div class="trend-key" v-if="!small && (gaps.length || interrupted)">
    <ElPopover
      v-if="gaps.length"
      :trigger="touch ? 'click' : ['hover', 'focus']"
      :show-after="touch ? 0 : 100"
      :hide-after="180"
      placement="top-start"
      width="min(396px, calc(100vw - 24px))"
      popper-class="sampling-detail"
      :persistent="false"
    >
      <template #reference>
        <button type="button" class="gap-key" aria-label="查看采样缺失明细">
          <Info :size="16" aria-hidden="true" />
        </button>
      </template>
      <div class="gap-title">
        <b>采样缺失明细</b><small>北京时间</small>
      </div>
      <div class="gap-list" tabindex="0" role="region" aria-label="缺失时段">
        <section v-for="(line, i) in gaps" :key="i">
          <div class="gap-title">
            <b><i :style="{ background: line.color }"></i>{{ line.name }}</b>
            <span
              >缺失 {{ line.spans.length }} 次 · {{ line.count }} 个时段</span
            >
          </div>
          <div class="gap-item" v-for="span in line.spans" :key="span.start">
            <div>
              {{ timeRange(span) }} <small>{{ span.count }} 个时段</small>
            </div>
            <p>{{ span.reasons.join("。") }}</p>
          </div>
        </section>
      </div>
    </ElPopover>
    <strong v-if="interrupted">采集中断</strong>
  </div>
</template>
<style scoped>
.trend-key {
  display: inline-flex;
  align-items: center;
  vertical-align: middle;
  gap: 6px;
  font-size: 12px;
  margin-right: 6px;
}
.gap-key {
  width: 26px;
  min-height: 26px;
  padding: 0;
  justify-content: center;
  color: var(--muted);
  border-radius: 50%;
}
@media (pointer: coarse) {
  .gap-key {
    width: 44px;
    min-height: 44px;
  }
}
.gap-key:hover,
.gap-key:focus-visible {
  color: var(--blue);
  background: var(--bg);
}
.gap-list {
  max-height: min(300px, 48dvh);
  overflow: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}
.gap-title,
.gap-item div {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 4px 8px;
  color: var(--ink);
  overflow-wrap: anywhere;
}
.gap-list .gap-title {
  position: sticky;
  top: 0;
  padding: 8px;
  background: var(--bg);
  margin-top: 8px;
  border-radius: 6px;
}
.gap-title i {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-right: 6px;
}
.gap-item {
  padding: 8px;
  border-bottom: 1px solid var(--line);
}
.gap-item p {
  margin: 2px 0 0;
  color: var(--muted);
  font-size: 12px;
}
.trend-key strong {
  font-weight: 500;
  color: #a5291f;
}
.trend-key strong:before {
  content: "";
  display: inline-block;
  width: 16px;
  height: 10px;
  margin-right: 5px;
  background: #f9d7d3;
}
</style>
