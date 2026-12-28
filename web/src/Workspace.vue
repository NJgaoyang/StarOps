<script setup lang="ts">
import { computed, inject, ref, watch } from "vue";
import { api, query, bytes, date, cid, can, confirm, ok } from "./api";

import Table from "./Table.vue";
import Studio from "./Studio.vue";
import Boards from "./Boards.vue";
import Logs from "./Logs.vue";
import Ding from "./Ding.vue";
import Alerts from "./Alerts.vue";
const { page, go, open, data, filters } = inject<any>("app");
const out = ref<any>({}),
  nodes = ref<any[]>([]),
  nodeId = ref(filters.value.nodeId || ""),
  selectedFe = ref(
    page.value === "sessions" ? filters.value.feNodeId || "" : "",
  ),
  find = ref(filters.value.connectionId || ""),
  failure = ref(""),
  running = ref(false),
  live = ref<any>({}),
  diff = ref(false);
const managing = ref(false);
async function control(row: any, stop: boolean) {
  if (managing.value) return;
  const cluster = cid.value;
  const title = stop ? "停止查询" : "断开连接";
  const impact = stop
    ? "仅停止当前查询，客户端连接将保留。"
    : "该客户端将断开，正在执行的任务也会被中断。";
  managing.value = true;
  try {
    if (
      !(await confirm(
        `确认对 ${row.account} 的连接 ${row.connectionId}（${row.fe === "代理入口" ? row.fe : "FE " + row.host}）执行「${title}」？${impact}`,
        title,
        title,
      ))
    )
      return;
    if (cluster !== cid.value || page.value !== "sessions") return;
    try {
      const result = await api(
        "desk/sessions/" + (stop ? "stop-query" : "disconnect"),
        {
          fe: row.fe,
          connectionId: row.connectionId,
          sessionKey: row.sessionKey,
          confirmed: true,
        },
      );
      ok(result.message);
    } finally {
      if (cluster === cid.value && page.value === "sessions") await read();
    }
  } finally {
    managing.value = false;
  }
}
const mappings: any = {
  hosts: {
    endpoint: "采集来源",
    name: "共用主机的节点",
    cores: "逻辑核",
    cpuPct: "CPU",
    memPct: "内存",
    capacity: "总内存",
    free: "可用内存",
    observedAt: "观测时间",
  },
  sessions: {
    clientMasked: "客户端（脱敏）",
    connectionId: "连接 ID",
    account: "账号",
    host: "所属 FE",
    database: "当前库",
    activity: "会话状态",
    ageSec: "持续秒数",
    since: "建连时间",
  },
  groups: {
    name: "资源组",
    cpu: "CPU 权重",
    priority: "独占核",
    memory: "内存限制",
    value: "并发限制",
    disk: "落盘阈值",
    note: "大查询行数限制",
    count: "活跃查询",
  },
  parameters: {
    key: "参数",
    name: "节点",
    value: "当前值",
    before: "上次值",
    since: "快照时间",
    change: "对比",
    restart: "生效影响",
  },
};
const scope = ref(""),
  items = computed(() =>
    (out.value.items || []).filter(
      (r: any) =>
        (!selectedFe.value || selectedFe.value === r.fe) &&
        (!diff.value || r.change !== "一致") &&
        JSON.stringify(r).toLowerCase().includes(find.value.toLowerCase()),
    ),
  );

const showLive = computed(
  () => ["groups", "sessions"].includes(page.value) && can("sql.view"),
);
const liveFailure = ref("");
const sessionStats = computed(() => {
  const rows = items.value;
  const idle = rows.filter((r: any) => r.command === "Sleep").length;
  return { total: rows.length, idle, active: rows.length - idle };
});
const focus = computed(() =>
  live.value.items
    ?.filter(
      (r: any) =>
        (!selectedFe.value || r.feNodeId === selectedFe.value) &&
        (!scope.value || r.resourceGroup === scope.value),
    )
    .map((r: any) => ({
      ...r,
      feAddress:
        out.value.nodes?.find((n: any) => n.id === r.feNodeId)?.host ||
        r.feNodeId,
    })),
);
let epoch = 0;
async function loadLive(serial: number) {
  liveFailure.value = "";
  try {
    const result = await api("queries/live?limit=200", undefined, "GET", true);
    if (serial === epoch) live.value = result;
  } catch (e: any) {
    if (serial === epoch && e.name !== "AbortError") {
      live.value = {};
      liveFailure.value = "运行中查询读取失败";
    }
  }
}
async function read() {
  const serial = ++epoch,
    p = page.value;
  if (!mappings[p]) return;
  running.value = true;
  failure.value = "";
  try {
    if (p === "parameters" && !nodes.value.length)
      nodes.value = (await api("nodes?limit=200")).items;
    if (p === "parameters" && !nodeId.value) nodeId.value = nodes.value[0]?.id;
    let a = await api(
      "desk/" + p + (p === "parameters" ? query({ nodeId: nodeId.value }) : ""),
    );
    if (p === "sessions") {
      if (
        serial === epoch &&
        (a.scope === "入口快照" ||
          !a.nodes?.some((n: any) => n.id === selectedFe.value))
      )
        selectedFe.value = "";
      for (const row of a.items)
        row.activity =
          row.command === "Sleep"
            ? "空闲"
            : row.command === "Query"
              ? "执行中"
              : row.command;
      if (serial === epoch && showLive.value) void loadLive(serial);
    }
    if (p === "groups" && showLive.value) {
      await loadLive(serial);
      if (serial !== epoch) return;
      if (live.value.items)
        for (let r of a.items) {
          r.count = live.value.items.filter(
            (v: any) => v.resourceGroup === r.name,
          ).length;
          if (r.value === "null") r.value = "未设置";
        }
    }
    if (p === "hosts")
      a.items.forEach((r: any) => {
        r.capacity = bytes(r.total);
        r.free = bytes(r.available);
      });
    if (serial === epoch) out.value = Array.isArray(a) ? { items: a } : a;
  } catch (e: any) {
    if (e.name !== "AbortError" && serial === epoch) {
      out.value = {};
      failure.value = e.message;
    }
  } finally {
    if (serial === epoch) running.value = false;
  }
}
watch([data, nodeId], read, { immediate: true });
</script>
<template>
  <Studio v-if="['editor', 'history'].includes(page)" />
  <Boards v-else-if="page === 'boards'" />
  <Logs v-else-if="['logs', 'diagnostic'].includes(page)" />
  <Ding v-else-if="page === 'channels'" />
  <Alerts v-else-if="['rules', 'deliveries'].includes(page)" />
  <template v-else>
    <section class="panel">
      <Teleport to="#page-filters">
        <select
          v-if="
            page === 'sessions' &&
            out.nodes?.length > 1 &&
            out.scope !== '入口快照'
          "
          v-model="selectedFe"
          aria-label="筛选 FE"
        >
          <option value="">全部 FE</option>
          <option v-for="n in out.nodes" :key="n.id" :value="n.id">
            {{ n.host }}
          </option>
        </select>
        <select
          v-if="page === 'parameters'"
          v-model="nodeId"
          aria-label="基准节点"
        >
          <option v-for="n of nodes" :value="n.id">
            {{ n.kind }} · {{ n.displayAddress || n.host }}
          </option>
        </select>
        <label v-if="page === 'parameters'"
          ><input type="checkbox" v-model="diff" /> 仅差异</label
        >
        <input
          type="search"
          aria-label="筛选当前结果"
          v-model="find"
          placeholder="筛选当前结果"
        />
      </Teleport>
      <div class="head" v-if="page === 'sessions'">
        <h2>
          当前会话
          <small v-if="out.ready"
            >共 {{ sessionStats.total }} 条　活跃
            {{ sessionStats.active }}　空闲 {{ sessionStats.idle }}</small
          >
        </h2>
        <small v-if="out.scope">{{ out.scope }} · {{ date(out.asOf) }}</small>
      </div>
      <p class="note warn" v-for="w of out.warnings">{{ w }}</p>
      <p class="note warn" v-if="failure">
        {{ failure }} <button class="link" @click="read">重试</button>
      </p>
      <Table :rows="items" :cols="mappings[page]" :aria-busy="running">
        <template #empty>{{
          running
            ? "读取中…"
            : failure
              ? "读取失败"
              : !out.items?.length && out.message && page !== "parameters"
                ? out.message
                : "暂无匹配数据"
        }}</template>
        <template #default="{ row }" v-if="page === 'groups'">
          <button class="link" @click="scope = row.name">查看组内查询</button>
        </template>
        <template
          #default="{ row }"
          v-else-if="
            page === 'sessions' && (can('sql.cancel') || can('sql.disconnect'))
          "
        >
          <button
            v-if="can('sql.cancel')"
            class="link"
            :disabled="managing || !row.sessionKey || !row.activeQuery"
            :title="
              row.command === 'Sleep'
                ? '空闲连接没有运行中的查询'
                : !row.activeQuery
                  ? '未能确认当前查询 ID'
                  : '停止当前查询并保留连接'
            "
            @click="control(row, true)"
          >
            停止查询
          </button>
          <button
            v-if="can('sql.disconnect')"
            class="link red"
            :disabled="managing || !row.sessionKey"
            @click="control(row, false)"
          >
            断开连接
          </button>
        </template>
      </Table>
    </section>
    <section class="panel" v-if="showLive">
      <div class="head">
        <h2>
          运行中查询 · {{ scope || "全部可见" }}
          <small>显示 {{ focus?.length || 0 }} / {{ live.total || 0 }}</small>
        </h2>
        <div class="row">
          <button v-if="scope" class="link" @click="scope = ''">全部组</button
          ><button
            class="link"
            @click="go('sql', cid, { live: true, sqlScope: 'BUSINESS' })"
          >
            进入 SQL 分析
          </button>
        </div>
      </div>
      <p v-if="liveFailure" class="note warn">{{ liveFailure }}</p>
      <Table
        v-else
        :rows="focus || []"
        :cols="{
          queryId: '查询 ID',
          connectionId: '连接',
          feAddress: 'FE',
          account: '账号',
          elapsedMs: '运行时长',
          memoryBytes: '内存',
          scanBytes: '扫描',
          resourceGroup: '资源组',
          lastSeen: '最近观测',
        }"
        ><template #empty>暂无运行中的查询</template
        ><template #default="{ row }"
          ><button class="link" @click="open('query', row)">
            详情
          </button></template
        ></Table
      >
    </section>
  </template>
</template>
