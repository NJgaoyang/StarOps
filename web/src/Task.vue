<script setup lang="ts">
import { inject, onMounted, onUnmounted, ref } from "vue";
import {
  root,
  api,
  copy,
  cid,
  query,
  date,
  label,
  can,
  confirm,
  ok,
} from "./api";
import Table from "./Table.vue";
const { row, go, open, load, close } = inject<any>("app");
const task = ref(row.value),
  report = ref<any>(),
  events = ref<any[]>([]),
  visible = ref(false);
const gap = ref(false);
let stream: EventSource,
  clock: ReturnType<typeof setTimeout>,
  retry: ReturnType<typeof setTimeout>,
  closed = false;
const path = "tasks/" + row.value.id;
const link =
  location.origin +
  location.pathname +
  "#/c/" +
  cid.value +
  "/tasks/" +
  row.value.id;
const info = ref<any>(),
  audit = ref<any[]>([]);
async function review() {
  info.value = (await api("desk/activity?taskId=" + row.value.id)).items[0];
  if (can("audit.view"))
    audit.value = (await api("desk/traces?taskId=" + row.value.id)).items;
}
function append(e: any) {
  if (e.eventNo > (events.value.at(-1)?.eventNo || 0)) {
    if (e.eventNo !== (events.value.at(-1)?.eventNo || 0) + 1) gap.value = true;
    events.value.push(e);
    if (events.value.length > 2000) events.value.shift();
  }
}
const last = () => events.value.at(-1)?.eventNo || 0;
const reconnecting = ref(false);
function retryStream() {
  stream?.close();
  if (closed) return;
  reconnecting.value = true;
  clearTimeout(retry);
  retry = setTimeout(connect, 1200);
}
async function connect() {
  try {
    if (!report.value) report.value = await api(path + "/report");
    if (closed) return;
    const after = last();
    let cursor = "";
    do {
      const h = await api(
        path + "/history" + query({ after, cursor, limit: 200 }),
        undefined,
        "GET",
        true,
      );
      if (closed) return;
      h.items.forEach(append);
      cursor = h.cursor;
    } while (cursor);
    reconnecting.value = false;
    if (task.value.endedAt) {
      if (last() < task.value.lastEventNo) gap.value = true;
      stop();
      return;
    }
    stream = new EventSource(
      "/api/v1" + root() + "/" + path + "/events?after=" + last(),
    );
    stream.addEventListener("gap", () => (gap.value = true));
    stream.addEventListener("revoked", () => {
      stop();
      events.value = [];
      report.value = undefined;
      close();
      load();
    });
    stream.onmessage = (e) => append(JSON.parse(e.data));
    stream.onerror = retryStream;
  } catch (e: any) {
    if (e.name !== "AbortError") retryStream();
  }
}
async function poll() {
  if (closed) return;
  try {
    const current = await api(path, undefined, "GET", true);
    if (closed) return;
    task.value = current;
    if (current.endedAt && current.lastEventNo <= last()) {
      stop();
      load();
      return;
    }
  } catch (e: any) {
    if (e.name === "AbortError") return;
  }
  if (!closed) clock = setTimeout(poll, 1500);
}
onMounted(() => {
  connect();
  if (!task.value.endedAt) clock = setTimeout(poll, 1500);
});
function stop() {
  closed = true;
  clearTimeout(clock);
  clearTimeout(retry);
  stream?.close();
}
onUnmounted(stop);
async function control(action: string) {
  const t = task.value;
  if (["RETRY", "RESUME"].includes(action)) {
    let r = report.value;
    open("operation", t, {
      action: t.action,
      scope: t.scope,
      resumeTaskId: t.id,
      control: action,
      nodeIds: ["BATCH", "SINGLE"].includes(t.scope) ? r.targets : undefined,
      resourceId: t.scope === "WORKLOAD" ? r.targets[0] : undefined,
    });
    return;
  }
  if (!(await confirm("确认" + label(action) + "任务 #" + t.id + "？"))) return;
  task.value = await api(path + "/control", {
    action,
    version: t.version,
    reason: label(action),
  });
  load();
}
</script>
<template>
  <p v-if="reconnecting" class="note">正在重新连接并补齐任务日志…</p>
  <p v-if="gap" class="note warn">
    部分历史日志已过期或不连续，请核对审计记录。
  </p>
  <div class="between">
    <h2>#{{ task.id }}　{{ task.title }} · {{ label(task.state) }}</h2>
    <div class="row">
      <button class="btn" v-for="a in task.allowedControls" @click="control(a)">
        {{ label(a) }}
      </button>
    </div>
  </div>
  <p>
    {{ task.actor }}　{{ date(task.createdAt) }}　已完成
    {{ task.completedSteps }} / {{ task.totalSteps }}　{{ task.failureCode }}
  </p>
  <p>
    开始 {{ date(task.startedAt) }}　结束 {{ date(task.endedAt) }}　耗时
    {{
      task.durationMs == null
        ? "—"
        : (task.durationMs / 1000).toFixed(1) + " 秒"
    }}
  </p>
  <div class="row tools">
    <button class="btn" @click="copy(link)">复制任务链接</button
    ><button class="btn" @click="review">只读对账与审计</button>
    <button
      class="link"
      v-for="id of Array.from(
        new Set<string>(task.steps?.map((v: any) => v.nodeId).filter(Boolean)),
      )"
      v-show="can('node.logs')"
      @click="go('logs', cid, { nodeId: id })"
    >
      节点 #{{ id }} 日志
    </button>
  </div>
  <template v-if="info"
    ><p class="note">
      预检 #{{ info.target }} · 互斥 {{ info.lease || "未持有" }} · 租约至
      {{ info.until || "—" }} · 最近事件 #{{ info.count }} · 步骤
      {{ info.sequence }} {{ info.status }}
      {{ info.reason }}。对照节点实际状态与最后回执，未确认前保留锁。
    </p>
    <Table
      :rows="audit"
      :cols="{
        at: '时间',
        actor: '操作人',
        action: '动作',
        status: '结果',
        code: '请求编号',
      }"
  /></template>
  <progress :value="task.completedSteps" :max="task.totalSteps"></progress>
  <p v-if="task.requiresReconciliation" class="note warn">
    回执不明确，集群锁仍保留，须先核对实际状态。
  </p>
  <div class="head">
    <h2>执行步骤</h2>
    <button class="link" @click="visible = !visible">提交时预检报告</button>
  </div>
  <div v-if="visible && report" class="note">
    <p v-for="a in report.checks">
      {{ label(a.verdict) }} · {{ a.evidence.message }}
    </p>
    <small>计划摘要 {{ report.planHash }}</small>
  </div>
  <Table
    :rows="task.steps"
    :cols="{
      seq: '顺序',
      target: '目标',
      action: '动作',
      attempt: '尝试',
      state: '状态',
      startedAt: '开始时间',
      endedAt: '结束时间',
      errorCode: '错误',
    }"
  />
  <div class="head">
    <h2>任务日志</h2>
    <button
      class="link"
      @click="api(path + '/logs?through=' + task.lastEventNo)"
    >
      导出日志
    </button>
  </div>
  <pre
    class="console"
  ><div v-for="e in events">{{e.eventNo}}　{{date(e.time,true)}}　{{e.message}}</div></pre>
  <div v-for="d in task.deliveries">
    通知 · {{ label(d.state) }}　{{ d.reason }}
  </div>
</template>
