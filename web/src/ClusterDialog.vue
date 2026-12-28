<script setup lang="ts">
import { computed, inject, onMounted, ref, watch, nextTick } from "vue";
import { Eye, EyeOff, CheckCircle2 } from "lucide-vue-next";
import { api, label, ok, confirm } from "./api";
import Dialog from "./Dialog.vue";
import Table from "./Table.vue";

const { dirty, close, refreshClusters, clusters, row } = inject<any>("app");
const existing = row.value?.id ? row.value : null;
const form = ref({
  name: existing?.name || "",
  clusterKey: existing?.clusterKey || "",
  environment: existing?.environment || "TEST",
  timezone: existing?.timezone || "Asia/Shanghai",
  deployment: existing?.deployment || "LINUX",
  seed: (existing?.seedAddresses || []).join(", ") as string,
  mode: "login",
  alias: "",
  username: "",
  password: "",
  tls: existing?.monitorTls || false,
  directory: "",
  ssh: false,
  user: "",
  secret: "",
  port: 22,
  auth: "PASSWORD",
});
const pending = ref(""),
  error = ref(""),
  show = ref(false),
  advanced = ref(false);
const priorDir = ref(""),
  hasSsh = ref(false),
  differentDirs = ref(false);
const discovery = ref<any>(),
  endpoints = ref<any[]>([]),
  review = ref(false),
  notice = ref<HTMLElement>();
const login = computed(() => form.value.mode === "login");
const seeds = computed(() => [
  ...new Set(
    form.value.seed
      .split(/[,，]/)
      .map((s) => s.trim())
      .filter(Boolean),
  ),
]);
const reuse = computed(
  () =>
    existing?.webMonitor &&
    !form.value.username &&
    !form.value.password &&
    form.value.tls === existing.monitorTls &&
    JSON.stringify(existing.seedAddresses) === JSON.stringify(seeds.value),
);
const ssh = computed(
  () =>
    login.value &&
    (form.value.ssh ||
      (!!form.value.directory &&
        !hasSsh.value &&
        form.value.directory !== priorDir.value)),
);
const targets = computed(() =>
  Array.from(
    new Map<string, any>(
      (discovery.value?.sshHosts || []).map((h: any) => [h.address, h]),
    ).values(),
  ),
);
const name = computed(() => form.value.name || seeds.value[0]?.slice(0, 128));
const autoKey =
  "sr_" +
  Array.from(crypto.getRandomValues(new Uint8Array(6)), (n) =>
    n.toString(16).padStart(2, "0"),
  ).join("");
const key = computed(() => form.value.clusterKey || autoKey);
watch(
  form,
  () => {
    dirty.value = true;
    error.value = "";
    discovery.value = undefined;
    review.value = false;
    endpoints.value = [];
  },
  { deep: true, flush: "sync" },
);
onMounted(async () => {
  if (!existing?.webMonitor) return;
  pending.value = "读取中";
  try {
    const s = await api(
      "/clusters/" + existing.id + "/sources",
      undefined,
      "GET",
      true,
    );
    const fe = s.nodes.filter((n: any) => n.kind === "FE");
    const configured = fe
      .map((n: any) =>
        s.hosts.find((h: any) => h.host === n.host && h.configured),
      )
      .filter(Boolean);
    hasSsh.value = fe.length > 0 && configured.length === fe.length;
    const dirs = new Set<string>(
      configured.map((h: any) => (h.auditEnabled ? h.auditDir || "" : "")),
    );
    differentDirs.value = dirs.size > 1;
    priorDir.value = dirs.size === 1 ? [...dirs][0] : "";
    form.value.directory = priorDir.value;
    dirty.value = false;
  } catch {
    error.value = "读取原采集配置失败，未修改已保存的设置";
  } finally {
    pending.value = "";
  }
});
async function exit() {
  if (
    pending.value ||
    (dirty.value && !(await confirm("确认放弃本次连接配置？")))
  )
    return;
  dirty.value = false;
  close();
}
function connection() {
  const f = form.value;
  return reuse.value
    ? { reuseConnection: true }
    : {
        connection: { username: f.username, password: f.password, tls: f.tls },
      };
}
async function detect() {
  const f = form.value;
  const result = await api(
    "/desk/discovery",
    {
      seed: seeds.value[0],
      seedAddresses: seeds.value,
      timezone: f.timezone,
      ...(existing?.webMonitor ? { existingId: existing.id } : {}),
      ...(login.value ? connection() : { alias: f.alias }),
      ...(ssh.value ? { sshPort: f.port } : {}),
    },
    "POST",
    true,
  );
  if (!result.ready) throw new Error("未发现可用节点，请检查连接和权限");
  discovery.value = result;
  endpoints.value = result.nodes.map((n: any) => ({
    ...n,
    address: n.endpoint || "",
  }));
}
async function submit(checkOnly = false) {
  if (pending.value) return;
  const f = form.value;
  error.value = "";
  if (!seeds.value.length) {
    error.value = "请填写 FE 地址与查询端口";
    return;
  }
  if (
    !existing &&
    clusters.value.some((c: any) => c.clusterKey === key.value)
  ) {
    error.value = "集群标识已存在";
    advanced.value = true;
    return;
  }
  if (login.value && !reuse.value && !f.username) {
    error.value = "请填写数据库账号和密码";
    return;
  }
  if (ssh.value && (!f.user || !f.secret)) {
    error.value = "请填写主机 SSH 账号和密码或私钥";
    return;
  }
  pending.value = checkOnly ? "检测中" : "保存中";
  try {
    if (f.mode !== "register" && (checkOnly || !discovery.value)) {
      await detect();
      if (checkOnly) return;
    }
    if (ssh.value && !review.value) {
      if (!targets.value.length) throw new Error("未获取 SSH 主机指纹");
      review.value = true;
      return;
    }
    const cluster = await api(
      existing ? "/clusters/" + existing.id : "/clusters",
      {
        name: name.value,
        clusterKey: key.value,
        environment: f.environment,
        timezone: f.timezone,
        deployment: f.deployment,
        seedAddresses: seeds.value,
        metricMode: "DIRECT",
        policy: { opsEnabled: false, minHealthyReplicas: 2 },
        ...(existing ? { version: existing.version } : {}),
        ...(login.value
          ? reuse.value
            ? { reuseConnection: true }
            : {
                connection: {
                  ...connection().connection,
                  clusterId: discovery.value.identity,
                  endpoints: endpoints.value.map((n) => ({
                    engineId: n.engineId,
                    address: n.address,
                  })),
                },
              }
          : f.mode === "alias"
            ? { monitorAlias: f.alias }
            : { registerOnly: true }),
        ...(login.value && (ssh.value || f.directory !== priorDir.value)
          ? { auditDir: f.directory }
          : {}),
        ...(ssh.value
          ? {
              hostAccess: {
                user: f.user,
                secret: f.secret,
                mode: f.auth,
                port: f.port,
                targets: discovery.value.sshHosts,
              },
            }
          : {}),
      },
      existing ? "PUT" : "POST",
      true,
    );
    dirty.value = false;
    close();
    ok(
      f.mode === "register"
        ? "集群已登记"
        : existing
          ? "集群配置已更新"
          : "集群已接入",
    );
    await refreshClusters(cluster.id);
  } catch (e: any) {
    review.value = false;
    error.value = e.message.replace(/ · [0-9a-f-]{36}$/i, "");
  } finally {
    pending.value = "";
    await nextTick();
    notice.value?.scrollIntoView({ block: "nearest" });
  }
}
</script>
<template>
  <Dialog
    configuration
    :busy="!!pending"
    :title="review ? '核对 SSH 主机指纹' : existing ? '编辑集群' : '接入集群'"
    @close="exit"
  >
    <form
      id="connect"
      autocomplete="off"
      class="field-stack"
      @submit.prevent="submit()"
    >
      <fieldset v-if="!review" :disabled="!!pending" class="config-fields">
        <label
          >集群名称<input
            v-model.trim="form.name"
            :required="!!existing"
            maxlength="128"
            :placeholder="seeds[0] || '默认使用 FE 地址'"
        /></label>
        <label
          >FE 地址与查询端口<input
            required
            v-model.trim="form.seed"
            placeholder="host:9030"
        /></label>
        <template v-if="login">
          <label
            >数据库账号<input
              v-model.trim="form.username"
              :required="!reuse"
              maxlength="128"
              autocomplete="off"
              :placeholder="reuse ? '沿用原账号' : 'StarRocks 用户名'"
          /></label>
          <label
            >数据库密码
            <div class="pass">
              <input
                aria-label="数据库密码"
                :type="show ? 'text' : 'password'"
                v-model="form.password"
                maxlength="1024"
                autocomplete="new-password"
                :placeholder="reuse ? '沿用原密码' : '请输入密码'"
              />
              <button
                type="button"
                :aria-label="show ? '隐藏密码' : '显示密码'"
                @click="show = !show"
              >
                <EyeOff v-if="show" /><Eye v-else />
              </button></div
          ></label>
          <label class="full"
            >FE 审计日志位置<input
              maxlength="400"
              v-model.trim="form.directory"
              :placeholder="
                differentDirs
                  ? '各 FE 目录不同，留空保留原配置'
                  : '选填，例如 /opt/starrocks/fe/log 或 fe.audit.log 完整路径'
              "
          /></label>
          <template v-if="ssh">
            <label
              >SSH 账号<input
                required
                v-model.trim="form.user"
                maxlength="64"
                autocomplete="off"
                placeholder="主机登录账号"
            /></label>
            <label v-if="form.auth === 'PASSWORD'"
              >SSH 密码<input
                required
                v-model="form.secret"
                type="password"
                autocomplete="new-password"
                placeholder="主机登录密码"
            /></label>
            <label v-else class="full"
              >SSH 私钥<textarea
                v-model="form.secret"
                required
                rows="3"
                autocomplete="off"
              ></textarea>
            </label>
          </template>
        </template>
        <label v-if="form.mode === 'alias'" class="full"
          >监控凭据别名<input
            required
            v-model.trim="form.alias"
            placeholder="已配置的凭据别名"
        /></label>
        <details
          class="full"
          :open="advanced"
          @toggle="advanced = ($event.target as HTMLDetailsElement).open"
        >
          <summary>高级选项</summary>
          <div class="config-fields">
            <label v-if="!existing"
              >接入方式<select
                v-model="form.mode"
                @change="form.password = form.secret = ''"
              >
                <option value="login">账号密码</option>
                <option value="alias">已有凭据</option>
                <option value="register">仅登记</option>
              </select></label
            >
            <label
              >集群标识<input
                v-model.trim="form.clusterKey"
                :disabled="!!existing"
                maxlength="64"
                pattern="[A-Za-z0-9_\-]{1,64}"
                placeholder="自动生成"
            /></label>
            <label
              >环境<select v-model="form.environment">
                <option v-for="k in ['TEST', 'PROD', 'DEV']" :value="k">
                  {{ label(k) }}
                </option>
              </select></label
            >
            <label
              >部署方式<select v-model="form.deployment">
                <option v-for="k in ['LINUX', 'DOCKER', 'K8S']" :value="k">
                  {{ label(k) }}
                </option>
              </select></label
            >
            <label>源时区<input v-model.trim="form.timezone" required /></label>
            <template v-if="login">
              <label
                ><input type="checkbox" v-model="form.tls" />使用 TLS
                并校验证书</label
              >
              <label class="full" v-if="hasSsh || !form.directory"
                ><input type="checkbox" v-model="form.ssh" />{{
                  hasSsh
                    ? "更换共用 SSH 账号"
                    : "使用共用 SSH 账号并自动查找审计日志"
                }}</label
              >
              <template v-if="ssh">
                <label
                  >SSH 端口<input
                    type="number"
                    required
                    min="1"
                    max="65535"
                    v-model.number="form.port"
                /></label>
                <label
                  >SSH 认证方式<select
                    v-model="form.auth"
                    @change="form.secret = ''"
                  >
                    <option value="PASSWORD">密码</option>
                    <option value="KEY">私钥</option>
                  </select></label
                >
              </template>
            </template>
          </div>
        </details>
        <template v-if="discovery">
          <div class="full success" ref="notice">
            <CheckCircle2 />连接成功 · {{ discovery.nodes.length }} 个节点
          </div>
          <details class="full">
            <summary>检测明细</summary>
            <div v-if="login && !reuse" class="config-fields">
              <label v-for="n in endpoints" :key="n.engineId"
                >{{ n.kind }} · {{ n.host
                }}<input
                  :aria-label="n.kind + ' 指标地址 ' + n.host"
                  v-model.trim="n.address"
                  placeholder="留空跳过指标采集"
              /></label>
            </div>
            <Table
              :rows="discovery.items"
              :cols="{ name: '检测项', status: '状态', note: '结果' }"
            />
          </details>
        </template>
      </fieldset>
      <template v-else>
        <div v-for="h of targets" :key="h.address" class="host-key">
          <strong>{{ form.user }}@{{ h.address }}</strong
          ><code>{{ h.fingerprint }}</code>
        </div>
      </template>
      <p v-if="error" ref="notice" role="alert" class="red">{{ error }}</p>
    </form>
    <template #footer>
      <button
        class="btn"
        :disabled="!!pending"
        @click="review ? (review = false) : exit()"
      >
        {{ review ? "返回" : "取消" }}
      </button>
      <button
        v-if="!review && form.mode !== 'register'"
        class="btn"
        type="button"
        :disabled="!!pending"
        @click="submit(true)"
      >
        {{ pending === "检测中" ? pending : "测试连接" }}
      </button>
      <button class="primary" form="connect" :disabled="!!pending">
        {{
          pending ||
          (review
            ? "确认并保存"
            : existing
              ? "保存修改"
              : form.mode === "register"
                ? "仅登记集群"
                : "确认接入")
        }}
      </button>
    </template>
  </Dialog>
</template>
<style scoped>
.pass {
  position: relative;
  margin-top: 6px;
}
.pass input {
  display: block;
  width: 100%;
  height: var(--field);
  font-weight: 400;
  padding-right: var(--field);
}
.pass button {
  position: absolute;
  right: 2px;
  width: var(--control);
  height: var(--control);
  border-radius: var(--pill);
  top: 50%;
  transform: translateY(-50%);
  color: var(--muted);
}
summary {
  cursor: pointer;
  color: var(--blue);
  font-size: 13px;
  line-height: 28px;
}
details[open] > .config-fields {
  margin: 12px 0;
}
.success {
  display: flex;
  gap: 6px;
  align-items: center;
  color: var(--success);
}
.host-key {
  display: grid;
  gap: 6px;
  padding: 12px 0;
  border-bottom: 1px solid var(--line);
  overflow-wrap: anywhere;
}
.host-key code {
  font-size: 12px;
  color: var(--secondary);
}
</style>
