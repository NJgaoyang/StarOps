<script setup lang="ts">
import { computed, inject, watch, ref } from "vue";
import { Database, ChevronDown, ChevronUp, RotateCw } from "lucide-vue-next";
import { api, bytes, date, num, ok } from "./api";
import ConfigDialog from "./ConfigDialog.vue";
const { data, load } = inject<any>("app");
const meta = ref<any>(),
  draft = ref<any>(),
  preview = ref<any>(),
  busy = ref(false),
  expanded = ref(false),
  trend = ref(false);
const fields: Record<string, string> = {
  rawMetricHours: "原始指标",
  minuteDays: "分钟指标",
  quarterHourDays: "15 分钟指标",
  storageDays: "存储采样",
  executionDays: "业务 SQL",
  collectorDays: "采集 SQL",
  profileDays: "执行计划",
  loadDays: "导入与写入事件",
  editorDays: "编辑器查询历史",
  taskLogDays: "已结束任务日志",
  auditDays: "操作审计",
};
const labels: Record<string, string> = {
  ...fields,
  loadDays: "导入任务",
  io: "写入事件",
  latency: "延迟分布",
  auditLatency: "审计耗时分布",
  templates: "未引用的 SQL 模板",
  unlinked: "未关联 SQL 事件",
  hourly: "SQL 小时汇总",
  objects: "存储对象快照",
  collectorDaysDetails: "采集 SQL 关联记录",
  executionDaysDetails: "业务 SQL 关联记录",
};
const last = computed(() => meta.value?.last);
const delta = (n: number, fmt: (v: number) => string = num) =>
  n == null ? "—" : (n < 0 ? "−" : n > 0 ? "+" : "") + fmt(Math.abs(n));
async function refresh(force = false) {
  busy.value = true;
  try {
    meta.value = await api("metadata" + (force ? "?refresh=1" : ""));
  } finally {
    busy.value = false;
  }
}
const props = defineProps<{ visible: boolean }>();
watch(
  () => props.visible,
  (shown) => {
    if (shown && !meta.value && !busy.value) refresh();
  },
  { immediate: true },
);
function edit() {
  draft.value = {
    expectedVersion: data.value.cluster.version,
    retention: { ...data.value.retention },
  };
}
async function save() {
  busy.value = true;
  try {
    await api("metadata", draft.value, "PUT");
    draft.value = undefined;
    ok("保留策略已保存");
    await load();
  } finally {
    busy.value = false;
  }
}
async function inspect() {
  busy.value = true;
  try {
    preview.value = await api("metadata/preview");
  } finally {
    busy.value = false;
  }
}
async function clean() {
  busy.value = true;
  try {
    const result = await api("metadata/cleanup", {
      before: preview.value.before,
      expectedVersion: preview.value.version,
    });
    preview.value = undefined;
    ok("本批已清理 " + num(result.total) + " 条记录");
    await refresh(true);
  } finally {
    busy.value = false;
  }
}
defineExpose({ edit, busy });
</script>
<template>
  <section v-if="visible" class="panel capacity">
    <div class="list-tools">
      <h2>
        <Database aria-hidden="true" />元数据库容量
        <small v-if="meta"
          >{{ meta.name }} · 全平台 · {{ date(meta.at) }}</small
        >
      </h2>
      <div class="tool-set tool-end">
        <button class="btn" :disabled="busy" @click="refresh(true)">
          <RotateCw />重新统计
        </button>
        <button
          v-if="meta"
          class="btn"
          :aria-expanded="expanded"
          @click="expanded = !expanded"
        >
          {{ expanded ? "收起明细" : "各表明细"
          }}<ChevronUp v-if="expanded" /><ChevronDown v-else />
        </button>
      </div>
    </div>
    <template v-if="meta">
      <div class="stats">
        <div>
          <small>数据与索引</small><strong>{{ bytes(meta.totalBytes) }}</strong>
        </div>
        <div>
          <small>记录总数</small><strong>{{ num(meta.rowCount) }}</strong>
        </div>
        <div :title="meta.baselineAt && date(meta.baselineAt)">
          <small>较昨日占用</small
          ><strong>{{
            meta.baselineAt ? delta(meta.bytesChange, bytes) : "暂无基线"
          }}</strong>
        </div>
        <div>
          <small>较昨日记录</small
          ><strong>{{
            meta.baselineAt ? delta(meta.rowsChange) : "暂无基线"
          }}</strong>
        </div>
      </div>
      <template v-if="expanded">
        <div class="list-tools">
          <h2>{{ trend ? "近 30 天容量变化" : "各表占用" }}</h2>
          <button class="btn tool-end" @click="trend = !trend">
            {{ trend ? "查看各表" : "查看趋势" }}
          </button>
        </div>
        <div class="scroll" tabindex="0">
          <table v-if="trend">
            <thead>
              <tr>
                <th>日期</th>
                <th>占用空间</th>
                <th>记录数</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r of [...meta.trend].reverse()" :key="r.day">
                <td>{{ r.day }}</td>
                <td>{{ bytes(r.totalBytes) }}</td>
                <td>{{ num(r.rowCount) }}</td>
              </tr>
            </tbody>
          </table>
          <table v-else>
            <thead>
              <tr>
                <th>表名</th>
                <th>记录数</th>
                <th>较昨日记录</th>
                <th>数据</th>
                <th>索引</th>
                <th>合计</th>
                <th>较昨日占用</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r of meta.tables" :key="r.name">
                <td>{{ r.name }}</td>
                <td>{{ num(r.rowCount) }}</td>
                <td>{{ delta(r.rowsChange) }}</td>
                <td>{{ bytes(r.dataBytes) }}</td>
                <td>{{ bytes(r.indexBytes) }}</td>
                <td>{{ bytes(r.totalBytes) }}</td>
                <td>{{ delta(r.bytesChange, bytes) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>
    </template>
    <div class="list-tools management">
      <div>
        <h2>
          数据保留
          <span
            class="badge"
            :class="data.retention?.autoClean ? 'green' : 'orange'"
            >{{
              data.retention?.autoClean ? "自动清理已开启" : "自动清理已关闭"
            }}</span
          >
        </h2>
        <small
          >{{ data.cluster?.name }} ·
          {{
            last?.at
              ? date(last.at) +
                " " +
                last.mode +
                (last.failed
                  ? "清理失败，将重试"
                  : "清理 " +
                    num(last.total) +
                    " 条" +
                    (last.blocked
                      ? "，运维期间暂缓 SQL 清理"
                      : last.pending
                        ? "，可能仍有过期数据"
                        : ""))
              : "暂无清理记录"
          }}</small
        >
      </div>
      <div class="tool-set tool-end">
        <button class="btn" :disabled="busy" @click="inspect">预览清理</button>
        <button class="primary" :disabled="busy" @click="edit">保留策略</button>
      </div>
    </div>
  </section>
  <ConfigDialog
    v-if="draft"
    :title="'保留策略 · ' + data.cluster.name"
    :model="draft"
    :busy="busy"
    @close="draft = undefined"
    @submit="save"
  >
    <label v-for="(label, key) in fields" :key="key"
      >{{ label }}（{{ key === "rawMetricHours" ? "小时" : "天" }}）
      <input
        v-model.number="draft.retention[key]"
        type="number"
        required
        min="1"
        :max="key === 'rawMetricHours' ? 87600 : 3650"
      />
    </label>
    <label style="align-self: end"
      ><input
        type="checkbox"
        v-model="draft.retention.autoClean"
      />自动清理过期数据</label
    >
    <small class="full">缩短期限将清理超期记录。</small>
  </ConfigDialog>
  <ConfigDialog
    v-if="preview"
    :title="'清理预览 · ' + data.cluster.name"
    :busy="busy"
    :disabled="!preview.total"
    submit-label="确认清理本批"
    @submit="clean"
    @close="preview = undefined"
  >
    <strong class="full"
      >本批预计删除
      {{ num(preview.total) }} 条过期记录，删除后不可恢复。</strong
    >
    <small class="full" v-if="preview.blocked"
      >运维任务执行中，暂缓清理 SQL 和执行计划。</small
    >
    <small class="full" v-if="preview.pending">仍有待清理记录</small>
    <div class="scroll full">
      <table>
        <thead>
          <tr>
            <th>记录类型</th>
            <th>本批条数</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="item in preview.items" :key="item.key">
            <td>{{ labels[item.key] }}</td>
            <td>{{ num(item.count) }}</td>
          </tr>
        </tbody>
      </table>
    </div>
  </ConfigDialog>
</template>
<style scoped>
.capacity h2 {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.capacity small {
  font-size: 12px;
  color: var(--muted);
  font-weight: 400;
}
.capacity .scroll {
  max-height: 360px;
}
.stats {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(155px, 100%), 1fr));
  gap: 16px;
  padding: 16px 0;
}
.stats strong {
  display: block;
  font-size: 19px;
  margin-top: 6px;
  font-variant-numeric: tabular-nums;
}
.management {
  border-top: 1px solid var(--line);
  padding-top: 16px;
  margin: 8px 0 0;
}
.management h2 {
  margin: 0 0 4px;
}
</style>
