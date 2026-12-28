<script setup lang="ts">
import { computed, inject, ref, watch } from "vue";
import {
  Radio,
  SlidersHorizontal,
  KeyRound,
  Archive,
  ChevronRight,
  RefreshCw,
} from "lucide-vue-next";
import { api, admin, date, label } from "./api";
import Sources from "./Sources.vue";
import Metadata from "./Metadata.vue";
import UsersPage from "./Users.vue";
import Planning from "./Planning.vue";
import Table from "./Table.vue";
import SettingTabs from "./SettingTabs.vue";
const { page, open, data, current, tab } = inject<any>("app");
const sources = ref<InstanceType<typeof Sources>>();
const metadata = ref<InstanceType<typeof Metadata>>();
const connected = computed(
  () =>
    !!data.value.cluster?.id &&
    !["PENDING_APPROVAL", "PENDING_MONITOR"].includes(
      data.value.cluster.status,
    ),
);
const tabs = computed(() => [
  ...(admin() ? ["集群列表"] : []),
  ...(connected.value ? ["采集状态", "集群节点"] : []),
  ...(admin() && data.value.cluster?.id ? ["元数据库"] : []),
  ...(data.value.cluster?.id ? ["连通记录", "高级设置"] : []),
]);
const initial =
  tab.value === "sources"
    ? "采集状态"
    : tab.value === "nodes"
      ? "集群节点"
      : "";
const active = ref(tabs.value.includes(initial) ? initial : tabs.value[0]);
watch(tabs, (names) => {
  if (!names.includes(active.value)) active.value = names[0];
});
const settings = computed(() => {
  const v = data.value;
  return [
    ...(connected.value
      ? [
          {
            icon: Radio,
            title: "监控采集",
            info: [
              label(current.value?.metricMode),
              v.lastSuccessAt && "最近采集 " + date(v.lastSuccessAt),
            ],
            action: "采集配置",
            run: () => sources.value?.edit(),
            busy: !!sources.value?.busy,
          },
        ]
      : []),
    {
      icon: SlidersHorizontal,
      title: "采样策略",
      info: ["采集周期 " + v.scrapeSec + " 秒"],
      action: "采样与变更",
      run: () => open("policy"),
    },
    {
      icon: KeyRound,
      title: "执行权限",
      info: [v.roleSummary],
      action: "凭据管理",
      run: () => open("bindings"),
    },
    {
      icon: Archive,
      title: "数据保留",
      info: v.retention
        ? [
            "原始指标 " + v.retention.rawMetricHours + " 小时",
            "操作审计 " + v.retention.auditDays + " 天",
            v.retention.autoClean ? "自动清理已开启" : "自动清理已关闭",
          ]
        : [],
      action: "保留策略",
      run: () => metadata.value?.edit(),
      busy: !metadata.value || metadata.value.busy,
    },
  ];
});
const runtime = ref<{ items: any[] }>();
let requestId = 0;
async function refreshRecords() {
  const id = ++requestId;
  runtime.value = undefined;
  try {
    const result = await api("desk/runtime");
    if (id === requestId) runtime.value = result;
  } catch {
    if (id === requestId) active.value = tabs.value[0];
  }
}
watch(active, (name) => {
  if (name === "连通记录") refreshRecords();
  else requestId++;
});
</script>
<template>
  <UsersPage v-if="page === 'users'" />
  <section v-else class="panel settings-page">
    <SettingTabs
      v-if="tabs.length > 1"
      label="设置分类"
      :items="tabs"
      v-model="active"
    >
      <button
        v-if="active === '连通记录'"
        class="btn"
        @click="refreshRecords"
        :disabled="!runtime"
      >
        <RefreshCw />刷新记录
      </button>
    </SettingTabs>
    <Planning v-if="active === '集群列表'" list-mode />
    <div v-if="active === '高级设置'" class="settings-list">
      <div v-for="item in settings" :key="item.title" class="setting-row">
        <div class="setting-title">
          <component :is="item.icon" />{{ item.title }}
        </div>
        <span>{{ item.info?.filter(Boolean).join("  ·  ") || "—" }}</span>
        <button
          v-if="admin()"
          class="link"
          :disabled="item.busy"
          @click="item.run"
        >
          {{ item.action }}<ChevronRight />
        </button>
      </div>
    </div>
    <Sources v-if="connected" ref="sources" :visible="active === '采集状态'" />
    <Planning v-if="active === '集群节点'" />
    <Metadata
      v-if="admin() && data.cluster?.id"
      ref="metadata"
      :visible="active === '元数据库'"
    />
    <div id="runtime-records" v-if="active === '连通记录'">
      <Table
        v-if="runtime"
        :rows="runtime.items"
        :cols="{
          source: '来源',
          target: '目标',
          endpoint: '地址',
          state: '状态',
          reason: '原因',
          lastAttemptAt: '最后尝试',
        }"
      />
      <span v-else role="status">正在加载记录…</span>
    </div>
  </section>
</template>
<style scoped>
.settings-page > :deep(.panel) {
  border: 0;
  padding: 0;
  border-radius: 0;
  box-shadow: none;
}
.settings-page > :deep(.panel),
#runtime-records {
  margin-top: 18px;
}
.setting-row {
  display: grid;
  grid-template-columns: clamp(150px, 16%, 220px) 1fr auto;
  align-items: center;
  min-height: 76px;
  gap: 12px;
  padding: 14px 4px;
}
.setting-row + .setting-row {
  border-top: 1px solid var(--line);
}
.setting-title {
  display: flex;
  align-items: center;
  gap: 12px;
  font-weight: 600;
}
.setting-title svg {
  width: 36px;
  height: 36px;
  padding: 9px;
  border-radius: 10px;
  color: var(--blue);
  background: var(--primary-soft);
}
.setting-row span {
  color: var(--secondary);
  font-size: 13px;
  overflow-wrap: anywhere;
}
.setting-row button {
  gap: 4px;
  min-height: var(--control);
}
.setting-row button svg {
  width: 14px;
}
@media (max-width: 760px) {
  .setting-row {
    grid-template-columns: 1fr auto;
    gap: 4px;
  }
  .setting-row span {
    grid-row: 2;
    grid-column: 1 / -1;
  }
  .setting-title svg {
    width: 28px;
    height: 28px;
    padding: 6px;
  }
}
</style>
