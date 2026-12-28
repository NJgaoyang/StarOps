<script setup lang="ts">
import ClusterSummary from "./ClusterSummary.vue";
import Segments from "./Segments.vue";
import { ref, inject, computed, onMounted, onUnmounted } from "vue";
import {
  Maximize2,
  Minimize2,
  Expand,
  RefreshCw,
  MoveUpRight,
} from "lucide-vue-next";
import { can, api, num, bytes, colors, label } from "./api";
import { unitNotes } from "./work";
import { date } from "./api";
import { intervalLabel, validPeriods, format, unit } from "./trend.mjs";
import FeComparison from "./FeComparison.vue";
import EnginePanel from "./EnginePanel.vue";
import Planning from "./Planning.vue";
import Dialog from "./Dialog.vue";
import { Chart } from "./lazy";
import Table from "./Table.vue";
const { page, current, go, data, summary, open, load, windowTime, filters } =
  inject<any>("app");
const perf = computed(() => page.value === "performance"),
  storage = computed(() => page.value === "storage");
const cap = computed(
  () => (storage.value ? summary.value.capacity : data.value.capacity) || {},
);
const pct = computed(() =>
  cap.value.totalBytes ? (cap.value.usedBytes / cap.value.totalBytes) * 100 : 0,
);
const kind = ref(""),
  nodes = ref<any[]>([]),
  metric = ref<any>(),
  all = ref(false),
  large = ref(""),
  group = ref("全部指标"),
  attempt = ref(false),
  success = ref(false);
const percentile = ref(95);
const metricGroups: Record<string, string[]> = {
  查询与连接: ["read_qps", "latency_p95_ms", "connections", "read_Bps"],
  主机与节点: ["cpu_pct", "mem_pct", "online_pct", "topology_down"],
  数据写入: [
    "stream_load_handled_qps",
    "stream_load_received_Bps",
    "successful_batches",
  ],
};
const order = [
  "read_qps",
  "latency_p95_ms",
  "connections",
  "cpu_pct",
  "mem_pct",
  "online_pct",
  "read_Bps",
  "topology_down",
  ...metricGroups.数据写入,
];
function metricKey(k: string) {
  if (k === "latency_p95_ms") return "latency_p" + percentile.value + "_ms";
  if (k === "stream_load_handled_qps" && attempt.value) return "write_qps";
  if (k === "stream_load_received_Bps" && success.value) return "write_Bps";
  return k;
}
const plots = computed<any[]>(() => {
  if (!perf.value) return data.value.kpis || [];
  const byKey = Object.fromEntries(data.value.map((s) => [s.metric, s]));
  return order.map((k) => byKey[metricKey(k)]).filter(Boolean);
});
function color(s: any) {
  if (s.metric === "online_pct") return "#158366";
  return colors[plots.value.indexOf(s) % colors.length];
}
const cards = computed(() =>
  plots.value.filter(
    (s) => latency(s) || ["read_qps", "cpu_pct", "mem_pct"].includes(s.metric),
  ),
);
const displayed = computed(() => {
  if (!all.value || group.value === "全部指标") return plots.value;
  const keys = metricGroups[group.value].map(metricKey);
  return plots.value.filter((s) => keys.includes(s.metric));
});
const period = computed(() => {
  const start = date(windowTime.value.from),
    end = date(windowTime.value.to);
  return start.slice(0, -8) === end.slice(0, -8)
    ? start.slice(-8) + " – " + end.slice(-8)
    : start + " – " + end;
});
const board = ref<HTMLElement>();
function filterGroup(name: string) {
  group.value = name;
  board.value!.scrollTop = 0;
}
function openAll() {
  group.value = "全部指标";
  all.value = true;
}
function zoom(s: any) {
  return latency(s) ? "latency" : s.metric;
}
const rangeMs = computed(
  () => Date.parse(windowTime.value.to) - Date.parse(windowTime.value.from),
);
const latency = (s: any) => s.metric.startsWith("latency_p");
const intervals = [15, 60, 300];
function esc(e: KeyboardEvent) {
  if (
    e.key === "Escape" &&
    !e.defaultPrevented &&
    !document.querySelector(".dialog,.el-message-box")
  ) {
    if (large.value) large.value = "";
    else all.value = false;
  }
}
onMounted(() => window.addEventListener("keydown", esc));
onUnmounted(() => window.removeEventListener("keydown", esc));
const latencyLatest = (s: any) =>
  latency(s) ? s.points.findLast((p: any) => p.value != null) : undefined;
async function pick(i: number) {
  if (!can("performance.view")) return;

  metric.value = await api(
    "overview/metric?" +
      new URLSearchParams({
        ...windowTime.value,
        metric: plots.value[i].metric,
      }),
  );
}
onMounted(async () => {
  if (perf.value && can("node.view"))
    nodes.value = (await api("nodes?limit=200")).items;
});
async function partitions(r: any) {
  open("partitions", r, await api("storage/" + r.id + "/partitions"));
}
</script>
<template>
  <Dialog v-if="metric" :title="metric.explanation" wide @close="metric = null"
    ><Chart
      v-if="metric.trend.points.length"
      :data="metric.trend"
      :color="colors[0]"
    />
    <p>{{ metric.trend.unit }}</p>
    <button class="link" @click="go('performance')">
      查看性能监控
    </button></Dialog
  >
  <div v-if="perf" class="list-tools perf-bar">
    <Segments label="趋势范围" v-if="can('node.view')">
      <button
        v-for="(name, key) in {
          '': '集群趋势',
          FE: '前端节点 FE',
          BE: '后端节点 BE',
          compare: 'FE 指标对比',
        }"
        :aria-pressed="kind === key"
        :class="{ active: kind === key }"
        @click="kind = key"
      >
        {{ name }}
      </button>
    </Segments>
    <label class="tool-set"
      >时间粒度
      <select
        aria-label="时间粒度"
        :value="filters.stepSec || ''"
        @change="
          filters.stepSec =
            Number(($event.target as HTMLSelectElement).value) || undefined;
          load(true);
        "
      >
        <option value="">自动</option>
        <option
          v-for="sec of intervals"
          :value="sec"
          :disabled="rangeMs > 600000 * sec"
        >
          {{ intervalLabel(sec) }}
        </option>
      </select>
    </label>
    <div v-if="!kind" class="tool-set tool-end">
      <div class="tool-set">
        <label><input type="checkbox" v-model="attempt" />写入尝试</label
        ><label><input type="checkbox" v-model="success" />成功载荷</label>
      </div>
      <button class="btn" @click="openAll"><Expand />全部全屏</button>
    </div>
  </div>
  <div v-if="perf && !kind" class="cards">
    <button
      v-for="s of cards"
      :key="s.metric"
      class="panel kpi"
      :title="unitNotes[s.metric]"
      @click="large = zoom(s)"
    >
      <div class="row">
        <i :style="{ background: color(s) }"></i>{{ s.semantics }}
        <MoveUpRight />
      </div>
      <div class="value">
        {{ format(s, s.summary.current ?? latencyLatest(s)?.value) }}
        <small>{{ unit(s) }}</small>
      </div>
      <Chart
        v-if="s.points.some((p: any) => p.value != null)"
        :data="s"
        small
        :color="color(s)"
      />
      <div class="small muted" :title="s.source" v-else>{{ s.source }}</div>
      <small v-if="latencyLatest(s)"
        >最近 · {{ date(latencyLatest(s).at) }}</small
      >
      <small v-else>{{
        s.summary.total != null
          ? "累计 " +
            (s.summary.totalUnit === "B"
              ? bytes(s.summary.total)
              : num(s.summary.total))
          : latency(s)
            ? "有效时段 " + validPeriods(s) + " 个"
            : "采样覆盖 " + num(s.summary.coverage * 100) + "%"
      }}</small>
    </button>
  </div>
  <FeComparison v-if="perf && kind === 'compare'" :nodes="nodes" />
  <EnginePanel
    v-else-if="perf && kind"
    :kind="kind"
    :key="kind"
    :nodes="nodes"
  /><template v-else-if="perf">
    <div class="metric-board" :class="{ fullscreen: all }" ref="board">
      <div v-if="all" class="head board-heading">
        <h2>
          {{ current?.name }}
          <small>{{ period }}</small>
        </h2>
        <Segments label="筛选监控指标">
          <button
            v-for="name in ['全部指标', ...Object.keys(metricGroups)]"
            :key="name"
            :aria-pressed="group === name"
            :class="{ active: group === name }"
            @click="filterGroup(name)"
          >
            {{ name }}
          </button>
        </Segments>
        <button class="btn" @click="all = false"><Minimize2 />退出全屏</button>
      </div>
      <div class="pair">
        <section
          v-for="s of displayed"
          class="panel metric-card"
          :class="{ fullscreen: large === zoom(s) }"
          :data-indicator="s.metric"
          :key="zoom(s)"
        >
          <div class="head">
            <h2 :title="unitNotes[s.metric] || s.source">
              <i
                :style="{
                  background: color(s),
                }"
              ></i
              >{{ s.semantics }}
              <small>{{ unit(s) }}</small>
            </h2>
            <div class="row">
              <b
                v-if="s.metric === 'topology_down' && s.summary.current != null"
                >{{
                  s.summary.current === 0
                    ? "正常"
                    : s.summary.current === 1
                      ? "失败"
                      : "部分失败"
                }}</b
              >
              <button :title="'刷新 · ' + s.semantics" @click="load()">
                <RefreshCw /></button
              ><button
                :title="
                  (large === zoom(s) ? '退出全屏' : '全屏') +
                  ' · ' +
                  s.semantics
                "
                @click="large = large ? '' : zoom(s)"
              >
                <Minimize2 v-if="large === zoom(s)" /><Maximize2 v-else />
              </button>
            </div>
          </div>
          <Segments label="集群耗时分位数" v-if="latency(s)"
            ><button
              v-for="p in [50, 90, 95, 99]"
              :key="p"
              :aria-pressed="percentile === p"
              :class="{ active: percentile === p }"
              @click="percentile = p"
            >
              P{{ p }}
            </button></Segments
          >
          <Chart
            :data="s"
            :color="color(s)"
            v-if="s.points.some((p: any) => p.value != null)"
          />
          <div class="empty chart" v-else>{{ s.source }}</div>
          <button
            class="link"
            style="margin-left: 10px"
            v-if="latency(s) && nodes.filter((n) => n.kind === 'FE').length > 1"
            @click="
              large = '';
              all = false;
              kind = 'compare';
            "
          >
            对比各 FE 耗时
          </button>
          <button
            class="link"
            v-if="s.metric === 'connections' && can('sql.connect')"
            @click="go('sessions')"
          >
            查看当前连接
          </button>
          <button
            class="link"
            v-if="
              !s.summary.coverage &&
              s.summary.samples !== 0 &&
              can('settings.view')
            "
            @click="go('settings', undefined, { section: 'sources' })"
          >
            查看采集原因
          </button>
          <div class="stats" v-if="s.summary.max != null">
            <span
              v-for="(name, k) in {
                current: latency(s) ? '最近' : '当前',
                average: '平均',
                max: '最大',
                min: '最小',
              }"
              >{{ name }}
              <b>{{
                format(
                  s,
                  k === "current" && latency(s)
                    ? latencyLatest(s)?.value
                    : s.summary[k],
                )
              }}</b></span
            >
            <span v-if="s.summary.samples != null"
              >范围内有效查询 <b>{{ num(s.summary.samples) }}</b> 条</span
            >
            <span
              v-if="
                latency(s) ||
                s.eventBasis === 'ATTEMPT' ||
                s.eventBasis === 'FINISH'
              "
              >有效时段
              <b>{{ validPeriods(s) }} / {{ s.points.length }}</b></span
            >
            <span v-else>采样覆盖 {{ num(s.summary.coverage * 100) }}%</span
            ><span v-if="s.summary.total != null"
              >累计
              {{
                s.summary.totalUnit === "B"
                  ? bytes(s.summary.total)
                  : num(s.summary.total)
              }}</span
            >
          </div>
        </section>
      </div>
    </div>
  </template>
  <ClusterSummary v-else-if="!storage" @metric="pick" />
  <template v-else>
    <div class="split">
      <section class="panel">
        <h2>BE 磁盘分布</h2>
        <Table
          :cols="{
            name: '节点',
            usedBytes: '已用',
            totalBytes: '总容量',
            usedPct: '使用率',
            maxDiskPct: '最高使用率',
          }"
          :rows="summary.disks"
        />
      </section>
      <section v-if="cap.asOf" class="panel">
        <div class="head">
          <h2>存储容量</h2>
        </div>
        <div class="donutwrap">
          <div
            class="donut"
            :style="{
              background:
                'conic-gradient(var(--blue) ' +
                pct +
                '%, var(--primary-soft) 0)',
            }"
          >
            <div>
              <b>{{ cap.totalBytes ? num(pct, 1) + "%" : "—" }}</b><small
                >使用率</small
              >
            </div>
          </div>
          <div>
            <p>
              总容量 <b>{{ bytes(cap.totalBytes) }}</b>
            </p>
            <p>
              已使用 <b>{{ bytes(cap.usedBytes) }}</b>
            </p>
            <p>
              剩余 <b>{{ bytes(cap.freeBytes) }}</b>
            </p>
          </div>
        </div>
        <div class="between">
          <small>{{ cap.breakdown }} · {{ label(cap.quality) }}</small
          ><small>日增量 {{ bytes(cap.growth24hBytes) }}</small>
        </div>
      </section>
    </div>
    <section class="panel">
      <div class="head">
        <h2>库表容量排行</h2>
        <Planning />
      </div>
      <Table
        :rows="data.items"
        :cols="{
          database: '数据库',
          name: '表名',
          dataBytes: '逻辑量',
          replicaBytes: '副本量',
          tabletCount: 'Tablet',
          partitionCount: '分区',
          replicaCount: '副本数',
        }"
        ><template v-if="can('storage.partition')" #default="{ row }"
          ><button class="link" @click="partitions(row)">
            查看分区
          </button></template
        ></Table
      >
    </section>
  </template>
</template>

<style scoped>
.metric-board.fullscreen {
  padding: 0 clamp(10px, 1.25vw, 24px) 20px;
  overscroll-behavior: contain;
}
.board-heading {
  position: sticky;
  top: 0;
  background: var(--bg);
  z-index: 1;
  padding: 12px 0;
}
.board-heading h2 {
  overflow-wrap: anywhere;
}
.metric-board > .pair {
  grid-auto-rows: max-content;
}
.metric-card:has(.gap-key):not(:has(.trend-key strong)) > .head {
  padding-right: 36px;
}
.metric-card:not(.fullscreen) {
  position: relative;
  display: flex;
  flex-direction: column;
  padding: 16px;
}
.metric-card > .head {
  margin-bottom: 8px;
}
.metric-card > .head h2 {
  flex-wrap: wrap;
}
.metric-card > .head .row {
  margin-left: auto;
}
.metric-card > .segments {
  align-self: flex-start;
  max-width: 100%;
}
.metric-card > .link {
  align-self: flex-end;
}
.metric-card:not(.fullscreen) :deep(.chart) {
  flex: 1 0 205px;
}
.metric-card:not(.fullscreen):has(.segments) :deep(.chart) {
  flex-basis: 175px;
}
.metric-card :deep(.trend-key:has(.gap-key):not(:has(strong))) {
  position: absolute;
  top: 19px;
  right: 12px;
}
.metric-card.fullscreen :deep(.trend-key:has(.gap-key):not(:has(strong))) {
  top: calc(clamp(12px, 2vw, 26px) + 3px);
  right: clamp(12px, 2vw, 26px);
}
.metric-card :deep(.trend-key:has(strong)) {
  align-self: flex-start;
}
@media (min-width: 1650px) {
  .metric-board.fullscreen > .pair:not(:has(> :nth-child(4):last-child)) {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}
@media (min-width: 900px) {
  .metric-board.fullscreen .metric-card:not(.fullscreen) {
    min-height: calc(50dvh - 48px);
  }
}
@media (max-width: 899px) {
  .board-heading .segments {
    flex-wrap: wrap;
    order: 3;
    width: 100%;
  }
  .board-heading h2 {
    max-width: calc(100% - 122px);
    font-size: 14px;
  }
  .board-heading small {
    display: none;
  }
}
</style>
