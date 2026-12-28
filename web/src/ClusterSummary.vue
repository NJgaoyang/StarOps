<script setup lang="ts">
import { computed, inject, ref } from "vue";
import {
  Activity,
  Timer,
  Cable,
  Cpu,
  MemoryStick,
  HardDrive,
  Maximize2,
  ArrowRight,
  CircleAlert,
  TriangleAlert,
} from "lucide-vue-next";
import { can, cid, date, num, bytes, label, colors } from "./api";
import { unitNotes } from "./work";
import { format, unit } from "./trend.mjs";
import { Chart } from "./lazy";
import Table from "./Table.vue";
import Dialog from "./Dialog.vue";
import Segments from "./Segments.vue";
const { data, go, open } = inject<any>("app");
defineEmits<{ metric: [index: number] }>();
const selected = ref("read_qps"),
  expanded = ref(false),
  capacityOpen = ref(false);
const metrics = [
  { key: "read_qps", title: "业务 QPS", icon: Activity },
  { key: "latency_p95_ms", title: "查询延迟 P95", icon: Timer },
  { key: "connections", title: "连接数", icon: Cable },
];
const series = computed(() =>
  Object.fromEntries(
    [...(data.value.kpis || []), ...(data.value.trend || [])].map((s) => [
      s.metric,
      s,
    ]),
  ),
);
const trend = computed(() => series.value[selected.value]);
const capacity = computed(() => data.value.capacity);
const latest = (s: any) =>
  s?.metric === "latency_p95_ms"
    ? s.points.findLast((p: any) => p.value != null)
    : undefined;
const nodes = computed(() =>
  [...(data.value.topNodes || [])].sort(
    (a, b) =>
      b.kind.localeCompare(a.kind) ||
      a.displayAddress.localeCompare(b.displayAddress, undefined, {
        numeric: true,
      }),
  ),
);
const performance = computed(() => can("performance.view"));
</script>
<template>
  <div class="summary-grid">
    <section class="panel query-focus">
      <div class="head">
        <h2>查询表现</h2>
        <div v-if="performance" class="row">
          <button
            v-if="series.stream_load_received_Bps"
            class="link"
            :aria-pressed="selected === 'stream_load_received_Bps'"
            @click="
              selected =
                selected === 'stream_load_received_Bps'
                  ? 'read_qps'
                  : 'stream_load_received_Bps'
            "
          >
            {{
              selected === "stream_load_received_Bps" ? "返回查询" : "接收吞吐"
            }}
          </button>
          <button
            title="全屏趋势"
            aria-label="全屏趋势"
            @click="expanded = true"
          >
            <Maximize2 />
          </button>
        </div>
      </div>
      <Segments label="趋势指标" class="query-metrics">
        <template v-for="{ key, title, icon } in metrics" :key="key">
          <button
            v-if="series[key]"
            class="kpi"
            :class="{ chosen: selected === key }"
            :aria-pressed="selected === key"
            :aria-disabled="!performance"
            :title="
              unitNotes[key] ||
              series[key].semantics + ' · ' + series[key].source
            "
            @click="performance && (selected = key)"
          >
            <span><component :is="icon" />{{ title }}</span>
            <strong
              >{{
                format(
                  series[key],
                  series[key].summary.current ?? latest(series[key])?.value,
                )
              }}<small>{{
                unit(series[key]) || (key === "connections" ? "个" : "")
              }}</small></strong
            >
            <small v-if="latest(series[key])"
              >最近 {{ date(latest(series[key]).at).slice(-8) }}</small
            >
            <small v-else-if="series[key].summary.total != null"
              >累计 {{ num(series[key].summary.total) }}</small
            >
            <small v-else>{{
              series[key].summary.coverage != null
                ? "覆盖 " + num(100 * series[key].summary.coverage, 1) + "%"
                : "暂无采样"
            }}</small>
          </button>
        </template>
      </Segments>
      <template v-if="performance && trend">
        <div class="trend-caption">
          <span>{{
            selected === "stream_load_received_Bps" ? "接收吞吐" : "当前时段"
          }}</span>
          <button
            v-if="metrics.slice(0, 2).some((m) => m.key === selected)"
            class="link"
            @click="$emit('metric', selected === 'read_qps' ? 0 : 1)"
          >
            指标详情
          </button>
          <small>{{ unit(trend) }}</small>
        </div>
        <Chart
          v-if="trend.points?.some((p: any) => p.value != null)"
          :data="trend"
          :color="colors[0]"
        />
        <div v-else class="empty">{{ trend.source || "所选范围暂无采样" }}</div>
        <Dialog
          v-if="expanded"
          class="trend-full"
          wide
          :title="trend.semantics"
          @close="expanded = false"
        >
          <Chart
            v-if="trend.points?.some((p: any) => p.value != null)"
            :data="trend"
            :color="colors[0]"
          />
          <div v-else class="empty">
            {{ trend.source || "所选范围暂无采样" }}
          </div>
          <small>{{ unit(trend) }} · 采样间隔 {{ trend.stepSec }} 秒</small>
        </Dialog>
      </template>
      <div class="empty" v-else>当前账号仅可查看指标摘要</div>
    </section>
    <div class="summary-aside">
      <button
        class="node-health"
        :aria-disabled="!can('node.view')"
        @click="can('node.view') && go('nodes')"
      >
        <span class="node-title"
          >节点在线<ArrowRight v-if="can('node.view')"
        /></span>
        <strong
          >{{ data.online ?? "—" }}
          <small>/ {{ data.total ?? "—" }}</small></strong
        >
        <span class="online-roles">
          <span v-for="k in ['fe', 'be']" :key="k">
            {{ k.toUpperCase() }}
            <meter
              v-if="data[k + 'Total'] && data[k + 'Online'] != null"
              :class="{ impaired: data[k + 'Online'] < data[k + 'Total'] }"
              :aria-label="k.toUpperCase() + ' 在线节点'"
              :max="data[k + 'Total']"
              :value="data[k + 'Online']"
            />
            <b
              >{{ data[k + "Online"] ?? "—" }} /
              {{ data[k + "Total"] ?? "—" }}</b
            >
          </span>
        </span>
      </button>
      <section class="panel resources">
        <div class="head">
          <h2>资源使用</h2>
          <button v-if="performance" class="link" @click="go('performance')">
            性能监控 <ArrowRight />
          </button>
        </div>
        <button
          v-for="(s, i) in data.kpis.slice(2, 4)"
          :key="s.metric"
          class="resource"
          :aria-disabled="!performance"
          :title="s.source"
          @click="performance && $emit('metric', Number(i) + 2)"
        >
          <component :is="i === 0 ? Cpu : MemoryStick" />{{ s.semantics }}
          <Chart
            v-if="s.points?.some((p: any) => p.value != null)"
            :data="s"
            small
            :color="colors[i === 0 ? 2 : 1]"
          />
          <b
            >{{ format(s, s.summary.current)
            }}{{ s.summary.current != null ? "%" : "" }}</b
          >
        </button>
        <button v-if="capacity" class="resource" @click="capacityOpen = true">
          <HardDrive /><span
            >存储使用率<small
              >{{ bytes(capacity.usedBytes) }} /
              {{ bytes(capacity.totalBytes) }}</small
            ></span
          >
          <meter
            v-if="capacity.totalBytes"
            aria-label="已用存储"
            :max="capacity.totalBytes"
            :value="capacity.usedBytes"
          />
          <b>{{
            capacity.totalBytes
              ? num((100 * capacity.usedBytes) / capacity.totalBytes, 1) + "%"
              : "—"
          }}</b>
        </button>
      </section>
    </div>
    <section class="panel summary-nodes" v-if="data.topNodes">
      <div class="head">
        <h2>
          节点概览 <small>{{ data.online }} / {{ data.total }} 在线</small>
        </h2>
        <button v-if="can('node.view')" class="link" @click="go('nodes')">
          全部节点 <ArrowRight />
        </button>
      </div>
      <Table
        :rows="nodes"
        :inspect="can('node.view') ? (r: any) => open('nodes', r) : undefined"
        :cols="{
          kind: '节点名称',
          displayAddress: '主机地址',
          role: '角色',
          state: '状态',
          cpuPct: 'CPU',
          memPct: '内存',
          diskPct: '磁盘',
        }"
      />
      <div class="row shortcuts">
        <button v-if="can('node.view')" class="link" @click="go('hosts')">
          主机资源
        </button>
        <button v-if="can('sql.connect')" class="link" @click="go('sessions')">
          当前连接
        </button>
        <button
          v-if="can('task.view')"
          class="link"
          @click="
            data.nav?.activeTaskId
              ? open('tasks', { id: data.nav.activeTaskId })
              : go('tasks')
          "
        >
          在途任务 {{ data.nav?.activeTaskCount }}
        </button>
      </div>
    </section>
    <section class="panel live-alarms" v-if="data.activeAlerts">
      <div class="head">
        <h2>
          活动告警
          <span :class="['badge', data.activeAlerts.length ? 'red' : 'gray']"
            >{{ data.activeAlerts.length
            }}{{ data.activeAlerts.length === 5 ? "+" : "" }}</span
          >
        </h2>
        <button class="link" @click="go('alerts')">
          告警中心 <ArrowRight />
        </button>
      </div>
      <button
        class="incident"
        v-for="a in data.activeAlerts"
        :key="a.id"
        @click="go('alerts', cid, { q: a.object })"
      >
        <span
          :class="a.severity === 'CRITICAL' ? 'red' : 'orange'"
          :title="label(a.severity)"
          ><CircleAlert v-if="a.severity === 'CRITICAL'" /><TriangleAlert
            v-else
        /></span>
        <span
          >{{ a.title
          }}<small>{{ label(a.severity) }} · {{ a.object }}</small></span
        >
        <small :title="date(a.lastAt)">{{ date(a.lastAt).slice(-8) }}</small>
      </button>
      <div class="empty" v-if="!data.activeAlerts.length">暂无活动告警</div>
    </section>
  </div>
  <Dialog
    v-if="capacityOpen && capacity"
    title="存储容量"
    @close="capacityOpen = false"
  >
    <div class="facts">
      <div
        v-for="(name, key) in {
          totalBytes: '总容量',
          usedBytes: '已使用',
          freeBytes: '剩余',
          growth24hBytes: '日增量',
        }"
      >
        <small>{{ name }}</small>
        <p>{{ bytes(capacity[key]) }}</p>
      </div>
    </div>
    <p>
      {{ capacity.breakdown }} · {{ label(capacity.quality) }} ·
      {{ date(capacity.asOf) }}
    </p>
    <template #footer
      ><button class="btn" @click="capacityOpen = false">关闭</button
      ><button
        v-if="can('storage.view')"
        class="primary"
        @click="go('storage')"
      >
        查看存储分析
      </button></template
    >
  </Dialog>
</template>

<style scoped>
.summary-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) clamp(320px, 26%, 440px);
  gap: var(--gutter);
}
.summary-grid > .panel:only-child {
  grid-column: 1/-1;
}
.query-focus,
.summary-aside,
.resources,
.live-alarms {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.query-focus > .head,
.resources > .head {
  margin-bottom: 12px;
}
.query-focus > .head .link[aria-pressed="true"] {
  background: var(--primary-soft);
  padding: 5px 9px;
  border-radius: 6px;
}
.query-metrics {
  display: flex;
  background: transparent;
  padding: 0;
  gap: 0;
  overflow: visible;
  border-bottom: 1px solid var(--line);
  border-radius: 0;
}
.query-metrics .kpi {
  border: 0;
  min-width: 0;
  flex: 1;
  border-radius: 0;
  padding: 10px 14px 14px;
  background: var(--surface);
  gap: 6px;
  box-shadow: none;
}
.query-metrics .kpi:enabled:hover {
  background: var(--hover);
}
.query-metrics .kpi.chosen {
  background: #f5f9fe;
  box-shadow: inset 0 -2px var(--blue);
}
.query-metrics .kpi span,
.query-metrics .kpi small {
  color: var(--muted);
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.query-metrics .kpi.chosen > span {
  color: var(--on-selected);
}
.query-metrics .kpi svg {
  width: 15px;
  height: 15px;
}
.query-metrics strong {
  display: flex;
  align-items: baseline;
  gap: 4px;
  font-size: clamp(20px, 1.85vw, 27px);
  letter-spacing: -0.6px;
  line-height: 1.3;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
  color: var(--ink);
}
.query-metrics strong small {
  font-weight: 400;
  letter-spacing: 0;
}
.query-metrics b {
  display: inline-flex;
  align-items: center;
}
.trend-caption {
  display: flex;
  align-items: center;
  gap: 16px;
  color: var(--muted);
  font-size: 12px;
  margin: 16px 0 4px;
}
.trend-caption span {
  display: flex;
  align-items: center;
  gap: 7px;
}
.trend-caption span:before {
  content: "";
  width: 16px;
  border-top: 2px solid var(--blue);
}
.trend-caption .link {
  margin-left: auto;
  font-size: 12px;
}
.trend-caption small:where(:not(.link + small)) {
  margin-left: auto;
}
.query-focus :deep(.chart) {
  flex: 1;
  min-height: 200px;
  height: 205px;
}
.query-focus .trend-full {
  padding: 0;
}
.query-focus :deep(.trend-full .dialog.wide) {
  width: 100%;
  height: 100%;
  max-height: none;
  border-radius: 0;
}
.query-focus :deep(.trend-full .dialog .chart) {
  height: calc(100dvh - 180px);
  min-height: 240px;
}
.summary-aside {
  gap: var(--gutter);
}
.node-health {
  text-align: left;
  flex-direction: column;
  align-items: stretch;
  justify-content: space-between;
  gap: 10px;
  padding: var(--card-pad);
  border: 1px solid var(--line);
  border-radius: var(--card-radius);
  background: var(--surface);
  color: var(--ink);
  flex: 1;
  min-height: 176px;
}
.node-health:not([aria-disabled="true"]):hover {
  border-color: var(--blue);
}
.node-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 16px;
  font-weight: 600;
}
.node-title svg {
  color: var(--blue);
}
.node-health strong {
  font-size: 30px;
  line-height: 1.2;
  font-weight: 600;
}
.node-health strong small {
  font-size: 16px;
  font-weight: 400;
}
.online-roles {
  display: grid;
  gap: 10px;
  color: var(--secondary);
  font-size: 13px;
}
.online-roles span {
  display: grid;
  grid-template-columns: 24px minmax(0, 1fr) auto;
  align-items: center;
  gap: 12px;
}
.online-roles b {
  grid-column: 3;
  font-weight: 500;
}
.online-roles meter {
  width: 100%;
  height: 12px;
  --fill: #359781;
}
.online-roles meter.impaired {
  --fill: #c07a22;
}
.online-roles meter::-webkit-meter-optimum-value {
  background: var(--fill);
}
.online-roles meter::-moz-meter-bar {
  background: var(--fill);
}
.resources {
  padding-bottom: 7px;
}
.resources .head {
  margin-bottom: 5px;
}
.resource {
  display: grid;
  grid-template-columns: 18px minmax(max-content, 1fr) minmax(0, 86px) 58px;
  gap: 10px;
  color: var(--secondary);
  min-height: 54px;
  text-align: left;
  font-size: 13px;
}
.resource + .resource {
  border-top: 1px solid #eff2f7;
}
.resource > svg {
  color: var(--muted);
}
.incident > span:first-child {
  color: var(--error);
  width: 26px;
  height: 26px;
}
.resource :deep(.small) {
  width: 100%;
  height: 32px;
  line-height: 1;
  margin: 0;
}
.resource b {
  grid-column: 4;
  color: var(--ink);
  text-align: right;
  font-size: 15px;
}
.resource small,
.incident span small {
  display: block;
  font-size: 11px;
}
.resource meter {
  width: 100%;
}
.resource meter::-webkit-meter-optimum-value {
  background: #7589a5;
}
.summary-nodes {
  padding: 0;
}
.summary-nodes .head {
  padding: var(--card-pad) var(--card-pad) 0;
}
.summary-nodes :deep(td),
.summary-nodes :deep(th) {
  padding-inline: 9px;
}
.summary-nodes :deep(td:first-child),
.summary-nodes :deep(th:first-child) {
  padding-left: var(--card-pad);
}
.shortcuts {
  padding: 12px var(--card-pad);
  border-top: 1px solid var(--line);
  flex-wrap: wrap;
  gap: 16px;
}
.shortcuts:empty {
  display: none;
}
.live-alarms {
  padding-bottom: 10px;
}
.live-alarms .head {
  margin-bottom: 6px;
}
.live-alarms .badge:before {
  display: none;
}
.live-alarms .empty {
  flex: 1;
  min-height: 100px;
}
.incident {
  text-align: left;
  padding: 15px 0;
  flex: 1;
  overflow-wrap: anywhere;
}
.incident:last-child {
  border: 0;
}
.incident > span:first-child {
  background: var(--error-bg);
  border-radius: 50%;
  flex: none;
  display: grid;
  place-content: center;
}
.incident > span.orange {
  color: #bd6716;
  background: var(--warning-bg);
}
.incident > small {
  white-space: nowrap;
}
.incident span small {
  margin-top: 4px;
  font-size: 12px;
}
@media (min-width: 1650px) {
  .query-focus :deep(.chart) {
    min-height: 260px;
  }
}
@media (max-width: 1190px) {
  .query-metrics .kpi {
    padding: 10px 8px;
    font-size: 12px;
  }
  .summary-grid {
    grid-template-columns: minmax(0, 1fr) 290px;
  }
  .resource {
    gap: 6px;
  }
  .summary-nodes :deep(td),
  .summary-nodes :deep(th) {
    padding-inline: 6px;
    font-size: 12px;
  }
}
@media (max-width: 980px) {
  .summary-grid {
    grid-template-columns: minmax(0, 1fr);
  }
  .summary-aside {
    display: grid;
    grid-template-columns: 1fr 1fr;
  }
}
@media (max-width: 680px) {
  .summary-aside {
    display: flex;
  }
  .query-focus {
    padding-inline: 11px;
  }
  .query-metrics .kpi {
    padding: 10px 6px;
    gap: 5px;
  }
  .query-metrics .kpi :is(span, small) {
    font-size: 11px;
    gap: 2px;
  }
  .query-metrics span svg {
    display: none;
  }
  .query-metrics strong {
    font-size: 18px;
  }
  .trend-caption {
    gap: 8px;
    font-size: 11px;
    flex-wrap: wrap;
  }
  .trend-caption span:before {
    width: 11px;
  }
  .node-health {
    min-height: 155px;
  }
  .summary-nodes :deep(tr > :nth-child(n + 5)) {
    display: none;
  }
  .summary-nodes :deep(.link) {
    font-size: 12px;
  }
}
</style>
