<script setup lang="ts">
import { computed, inject, ref, watch } from "vue";
import { Radio, Settings2 } from "lucide-vue-next";
import { admin, api, confirm, label, ok } from "./api";
import ConfigDialog from "./ConfigDialog.vue";
import Table from "./Table.vue";
import Segments from "./Segments.vue";
import type { components } from "./contracts";
type Model = components["schemas"]["SourcesInput"];
type Check = components["schemas"]["ProbeResult"];
const props = defineProps<{ visible: boolean }>();
const { load, summary, data } = inject<any>("app");
const tableLabels = {
  auditTable: "SQL 审计表",
  replicaProbeTable: "副本抽查表",
  attemptTable: "写入请求表",
  latencyTable: "耗时分布表",
};
const tabs = ["数据表", "指标地址", "主机 SSH"];
const tab = ref(0),
  index = ref(0),
  busy = ref(""),
  details = ref(false);
const form = ref<Model>(),
  checks = ref<Check[]>([]),
  detected = ref<Check[]>([]);
const configured = ref<string[]>([]);
const host = computed(() => form.value?.hosts[index.value]);
const isFE = (name: string) =>
  form.value?.nodes.some((n) => n.kind === "FE" && n.host === name);
const feHosts = computed(
  () => form.value?.hosts.filter((n) => isFE(n.host) && n.mode !== "OFF") || [],
);
function enableAll() {
  for (const row of feHosts.value) row.auditEnabled = true;
}
const known = computed(() => configured.value.includes(host.value?.host || ""));
const targets = ref<Record<string, string>>({});
const help: Record<string, string> = {
  NO_AUDIT_TABLE: "未发现审计表，请接入审计日志或指定已有审计表",
  NO_ATTEMPT_TABLE: "未发现写入请求表，统计写入成功率需提供请求记录",
  NO_DISTRIBUTION: "自动汇总 SQL 审计，无样本时显示 FE 直报值",
  NO_HOST_MAPPING: "请在采集配置中设置主机 SSH",
  HOST_PARTIAL: "部分主机未接入，请补全 SSH 配置",
  SSH_SFTP: "无法打开 SFTP，请检查 SSH 服务是否允许文件读取",
  SSH_AUDIT_NOT_FOUND: "未找到 fe.audit.log，请在主机 SSH 中填写 FE 日志目录",
  SSH_AUDIT_MULTIPLE: "找到多个日志目录，请在主机 SSH 中指定当前 FE 的目录",
  SSH_AUDIT_DENIED: "请检查目录和日志读取权限，使用真实路径，避免符号链接",
  SSH_AUDIT_READ: "读取审计日志失败，请检测 SFTP 连接及日志轮转情况",
  AUDIT_LINE_LONG: "单条日志超过 2 MB，请检查 FE 审计日志",
  SSH_LOGIN: "SSH 认证失败，请检查账号、密码或私钥",
  SSH_HOST_KEY: "SSH 指纹变化，请核实主机身份后重新读取",
  SSH_READ: "读取失败，请检查私钥格式和主机 /proc 读取权限",
  SSH_CONNECT: "无法连接 SSH，请检查主机地址、端口和网络",
  NO_QUERY_DETAIL: "FE 暂无明细，请检查查询明细开关或接入审计表",
  NO_COLLECT_AUTH: "未授权读取 FE 查询明细，可接入 SQL 审计表获取历史记录",
  NO_GLOBAL_TOTAL: "未获取有效连接数，请检查 FE 总数或用户分项",
  NO_APPROVED_ENDPOINT: "请检查节点是否在线，并核对指标地址",
  NO_REPLICA_TABLE: "未发现本地表，请检查表权限或指定副本抽查表",
  NO_REPLICA_ROWS: "没有副本记录，请选择有数据的本地表",
  INVALID_COLUMNS: "数据表字段不匹配，请核对表结构",
  NO_BINDING: "请先在连接配置中填写数据库账号和密码",
  WRONG_METRICS: "指标类型不符，请检查 FE、BE 的指标地址和端口映射",
  NO_CONNECTION_SAMPLE: "FE 未返回有效总数或完整的用户分项，请检查连接指标",
  NO_SAMPLE: "等待下一次采样",
  NO_EVIDENCE: "暂无有效样本，请核对指标地址和采集权限",
  MISSING_AUDIT_FILE: "未找到审计日志，请检查日志来源或指定审计表",
  DENIED: "权限不足，请核对监控账号授权",
  SQL_PROBE_FAILED: "查询失败，请核对数据表、引擎版本和账号权限",
  UNREACHABLE: "数据库连接失败，请检查入口、网络及账号",
};
function reason(code: string) {
  if (!code) return "—";
  if (help[code]) return help[code];
  if (/timeout|connect|unknownhost|ioexception/i.test(code))
    return "连接异常，请检查地址、端口和网络";
  return (
    (label(code) === code ? "采集失败" : label(code)) +
    "，请检查连通记录与账号权限"
  );
}
const rows = computed(() => {
  const list = Array.isArray(summary.value) ? summary.value : [];
  const capabilities = data.value.capabilities || [];
  return Array.from(list.length ? list : capabilities, (r: any) => ({
    ...r,
    name:
      r.key === "latency_distribution" && r.note?.includes("P95")
        ? "查询 P95"
        : label(r.key) === r.key
          ? "其他采集项"
          : label(r.key),
    target:
      targets.value[r.target] ||
      (/^\d+$/.test(r.target) ? "节点 " + r.target : label(r.target)),
    status:
      r.displayStatus ||
      (["OK", "SUPPORTED"].includes(r.status || r.state)
        ? "OK"
        : (r.status || r.state) === "UNSUPPORTED"
          ? "NOT_CONFIGURED"
          : "COLLECT_FAILED"),
    note: r.note || reason(r.reasonCode),
  }));
});
const filter = ref("");
const options = computed(() =>
  ["", "OK", "PARTIAL", "NOT_CONFIGURED", "COLLECT_FAILED"].map((key) => ({
    key,
    title: key ? label(key) : "全部",
    count: rows.value.filter((r) => !key || r.status === key).length,
  })),
);
const filteredRows = computed(() =>
  rows.value.filter((r) => !filter.value || r.status === filter.value),
);
watch(
  () => props.visible && data.value.cluster?.id,
  async (id) => {
    filter.value = "";
    targets.value = {};
    if (!id) return;
    const result = await api("nodes?limit=200", undefined, "GET", true).catch(
      () => null,
    );
    if (id !== data.value.cluster?.id) return;
    targets.value = Object.fromEntries(
      (result?.items || []).map((n: any) => [
        n.id,
        n.kind + " · " + (n.displayAddress || n.host),
      ]),
    );
  },
  { immediate: true },
);
async function edit() {
  busy.value = "open";
  try {
    const { detected: found, hosts, ...rest } = await api("sources");
    detected.value = found || [];
    configured.value = hosts
      .filter((h: any) => h.configured)
      .map((h: any) => h.host);
    index.value = tab.value = 0;
    form.value = {
      ...rest,
      hosts: hosts.map(({ configured, ...h }: any) => h),
    };
  } finally {
    busy.value = "";
  }
}
function close() {
  form.value = undefined;
  checks.value = [];
  configured.value = [];
}
watch(form, () => (checks.value = []), { deep: true });
function forget() {
  const row = host.value;
  if (row) {
    if (row.mode === "OFF") {
      delete row.auditEnabled;
      delete row.auditDir;
    }
    delete row.secret;
    configured.value = configured.value.filter((n) => n !== row.host);
  }
}
async function fingerprint() {
  const row = host.value!;
  busy.value = "fingerprint";
  try {
    const result = await api("sources/fingerprint", {
      address: row.address,
      host: row.host,
    });
    if (
      await confirm(
        row.address +
          " 的主机指纹为 " +
          result.fingerprint +
          "。请与主机管理员核对，一致后再确认。",
        "核对 SSH 主机指纹",
        "确认使用",
      )
    ) {
      if (row.fingerprint !== result.fingerprint) {
        forget();
        row.fingerprint = result.fingerprint;
      }
    }
  } finally {
    busy.value = "";
  }
}
async function check() {
  busy.value = "check";
  try {
    checks.value = (await api("sources/check", form.value)).items;
    tab.value = 3;
  } finally {
    busy.value = "";
  }
}
async function probe(save = false) {
  busy.value = save ? "save" : "probe";
  try {
    if (save) {
      await api("sources", form.value, "PUT");
      close();
      ok("采集配置已保存");
    }
    await api("probe", {});
    await load();
    ok(
      "已检测 " +
        rows.value.length +
        " 项，" +
        options.value
          .slice(1)
          .map((o) => o.title + " " + o.count + " 项")
          .join("，"),
    );
  } finally {
    busy.value = "";
  }
}
defineExpose({ edit, busy });
</script>
<template>
  <section v-if="visible" class="panel collection">
    <div class="list-tools">
      <h2>采集状态</h2>
      <Segments label="采集状态筛选"
        ><button
          v-for="o in options"
          :key="o.key"
          :aria-pressed="filter === o.key"
          :class="{ active: filter === o.key }"
          @click="filter = o.key"
        >
          {{ o.title }} {{ o.count }}
        </button></Segments
      >
      <div class="tool-set tool-end">
        <button class="btn" @click="details = !details" :aria-pressed="details">
          {{ details ? "收起统计" : "采集统计" }}
        </button>
        <template v-if="admin()">
          <button class="btn" @click="edit" :disabled="!!busy">
            <Settings2 />采集配置
          </button>
          <button class="primary" @click="probe()" :disabled="!!busy">
            <Radio />{{ busy === "probe" ? "正在检测" : "一键检测" }}
          </button>
        </template>
      </div>
    </div>
    <Table
      :rows="filteredRows"
      :cols="{
        name: '采集项',
        target: '目标',
        status: '状态',
        note: '来源与建议',
        ...(details
          ? {
              lagSec: '延迟（秒）',
              lostWindows: '连续失败',
              totalErrors: '累计错误',
            }
          : {}),
        lastSuccessAt: '最近成功',
      }"
    />
  </section>
  <ConfigDialog
    v-if="form"
    title="采集配置"
    :model="form"
    :busy="!!busy"
    @close="close"
    @submit="probe(true)"
  >
    <Segments label="配置分类" class="full">
      <button
        v-for="(name, i) of checks.length ? [...tabs, '检测结果'] : tabs"
        type="button"
        :aria-pressed="tab === i"
        :class="{ active: tab === i }"
        @click="tab = i"
      >
        {{ name }}
      </button>
    </Segments>
    <template v-if="tab === 0">
      <label v-for="(name, key) in tableLabels"
        >{{ name
        }}<input
          v-model.trim="form[key]"
          placeholder="自动识别，或填写 库名.表名"
      /></label>
      <div v-if="detected.length" class="full collection">
        <Table
          :rows="detected"
          :cols="{ name: '最近探测', status: '状态', note: '数据来源与建议' }"
        />
      </div>
    </template>
    <template v-if="tab === 1">
      <label v-for="n in form.nodes" :key="n.kind + n.host"
        >{{ n.kind }} · {{ n.host
        }}<input v-model.trim="n.address" placeholder="主机:端口，留空停用"
      /></label>
    </template>
    <template v-if="tab === 2 && host">
      <label
        >节点主机<select v-model="index">
          <option v-for="(n, i) in form.hosts" :value="i">
            {{ isFE(n.host) ? "FE" : "BE" }} · {{ n.host }}
            {{
              n.mode === "OFF"
                ? ""
                : n.auditEnabled
                  ? " · SSH 审计已选"
                  : " · SSH"
            }}
          </option>
        </select></label
      >
      <label
        >SSH 认证方式<select v-model="host.mode" @change="forget">
          <option value="OFF">自动识别本机，不使用 SSH</option>
          <option value="PASSWORD">密码</option>
          <option value="KEY">私钥</option>
        </select></label
      >
      <template v-if="host.mode !== 'OFF'">
        <label
          >SSH 地址<input
            required
            v-model.trim="host.address"
            placeholder="主机:端口"
            @input="
              host.fingerprint = '';
              forget();
            "
        /></label>
        <label
          >SSH 账号<input required v-model.trim="host.user" @input="forget"
        /></label>
        <label class="full"
          >主机指纹
          <div class="fingerprint">
            <input
              v-model.trim="host.fingerprint"
              required
              placeholder="SHA256 指纹"
              @input="forget"
            /><button
              class="btn"
              type="button"
              :disabled="!host.address"
              @click="fingerprint"
            >
              读取指纹
            </button>
          </div></label
        >
        <label v-if="host.mode === 'KEY'" class="full"
          >SSH 私钥<textarea
            :required="!known"
            v-model="host.secret"
            spellcheck="false"
            rows="4"
            :placeholder="known ? '留空保留原私钥' : '粘贴未加密的私钥'"
          />
        </label>
        <label v-else class="full"
          >SSH 密码<input
            :required="!known"
            type="password"
            v-model="host.secret"
            autocomplete="new-password"
            :placeholder="known ? '留空保留原密码' : '请输入主机登录密码'"
        /></label>
        <template v-if="isFE(host.host)">
          <div class="full audit-switch">
            <label
              ><input type="checkbox" v-model="host.auditEnabled" />通过 SSH
              采集 FE 审计日志</label
            >
            <button
              class="btn"
              type="button"
              v-if="feHosts.length > 1"
              :disabled="feHosts.every((n) => n.auditEnabled)"
              @click="enableAll"
            >
              启用全部已配置 SSH 的 FE（{{ feHosts.length }}）
            </button>
          </div>
          <label v-if="host.auditEnabled" class="full"
            >远端日志目录（选填）
            <input
              v-model.trim="host.auditDir"
              maxlength="384"
              placeholder="自动查找 fe.audit.log，或填写 /opt/starrocks/fe/log"
            />
          </label>
        </template>
      </template>
    </template>
    <div
      v-if="(tab === 1 && !form.nodes.length) || (tab === 2 && !host)"
      class="full"
    >
      暂无节点，请先检查数据库连接和节点查询权限。
    </div>
    <div v-if="tab === 3" class="full collection">
      <Table
        :rows="checks"
        :cols="{ name: '检测项', status: '状态', note: '结果与建议' }"
      />
    </div>
    <template #actions
      ><button class="btn" type="button" :disabled="!!busy" @click="check">
        {{ busy === "check" ? "正在检测" : "检测配置" }}
      </button></template
    >
  </ConfigDialog>
</template>
<style scoped>
.audit-switch,
.audit-switch label {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.audit-switch {
  justify-content: space-between;
}
.audit-switch label {
  flex-direction: row;
  cursor: pointer;
  margin: 0;
}

.fingerprint {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-top: 6px;
}
.fingerprint input {
  min-width: 0;
  flex: 1;
  margin: 0;
}
.collection :deep(td) {
  white-space: normal;
  overflow-wrap: anywhere;
  max-width: 400px;
}
.collection :deep(.badge) {
  white-space: nowrap;
}
</style>
