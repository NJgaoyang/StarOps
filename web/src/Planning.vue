<script setup lang="ts">
import Segments from "./Segments.vue";
import { ref, computed, inject, watch } from "vue";
import { api, ok, admin, can, cid, bytes, num, date, label, tone } from "./api";
import type { components } from "./contracts";
import { Boxes, Crown, Plus } from "lucide-vue-next";
import ConfigDialog from "./ConfigDialog.vue";

const props = defineProps<{ listMode?: boolean }>();
const sheet = ref("");
const {
  open,
  page,
  clusters,
  current,
  data,
  summary,
  nav,
  go,
  refreshClusters,
} = inject<any>("app");
const target = ref(""),
  backup = ref(false),
  compatible = ref(false),
  windows = ref<any[]>([]),
  remove = ref(""),
  inv = ref<any>(),
  message = ref("");
const removal = ref<any>(),
  typed = ref(""),
  removing = ref(false);
function requestRemoval(row: any) {
  typed.value = "";
  removal.value = row;
}
async function detach() {
  const row = removal.value;
  if (removing.value || typed.value !== row.clusterKey) return;
  removing.value = true;
  try {
    await api(
      "/clusters/" + row.id,
      { expectedVersion: row.version, clusterKey: typed.value },
      "DELETE",
    );
    removal.value = undefined;
    inv.value = undefined;
    term.value = "";
    env.value = "";
    ok("已移除集群接入");
    await refreshClusters(cid.value, true);
  } finally {
    removing.value = false;
  }
}
const term = ref(""),
  env = ref(""),
  probe = ref(false);
const clusterList = computed(() =>
  clusters.value.filter(
    (c: any) =>
      (!env.value || c.environment === env.value) &&
      (c.name + " " + c.clusterKey)
        .toLowerCase()
        .includes(term.value.trim().toLowerCase()),
  ),
);
const nodeKind = ref("");
type InventoryRow = components["schemas"]["DeskRow"];
function diskUsed(row: InventoryRow) {
  const { totalBytes: total, freeBytes: free } = row;
  return total != null &&
    free != null &&
    total > 0 &&
    free >= 0 &&
    free <= total
    ? total - free
    : null;
}
function diskPercent(row: InventoryRow) {
  const used = diskUsed(row);
  return (
    row.diskPct ??
    (used != null && row.totalBytes ? (used * 100) / row.totalBytes : null)
  );
}
function address(n: InventoryRow) {
  return n.kind === "CN" ? n.host : n.name || n.host || n.before;
}
const roleNames: Record<string, string> = {
  LEADER: "Leader",
  FOLLOWER: "Follower",
  OBSERVER: "Observer",
};
const nodes = computed<InventoryRow[]>(() => inv.value?.items || []);
function matchesKind(row: InventoryRow, kind: string) {
  return !kind || (row.kind === kind && !!row.host);
}
const nodeKinds = computed(() =>
  ["", "FE", "BE"].map((kind) => ({
    kind,
    count: nodes.value.filter((row) => matchesKind(row, kind)).length,
  })),
);
const visibleNodes = computed(() =>
  nodes.value.filter((row) => matchesKind(row, nodeKind.value)),
);
watch(
  () => page.value === "settings" && !props.listMode && current.value?.id,
  (id) => {
    if (id) discover(current.value);
  },
  { immediate: true },
);
async function discover(c: any) {
  message.value = "";
  inv.value = undefined;
  probe.value = true;
  try {
    inv.value = await api(
      "/clusters/" + c.id + "/desk/inventory",
      undefined,
      "GET",
      true,
    );
  } catch (e: any) {
    message.value = e.message;
  } finally {
    probe.value = false;
  }
}
const cap = computed(() => summary.value?.capacity || {});
const disk = computed(() =>
  summary.value?.disks?.find((r: any) => r.nodeId === remove.value),
);
const rest = computed(
  () => cap.value.freeBytes - (disk.value?.totalBytes || 0),
);
watch(
  data,
  async () => {
    if (page.value === "tasks" && can("cluster.lifecycle"))
      windows.value = await api("maintenance-windows?action=RESTART");
  },
  { immediate: true },
);
</script>
<template>
  <template v-if="listMode">
    <section v-if="!clusters.length" class="panel start">
      <Boxes />
      <h2>接入第一个 StarRocks 集群</h2>
      <div class="row">
        <button class="primary" @click="open('create')">
          <Plus />接入集群
        </button>
      </div>
    </section>
    <template v-else>
      <section class="panel">
        <div class="list-tools">
          <input
            type="search"
            v-model="term"
            aria-label="搜索集群"
            placeholder="集群名称或标识"
          />
          <select v-model="env" aria-label="环境筛选">
            <option value="">全部环境</option>
            <option v-for="e of ['PROD', 'TEST', 'DEV']" :value="e">
              {{ label(e) }}
            </option>
          </select>
          <small>共 {{ clusterList.length }} 个集群</small>
          <div class="tool-set tool-end">
            <button class="primary" @click="open('create')">
              <Plus />接入集群
            </button>
          </div>
        </div>
        <div class="scroll">
          <table>
            <thead>
              <tr>
                <th>集群名称 / 标识</th>
                <th>环境</th>
                <th>状态</th>
                <th>引擎版本</th>
                <th>部署方式</th>
                <th>指标来源</th>
                <th class="actions">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="c of clusterList" :key="c.id">
                <td>
                  <div class="cluster-title">
                    <Boxes class="blue" />
                    <div>
                      <b>{{ c.name }}</b><small>{{ c.clusterKey }}</small>
                    </div>
                  </div>
                </td>
                <td>
                  <span
                    class="badge"
                    :class="c.environment === 'PROD' ? 'orange' : 'blue'"
                    >{{ label(c.environment) }}</span
                  >
                </td>
                <td>
                  <span :class="['badge', tone(c.status)]">{{
                    label(c.status)
                  }}</span>
                </td>
                <td>{{ c.engineVersion || "—" }}</td>
                <td>{{ c.seedAddresses?.join("、") || "—" }}</td>
                <td
                  v-if="
                    ['PENDING_APPROVAL', 'PENDING_MONITOR'].includes(c.status)
                  "
                  class="actions"
                >
                  <button class="link" @click="open('create', c)">
                    连接数据库</button
                  ><button
                    v-if="admin()"
                    class="link red"
                    @click="requestRemoval(c)"
                  >
                    移除接入
                  </button>
                </td>
                <td v-else class="actions">
                  <button class="link" @click="open('create', c)">编辑</button
                  ><button class="link" @click="go('overview', c.id)">
                    总览</button
                  ><button
                    class="link"
                    @click="go('settings', c.id, { section: 'nodes' })"
                  >
                    查看节点</button
                  ><button
                    class="link"
                    @click="go('settings', c.id, { section: 'sources' })"
                  >
                    查看采集</button
                  ><button
                    v-if="admin()"
                    class="link red"
                    @click="requestRemoval(c)"
                  >
                    移除接入
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="empty" v-if="!clusterList.length">
          {{ clusters.length ? "暂无匹配的集群" : "尚未接入集群" }}
        </div>
      </section>
    </template>
    <ConfigDialog
      v-if="removal"
      title="移除集群接入"
      :disabled="typed !== removal.clusterKey"
      :busy="removing"
      submit-label="确认移除"
      @submit="detach"
      @close="removal = undefined"
    >
      <p class="full">
        移除「{{
          removal.name
        }}」后，将停止采集和通知，解除用户授权并清除页面保存的连接凭据。保留历史记录，StarRocks
        实例和业务数据不受影响。
      </p>
      <label class="full"
        >请输入集群标识 {{ removal.clusterKey }} 确认<input
          v-model.trim="typed"
          required
          autocomplete="off"
      /></label>
    </ConfigDialog>
  </template>
  <section
    class="panel inventory"
    v-if="page === 'settings' && !listMode && cid"
  >
    <div class="head">
      <h2>集群节点 · {{ current?.name }}</h2>
      <Segments label="节点类型" v-if="inv">
        <button
          v-for="{ kind, count } in nodeKinds"
          :key="kind"
          :aria-pressed="nodeKind === kind"
          :class="{ active: nodeKind === kind }"
          @click="nodeKind = kind"
        >
          {{ kind || "全部" }} {{ count }}
        </button>
      </Segments>
      <button class="btn" @click="discover(current)" :disabled="probe">
        {{ probe ? "读取中…" : "刷新节点" }}
      </button>
    </div>
    <p v-if="message" class="note warn">{{ message }}</p>
    <div class="scroll" v-if="inv">
      <table aria-label="集群节点">
        <thead>
          <tr>
            <th>类型</th>
            <th>节点 IP</th>
            <th>状态</th>
            <th>
              {{
                nodeKind === "FE"
                  ? "角色"
                  : nodeKind === "BE"
                    ? "磁盘使用情况"
                    : "角色 / 磁盘使用情况"
              }}
            </th>
            <th>变化</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(n, i) in visibleNodes" :key="n.id || n.engineId || i">
            <td>{{ n.kind }}</td>
            <td
              class="node-address"
              :title="
                n.host && address(n) !== n.host
                  ? '指标映射 IP，节点上报主机名为 ' + n.host
                  : address(n)
              "
            >
              {{ address(n) || "—" }}
            </td>
            <td>
              <span v-if="n.state" :class="['badge', tone(n.state)]">{{
                label(n.state)
              }}</span><template v-else>—</template>
            </td>
            <td class="detail">
              <span
                class="leader badge"
                v-if="n.kind === 'FE' && n.role === 'LEADER'"
                ><Crown :size="14" aria-hidden="true" />Leader</span
              >
              <span v-else-if="n.kind === 'FE' && n.role">{{
                roleNames[n.role] || label(n.role)
              }}</span>
              <div
                class="disk"
                v-else-if="
                  n.kind === 'BE' &&
                  (diskPercent(n) != null ||
                    n.totalBytes != null ||
                    n.freeBytes != null)
                "
              >
                <template v-if="diskPercent(n) != null">
                  <meter
                    aria-label="磁盘使用率"
                    min="0"
                    max="100"
                    :value="diskPercent(n) ?? 0"
                  ></meter>
                  <b>{{ num(diskPercent(n)) }}%</b>
                </template>
                <span v-if="n.totalBytes != null && n.totalBytes > 0"
                  >已用 {{ bytes(diskUsed(n)) }} /
                  {{ bytes(n.totalBytes) }}</span
                >
                <small v-if="n.freeBytes != null"
                  >可用 {{ bytes(n.freeBytes) }}</small
                >
              </div>
              <template v-else>—</template>
            </td>
            <td>{{ n.change || "—" }}</td>
          </tr>
        </tbody>
      </table>
      <div class="empty" v-if="!visibleNodes.length">
        暂无{{ nodeKind }}节点
      </div>
    </div>
  </section>
  <button
    v-if="page === 'tasks'"
    class="btn"
    @click="
      target = '';
      compatible = false;
      backup = false;
      sheet = 'upgrade';
    "
  >
    引擎升级预检
  </button>
  <ConfigDialog
    v-if="sheet === 'upgrade'"
    title="引擎升级预检"
    cancel-label="关闭"
    submit-label=""
    @close="sheet = ''"
  >
    <div class="plan-options full">
      <strong>当前版本 · {{ current?.engineVersion || "版本未知" }}</strong>

      <div class="row tools">
        <label>目标版本<input v-model="target" placeholder="如 3.3.22" /></label
        ><label
          ><input type="checkbox" v-model="compatible" />
          已核对官方兼容矩阵与中间版本</label
        ><label
          ><input type="checkbox" v-model="backup" />
          已完成备份并验证恢复</label
        >
      </div>
      <p
        v-for="(v, k) of {
          同系列更高补丁版本:
            /^\d+\.\d+\.\d+$/.test(target) &&
            target.split('.').slice(0, 2).join('.') ===
              current?.engineVersion?.split('.').slice(0, 2).join('.') &&
            Number(target.split('.')[2]) >
              parseInt(current.engineVersion.split('.')[2]),
          兼容性人工核对: compatible,
          备份人工核对: backup,
          有效重启窗口: windows.length,
          无在途锁: nav.activeTaskCount === 0,
          采集在线: !nav.partial,
        }"
      >
        {{ v ? "✓" : "待确认" }}　{{ k }}
      </p>
    </div>
    <template #actions>
      <button
        type="button"
        v-if="admin()"
        class="primary"
        @click="
          sheet = '';
          go('changes', cid, { action: 'UPGRADE' });
        "
      >
        新建升级计划
      </button></template
    >
  </ConfigDialog>
  <button
    v-if="page === 'storage'"
    class="btn"
    @click="
      remove = '';
      sheet = 'scale';
    "
  >
    容量预测与缩容影响
  </button>
  <ConfigDialog
    v-if="sheet === 'scale'"
    title="容量预测与缩容影响"
    cancel-label="关闭"
    submit-label=""
    @close="sheet = ''"
  >
    <div class="plan-options full">
      <p>
        24 小时净增长 {{ bytes(cap.growth24hBytes) }} ·
        {{
          cap.growth24hBytes > 0 && cap.quality === "OK"
            ? "距满约 " + num(cap.freeBytes / cap.growth24hBytes) + " 天"
            : "样本不足或无正增长，暂不预测"
        }}。
      </p>
      <label
        >拟移除节点<select v-model="remove">
          <option value="">选择拟移除 BE</option>
          <option v-for="d in summary.disks" :value="d.nodeId">
            {{ d.name }}
          </option>
        </select></label
      >
      <p v-if="disk">
        预计最多迁移
        {{ bytes(disk.usedBytes) }}（含非数据文件），移除后理论余量
        {{ bytes(rest) }}。{{ rest <= 0 ? "容量不足。" : ""
        }}{{
          summary.disks.length <= 1
            ? "仅剩一个 BE，禁止缩容。"
            : "请核对分区副本、容灾域和目标磁盘水位。"
        }}
      </p>
      <p class="note">
        当前页有
        {{ data.items?.filter((t: any) => t.replicaCount === 1).length }}
        个单副本对象。
      </p>
    </div>
    <template #actions>
      <button
        type="button"
        v-if="admin()"
        class="primary"
        :disabled="
          !!remove && (!disk || summary.disks.length <= 1 || rest <= 0)
        "
        @click="
          sheet = '';
          go('changes', cid, { action: remove ? 'REMOVE_BE' : 'ADD_BE' });
        "
      >
        {{ remove ? "新建缩容计划" : "新建扩容计划" }}
      </button></template
    ></ConfigDialog
  >
</template>

<style scoped>
.plan-options {
  display: grid;
  gap: 10px;
}
.plan-options button {
  justify-self: start;
}
.plan-options select,
.plan-options input {
  max-width: 100%;
}
.plan-options .note {
  margin: 0;
}

.inventory .head {
  flex-wrap: wrap;
}
.inventory .segments {
  margin-right: auto;
}
.inventory .segments button {
  white-space: nowrap;
}
.inventory .detail {
  max-width: none;
  width: 46%;
}
.inventory .node-address,
.disk {
  font-variant-numeric: tabular-nums;
}
.leader {
  gap: 5px;
  font-weight: 600;
}
.disk {
  display: flex;
  align-items: center;
  gap: 12px;
}
.disk b {
  min-width: 57px;
  font-weight: 550;
}
.disk meter {
  width: clamp(72px, 7vw, 128px);
  height: 13px;
}
.disk small {
  padding-left: 12px;
  border-left: 1px solid var(--line);
}
.inventory td:first-child {
  font-weight: 600;
}

.start {
  display: grid;
  justify-items: center;
  gap: 22px;
  padding: 68px 12px;
  background: var(--surface);
}
.start > svg {
  width: 55px;
  height: 55px;
  color: var(--blue);
  stroke-width: 1.3;
}
.start h2 {
  font-size: 19px;
  margin: 0;
}
.cluster-title {
  display: flex;
  align-items: center;
  gap: 10px;
}
.cluster-title small {
  display: block;
  margin-top: 4px;
}
.cluster-title b {
  display: block;
  max-width: 185px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.cluster-title svg {
  width: 24px;
  height: 24px;
}
</style>
