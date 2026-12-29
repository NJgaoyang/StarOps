<script setup lang="ts">
import { hasTrend } from "./trend.mjs";
import { computed, inject, ref, watch, onMounted } from "vue";
import {
  api,
  num,
  can,
  admin,
  confirm,
  requestText,
  ok,
  display,
  label,
  tone,
  date,
  clean,
  query,
  cid,
  session,
} from "./api";
import Dialog from "./Dialog.vue";
import Table from "./Table.vue";
import { Chart } from "./lazy";
import Plan from "./Plan.vue";
import QueryDetail from "./QueryDetail.vue";
import Access from "./Access.vue";
import Scene from "./Scene.vue";
import Task from "./Task.vue";
const { drawer, row, draft, open, close, dirty, current, data, go, load } =
  inject<any>("app");
const titles: any = {
  nodes: "节点详情",
  query: "SQL 执行详情",
  inspection: "巡检报告",
  alerts: "告警详情",
  mvs: "物化视图",

  audit: "审计详情",
  partitions: "分区明细",
  operation: "运维操作",
  tasks: "运维任务",
  ssh: "SSH 配置",
  logs: "运行日志",

  grant: "权限管理",
  bindings: "凭据管理",
  policy: "采样与变更",
  rules: "告警规则",
};
const t = drawer.value,
  r = row.value,
  d = draft.value,
  form = ref<any>({}),
  info = ref<any>(),
  list = ref<any[]>([]),
  bindings = ref<any[]>([]),
  ready = ref(false),
  busy = ref(false),
  report = ref<any>(),
  confirmKey = ref(""),
  windows = ref<any[]>([]),
  sshNodes = ref<any[]>([]),
  tickets = ref<any[]>([]),
  search = ref<any>({ source: "INFO" }),
  logs = ref<any>();
const names: any = {
  name: "名称",
  role: "角色",
  kind: "类型",
  host: "主机",
  state: "状态",
  approvalState: "资产审批",
  startedAt: "启动时间",
  uptimeSec: "运行秒数",
  cpuPct: "CPU",
  memPct: "内存",
  diskPct: "磁盘",
  lastHeartbeat: "最近心跳",
  engineId: "引擎标识",
  engineVersion: "构建版本",
  reason: "原因",
  triggerRuleVersion: "规则版本",
  title: "标题",
  object: "对象",
  severity: "级别",
  advice: "建议",
  errorMasked: "错误",
  table: "目标表",
  database: "数据库",
  type: "方式",
  schedule: "调度",
  baseTables: "基表",
  lastRunAt: "最近运行",
  label: "标签",
  loadedRows: "已导入",
  durationMs: "耗时",
  progressPct: "进度",
  definitionMasked: "定义",
  actor: "操作人",
  action: "动作",
  at: "时间",
  target: "对象",
  outcome: "结果",
  requestId: "请求标识",
  mode: "模式",
  passed: "通过",
  attention: "需关注",
  unknown: "未知",
  total: "总项数",
  httpPort: "HTTP 端口",
  queryPort: "查询端口",
  servicePort: "服务端口",
};
const actionList = computed(() =>
  d.scope === "WORKLOAD"
    ? [d.action]
    : d.action === "ROLLING_RESTART"
      ? [d.action]
      : ["START", "STOP", "RESTART"].filter((k) =>
          d.scope === "CLUSTER"
            ? can("cluster.lifecycle")
            : can("node." + k.toLowerCase()),
        ),
);
const windowed = computed(
  () =>
    form.value.scope === "CLUSTER" &&
    ["STOP", "RESTART"].includes(form.value.action),
);
const subject =
  r.kind && r.host
    ? r.kind + " · " + (r.displayAddress || r.host)
    : r.name || r.username;
const fields = computed(() =>
  Object.entries(
    t === "nodes"
      ? {
          kind: "节点名称",
          displayAddress: "主机地址",
          role: "角色",
          state: "状态",
          name: "引擎节点名",
          host: "上报主机",
          ...Object.fromEntries(
            Object.entries(names).filter(
              ([k]) => !["kind", "role", "state", "name", "host"].includes(k),
            ),
          ),
        }
      : names,
  ).filter(([k]) => info.value?.[k] != null),
);
const configuration = [
  "rules",
  "policy",
  "bindings",
  "ssh",
  "grant",
  "operation",
].includes(t);
let baseline = "";
watch(
  form,
  () => {
    if (ready.value && configuration && t !== "grant")
      dirty.value = JSON.stringify(form.value) !== baseline;
  },
  { deep: true, flush: "sync" },
);
async function dismiss() {
  if (busy.value && t !== "logs") return;
  if (dirty.value && !(await confirm("尚有未保存的修改，确认放弃？"))) return;
  dirty.value = false;
  close();
}
async function selectAction() {
  report.value = null;
  confirmKey.value = "";
  delete form.value.maintenanceWindowId;
  if (windowed.value) {
    windows.value = await api(
      "maintenance-windows?action=" + form.value.action,
    );
    form.value.maintenanceWindowId = windows.value[0]?.id;
  }
}
async function submit() {
  busy.value = true;
  try {
    const f = form.value;
    if (t === "operation") {
      if (!report.value) {
        if (can("node.view"))
          roles.value = Object.fromEntries(
            (await api("nodes?limit=200")).items.map((n: any) => [
              n.id,
              n.role,
            ]),
          );
        report.value = await api("preflights", clean(f));
        return;
      }
      let payload = {
        preflightId: report.value.preflightId,
        planHash: report.value.planHash,
        acknowledged: report.value.checks
          .filter((a: any) => a.verdict === "WARN")
          .map((a: any) => a.key),
        confirmClusterKey: windowed.value ? confirmKey.value : undefined,
      };
      const task = d.control
        ? await api("tasks/" + r.id + "/control", {
            ...payload,
            action: d.control,
            reason: f.reason,
            version: r.version,
          })
        : await api("tasks", payload);
      dirty.value = false;
      await go("tasks");
      open("tasks", task);
      return;
    }
    if (t === "policy") await api("settings", f, "PUT");
    if (t === "bindings") await api("bindings", f);
    if (t === "rules") await api("rules/thresholds", f, "PUT");
    if (t === "ssh") {
      let items = sshNodes.value.map((a, i) => ({
        ticket: tickets.value[i].ticket,
        draft: sshDraft(a),
      }));
      if (items.length > 1) await api("ssh/batch", { items });
      else await api("nodes/" + r.id + "/ssh", items[0], "PUT");
    }
    dirty.value = false;
    ok();
    close();
    await load(true);
  } finally {
    busy.value = false;
  }
}
async function readLogs() {
  if (busy.value) return;
  busy.value = true;
  failure.value = "";
  const params = clean(search.value);
  try {
    logs.value = await api(
      "nodes/" + r.id + "/logs" + query({ ...params, limit: 200 }),
      undefined,
      "GET",
      true,
    );
    logs.value.params = params;
  } catch (e: any) {
    logs.value = undefined;
    failure.value = e.message || "读取失败，请稍后重试";
  } finally {
    busy.value = false;
  }
}
function sshDraft(n: any) {
  return {
    ...form.value,
    host: n.host,
    version: n.version,
    hostKeySha256: n.fingerprint,
  };
}
async function testSsh() {
  tickets.value = [];
  busy.value = true;
  try {
    for (const node of sshNodes.value)
      tickets.value.push(
        await api("nodes/" + node.nodeId + "/ssh/test", sshDraft(node)),
      );
  } finally {
    busy.value = false;
  }
}
const roles = ref<any>({});
const printable = () => window.print();
const canSave = computed(
  () =>
    !busy.value &&
    (t !== "operation" ||
      !report.value ||
      (report.value.verdict !== "BLOCK" &&
        (!windowed.value || confirmKey.value === current.value.clusterKey))) &&
    (t !== "ssh" ||
      (tickets.value.length === sshNodes.value.length &&
        tickets.value.every((i) => i.verdict === "PASS"))),
);
async function approve() {
  const evidenceRef = await requestText(
    "核验并批准资产",
    "本机证据别名",
    (v) => /^[A-Za-z0-9_-]{1,64}$/.test(v),
    "请输入 1 至 64 位字母、数字、下划线或短横线",
  );
  if (!evidenceRef) return;
  await api("nodes/" + r.id + "/approve", {
    expectedEngineId: r.engineId,
    expectedVersion: r.version,
    evidenceRef,
  });
  ok();
  close();
  load();
}
const failure = ref("");
onMounted(async () => {
  try {
    info.value = r;
    switch (t) {
      case "nodes": {
        const detail = await api("nodes/" + r.id);
        info.value = {
          ...detail,
          ...detail.node,
          ...(can("node.config") ? await api("nodes/" + r.id + "/config") : {}),
        };
        if (can("sql.view"))
          list.value = (await api("nodes/" + r.id + "/queries")).items;
        break;
      }
      case "alerts":

      case "mvs":
        info.value = await api(t + "/" + r.id);
        break;
      case "inspection":
        info.value = await api("inspections/" + r.id);
        break;
      case "policy": {
        let v = data.value;
        form.value = {
          expectedVersion: v.cluster.version,
          opsEnabled: v.opsEnabled,
          retention: { ...v.retention },
          scrapeSec: v.scrapeSec,
        };
        break;
      }
      case "bindings":
        list.value = (await api("bindings")).items.filter(
          (b: any) => b.purpose !== "DING",
        );
        form.value = { purpose: current.value?.webMonitor ? "SSH" : "MONITOR" };
        break;
      case "rules": {
        let v = await api("rules/thresholds");
        list.value = v.rules.filter((v: any) =>
          ["cpuPct", "memPct", "diskPct", "latencyP95Ms"].includes(v.key),
        );
        form.value = {
          expectedVersion: v.version,
          ...Object.fromEntries(
            list.value.map((a: any) => [a.key, a.rule.threshold]),
          ),
        };
        break;
      }
      case "operation": {
        const { control, ...request } = d;
        form.value = {
          ...request,
          action: actionList.value.includes(d.action)
            ? d.action
            : actionList.value[0],
          graceful: true,
          drainTimeoutSec: 60,
          reason: d.control ? r.title : "",
        };
        await selectAction();
        break;
      }
      case "logs":
        await readLogs();
        break;
      case "ssh": {
        bindings.value = (await api("bindings?purpose=SSH")).items;
        sshNodes.value = await Promise.all(
          (d.nodes || [r]).map((n: any) => api("nodes/" + n.id + "/ssh")),
        );
        const {
          user,
          authMode,
          port,
          template,
          installDir,
          timeoutSec,
          credentialAlias,
        } = sshNodes.value[0];
        form.value = {
          user,
          authMode,
          port,
          template,
          installDir,
          timeoutSec,
          secretId:
            bindings.value.find((v) => v.name === credentialAlias)?.id ||
            bindings.value[0]?.id,
        };
        break;
      }
    }
    baseline = JSON.stringify(form.value);
    ready.value = true;
  } catch (e) {
    failure.value = e instanceof Error ? e.message : "读取失败，请稍后重试";
  }
});
</script>
<template>
  <Dialog
    :drawer="
      [
        'nodes',
        'query',
        'inspection',
        'alerts',
        'audit',
        'partitions',
        'tasks',
        'mvs',
        'logs',
      ].includes(t)
    "
    :configuration="configuration"
    :busy="busy && t !== 'logs'"
    :footer-target="t === 'grant'"
    :title="titles[t] + (subject ? ' · ' + subject : '')"
    :wide="
      [
        'nodes',
        'query',
        'inspection',
        'tasks',
        'grant',
        'logs',
        'ssh',
      ].includes(t)
    "
    @close="dismiss"
  >
    <p v-if="!ready">{{ failure || "正在读取…" }}</p>
    <template v-else>
      <QueryDetail v-if="t === 'query'" /><Access
        v-else-if="t === 'grant'"
      /><Task v-else-if="t === 'tasks'" />
      <Table
        v-else-if="t === 'partitions'"
        :rows="d.items"
        :cols="{
          name: '分区',
          dataBytes: '数据量',
          replicas: '副本',
          tablets: 'Tablet',
          asOf: '采集时间',
        }"
      />
      <template v-else-if="t === 'logs'"
        ><form class="row tools" @submit.prevent="readLogs">
          <select aria-label="日志来源" v-model="search.source">
            <option value="INFO">{{ label("INFO") }}</option>
            <option value="WARN">{{ label("WARN") }}</option></select
          ><select aria-label="日志级别" v-model="search.level">
            <option :value="undefined">全部级别</option>
            <option value="INFO">{{ label("INFO") }}</option>
            <option value="WARN">{{ label("WARN") }}</option>
            <option value="ERROR">{{ label("ERROR") }}</option></select
          ><input
            type="search"
            aria-label="日志关键字"
            v-model="search.keyword"
            placeholder="关键字"
          /><button class="primary" :disabled="busy">
            {{ busy ? "读取中…" : "刷新" }}
          </button>
          <button
            type="button"
            class="btn"
            :disabled="busy || !logs?.snapshot"
            @click="
              api('nodes/' + r.id + '/logs/export', {
                ...logs.params,
                snapshot: logs.snapshot,
              })
            "
          >
            导出当前快照
          </button>
        </form>
        <p v-if="failure" class="note warn" role="alert">{{ failure }}</p>
        <pre
          v-else-if="logs"
          class="console"
        ><div v-for="l in logs.items">{{date(l.at)}} {{l.level}} {{l.message}}</div></pre>
      </template>
      <form
        id="save-form"
        class="field-stack"
        v-else-if="
          ['operation', 'bindings', 'policy', 'rules', 'ssh'].includes(t)
        "
        @submit.prevent="submit"
        @input="tickets = []"
      >
        <template v-if="t === 'operation'">
          <div v-if="!report" class="field-stack">
            <label
              >动作<select
                v-model="form.action"
                :disabled="!!d.control"
                required
                @change="selectAction"
              >
                <option v-for="a in actionList" :value="a">
                  {{ label(a) }}
                </option>
              </select></label
            >
            <label v-if="d.action === 'ROLLING_RESTART'"
              >滚动范围<select v-model="form.scope" :disabled="!!d.control">
                <option value="CLUSTER">全部节点</option>
                <option value="FE">{{ label("FE") }}</option>
                <option value="BE">{{ label("BE") }}</option>
              </select></label
            >
            <p class="note">
              目标　{{
                subject || d.nodeIds?.join("、") || r.label || current.name
              }}
            </p>
            <label v-if="windowed"
              >批准窗口<select v-model="form.maintenanceWindowId">
                <option v-if="!windows.length" :value="undefined">
                  暂无已批准窗口
                </option>
                <option v-for="w in windows" :value="w.id">
                  {{ date(w.startsAt) }} — {{ date(w.endsAt) }}
                </option>
              </select></label
            >
            <label v-if="form.action !== 'START' && d.scope !== 'WORKLOAD'"
              >先排空再停止 · 排空等待<select v-model="form.drainTimeoutSec">
                <option v-for="n in [30, 60, 120]" :value="n">
                  {{ n }} 秒
                </option>
              </select></label
            >
            <label
              >操作原因<input
                v-model.trim="form.reason"
                required
                maxlength="500"
            /></label>
          </div>
          <template v-else>
            <div v-for="a of report.checks" class="row check">
              <span :class="['badge', tone(a.verdict)]">{{
                label(a.verdict)
              }}</span>{{ a.key }} · {{ a.evidence.message }}
              {{ a.evidence.affected?.join("、") }}
            </div>
            <p class="note">
              FE 变更可能中断连接，BE 变更可能影响查询、导入和副本。
            </p>
            <p v-if="report.verdict === 'BLOCK'" class="note warn">
              预检未通过<button
                type="button"
                class="link"
                @click="
                  report = null;
                  submit();
                "
              >
                重新预检
              </button>
            </p>
            <p>预检到期时间　{{ date(report.expiresAt) }}</p>
            <Table
              :rows="
                report.steps.map((s: any) => ({ ...s, role: roles[s.nodeId] }))
              "
              :cols="{
                seq: '序号',
                target: '目标',
                role: '角色',
                phase: '阶段',
                drainRequired: '需排空',
                action: '动作',
                stopMechanism: '停止机制',
              }"
            />
            <label v-if="windowed"
              >输入集群标识 {{ current.clusterKey }} 以确认<input
                v-model="confirmKey"
                required
            /></label> </template
        ></template>
        <template v-else-if="t === 'bindings'">
          <button
            v-if="
              ['PENDING_APPROVAL', 'PENDING_MONITOR'].includes(current.status)
            "
            type="button"
            class="primary"
            @click="open('create', current)"
          >
            连接数据库
          </button>
          <Table
            :rows="list"
            :cols="{ name: '名称', purpose: '用途', version: '版本' }"
            v-slot="{ row }"
            ><button
              type="button"
              v-if="row.purpose === 'MONITOR' && current.webMonitor"
              class="link"
              @click="open('create', current)"
            >
              更新连接</button
            ><button
              v-else
              class="link"
              type="button"
              @click="
                form = {
                  name: row.name,
                  purpose: row.purpose,
                  version: row.version,
                }
              "
            >
              轮换
            </button></Table
          >
          <div class="pair">
            <label
              >用途<select required v-model="form.purpose">
                <option
                  v-for="p of current.webMonitor
                    ? ['SSH', 'AUDIT']
                    : ['MONITOR', 'SSH', 'AUDIT']"
                  :value="p"
                >
                  {{ label(p) }}
                </option>
              </select></label
            >
            <label>名称<input v-model.trim="form.name" required /></label>
          </div>
          <label
            >管理机密钥别名<input
              v-model.trim="form.providerRef"
              placeholder="只填文件别名，不填密码"
              required /></label
        ></template>
        <template v-else-if="t === 'policy'">
          <label
            ><input
              type="checkbox"
              v-model="form.opsEnabled"
            />启用受控变更</label
          >
          <div class="pair">
            <label
              >采集周期<select v-model="form.scrapeSec">
                <option v-for="i of [10, 15, 30, 60]" :value="i">
                  {{ i }} 秒
                </option>
              </select></label
            >
          </div>
        </template>
        <template v-else-if="t === 'rules'"
          ><div class="pair">
            <label v-for="a of list"
              >{{ a.title }} · {{ a.key === "latencyP95Ms" ? "毫秒" : "%"
              }}<input
                type="number"
                min="1"
                :max="a.key === 'latencyP95Ms' ? 60000 : 100"
                v-model.number="form[a.key]"
                required
            /></label></div
        ></template>
        <template v-else-if="t === 'ssh'">
          <div class="pair">
            <label
              >端口<input
                v-model.number="form.port"
                type="number"
                required /></label
            ><label>服务用户<input v-model="form.user" required /></label>
            <label
              >认证方式<select v-model="form.authMode">
                <option value="KEY">{{ label("KEY") }}</option>
                <option value="PASSWORD">{{ label("PASSWORD") }}</option>
              </select></label
            ><label
              >凭据<select v-model="form.secretId" required>
                <option v-for="a of bindings" :value="a.id">
                  {{ a.name }}
                </option>
              </select></label
            >
            <label>安装目录<input v-model="form.installDir" readonly /></label
            ><label
              >SSH 超时（秒）<input
                type="number"
                v-model.number="form.timeoutSec"
                min="1"
                max="120"
            /></label>
          </div>
          <label v-for="(node, i) in sshNodes"
            >{{ node.host }} · {{ node.template }}　{{
              label(tickets[i]?.verdict)
            }}<input
              v-model="node.fingerprint"
              required
              placeholder="独立核验的 SHA256 公钥指纹"
          /></label>
          <div class="tool-set">
            <button
              class="btn"
              type="button"
              :disabled="busy || !form.secretId"
              @click="testSsh"
            >
              逐台测试
            </button>
          </div></template
        >
      </form>
      <template v-else>
        <div class="facts">
          <div v-for="[k, v] in fields">
            <small>{{ v }}</small>{{ display(k, info[k]) }}
          </div>
        </div>
        <template v-if="t === 'nodes'"
          ><button
            v-if="admin() && r.approvalState !== 'APPROVED'"
            class="btn"
            @click="approve"
          >
            核验并批准资产
          </button>
          <template v-if="info.cpuTrend"
            ><h2>CPU 使用率 · %</h2>
            <Chart
              v-if="hasTrend(info.cpuTrend)"
              :data="info.cpuTrend"
              color="#266ac1"
            />
            <div v-else class="empty">
              {{ info.cpuTrend.source || "所选范围暂无采样" }}
            </div></template
          ><template v-if="can('sql.view')"
            ><h2>已核实的关联查询</h2>
            <Table
              :rows="list"
              :cols="{
                queryId: 'Query ID',
                account: '账号',
                state: '状态',
              }" /></template
        ></template>
        <Scene v-if="t === 'alerts'" />
        <Table
          v-if="t === 'alerts'"
          :rows="info.history"
          :cols="{
            actor: '操作人',
            action: '动作',
            at: '时间',
            reason: '原因',
          }"
        />
        <div class="head" v-if="t === 'inspection'">
          <h2>
            报告 #{{ info.id }} · {{ info.manual ? "手动" : "定时" }} ·
            {{ date(info.startedAt) }}
          </h2>
          <button
            v-if="can('inspection.export')"
            class="btn"
            @click="printable"
          >
            打印 / PDF
          </button>
        </div>
        <Table
          v-if="t === 'inspection'"
          :rows="info.items"
          :cols="{
            name: '项目',
            status: '状态',
            observation: '观察结果',
            advice: '建议',
          }"
          v-slot="{ row: entry }"
        >
          <button
            v-if="can('node.view') && /^[0-9]+([.]|$)/.test(entry.key)"
            class="link"
            @click="open('nodes', { id: entry.key.split('.')[0] })"
          >
            查看节点
          </button>
          <button
            v-else-if="can('settings.view')"
            class="link"
            @click="go('settings', undefined, { section: 'sources' })"
          >
            查看采集
          </button>
        </Table>
      </template>
    </template>
    <template
      #footer
      v-if="['operation', 'bindings', 'policy', 'rules', 'ssh'].includes(t)"
    >
      <button
        v-if="report"
        type="button"
        class="link foot-left"
        :disabled="busy"
        @click="report = null"
      >
        返回修改
      </button>
      <button class="btn" :disabled="busy" @click="dismiss">取消</button
      ><button form="save-form" class="primary" :disabled="!canSave || !ready">
        {{ t === "operation" ? (report ? "确认提交" : "执行预检") : "保存" }}
      </button>
    </template>
  </Dialog>
</template>
