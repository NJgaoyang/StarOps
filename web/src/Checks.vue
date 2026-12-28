<script setup lang="ts">
import { inject, ref, computed, watch } from "vue";
import { api, can, admin, ok, date, confirm } from "./api";
import ConfigDialog from "./ConfigDialog.vue";
import Table from "./Table.vue";
const { data, open } = inject<any>("app");
const state = ref<any>({}),
  minutes = ref(60),
  enabled = ref(false),
  key = ref("cpuPct"),
  threshold = ref(85),
  preview = ref<any[]>([]);
const diff = computed(() => {
  const [a, b] = data.value.items;
  if (!a || !b) return [];
  return a.items.flatMap((n: any) => {
    const before = b.items.find((x: any) => x.key === n.key);
    if (before?.status === n.status) return [];
    return [
      {
        ...n,
        before: before?.status,
        change: !before
          ? "新增检查"
          : n.status === "UNKNOWN"
            ? "证据不足"
            : n.status === "PASS"
              ? "已恢复"
              : "新增异常",
      },
    ];
  });
});
const modal = ref(""),
  busy = ref(false),
  revision = ref(0);
const indicators: Record<string, string> = {
  cpuPct: "CPU 使用率",
  memPct: "内存使用率",
  diskPct: "磁盘使用率",
  uptimeSec: "运行时长",
};
let generation = 0;
async function read() {
  const n = ++generation;
  const result = await api("desk/check");
  if (n === generation) state.value = result;
}
function edit(name: string) {
  const v = state.value;
  minutes.value = v.minutes || 60;
  enabled.value = !!v.enabled;
  key.value = v.key || "cpuPct";
  threshold.value = v.threshold || 85;
  preview.value = [];
  revision.value = v.revision;
  modal.value = name;
}
watch(data, read, { immediate: true });
watch([key, threshold], () => (preview.value = []));
async function act(action: string) {
  if (busy.value) return;
  if (
    action === "preview" &&
    !document
      .querySelector<HTMLFormElement>("#check-template")
      ?.reportValidity()
  )
    return;
  busy.value = true;
  try {
    const messages: Record<string, string> = {
      approve: "确认批准此检查模板？",
      disable: "确认停用并撤回检查模板？",
      submit: "确认提交检查模板，由另一位管理员审批？",
    };
    if (messages[action] && !(await confirm(messages[action]))) return;
    const result = await api("desk/check", {
      action,
      revision: modal.value ? revision.value : state.value.revision,
      ...(action === "schedule"
        ? { minutes: minutes.value, enabled: enabled.value }
        : { key: key.value, threshold: threshold.value }),
    });
    if (action === "preview") {
      preview.value = result.items;
      return;
    }
    modal.value = "";
    preview.value = [];
    ok(action === "submit" ? "已提交审批" : "操作成功");
    await read();
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <section class="panel">
    <div class="head">
      <h2>
        巡检计划
        <small>{{
          state.enabled ? "每 " + state.minutes + " 分钟" : "未启用"
        }}</small>
      </h2>
      <div class="tool-set" v-if="can('inspection.run')">
        <button
          class="btn"
          :disabled="busy || state.revision == null"
          @click="edit('schedule')"
        >
          配置计划
        </button>
        <button
          class="btn"
          :disabled="busy || state.revision == null"
          @click="edit('template')"
        >
          自定义检查
        </button>
      </div>
    </div>
    <p v-if="state.message" class="note">{{ state.message }}</p>
    <div class="facts">
      <div>
        <small>最新报告</small
        ><button
          v-if="state.items?.length"
          class="link"
          @click="open('inspection', state.items[0])"
        >
          #{{ state.items[0].id }} · {{ state.items[0].source }}
        </button>
      </div>
      <div>
        <small>最后成功</small>{{ date(state.items?.[0]?.lastSuccessAt) }}
      </div>
      <div><small>定时最近尝试</small>{{ date(state.lastAttemptAt) }}</div>
      <div>
        <small>下次执行</small>{{ state.enabled ? date(state.nextAt) : "—" }}
      </div>
    </div>
    <div class="check-tools">
      <div class="tool-set" v-if="can('inspection.run')">
        <small
          >检查模板 v{{ state.version }} ·
          {{ state.approved ? "已启用" : "未启用" }}</small
        >
        <small v-if="state.approved || state.status"
          >{{ indicators[state.key] }}
          {{ state.key === "uptimeSec" ? "＜" : "≥" }} {{ state.threshold
          }}{{ state.key === "uptimeSec" ? " 秒" : "%" }}</small
        >
        <span class="badge orange" v-if="state.status"
          >{{ state.author }} 提交 · 待另一位管理员审批</span
        >
        <button
          class="link"
          v-if="state.status && admin()"
          :disabled="busy"
          @click="act('approve')"
        >
          批准
        </button>
        <button
          class="link red"
          v-if="admin() && (state.approved || state.status)"
          :disabled="busy"
          @click="act('disable')"
        >
          停用并撤回
        </button>
      </div>
      <ConfigDialog
        v-if="modal === 'schedule'"
        title="配置巡检计划"
        :model="[minutes, enabled]"
        :busy="busy"
        @submit="act('schedule')"
        @close="modal = ''"
      >
        <label
          >执行间隔（分钟）<input
            type="number"
            min="1"
            max="43200"
            required
            v-model.number="minutes"
        /></label>
        <label><input type="checkbox" v-model="enabled" />定时执行</label>
      </ConfigDialog>
      <ConfigDialog
        v-if="modal === 'template'"
        title="自定义检查"
        form-id="check-template"
        :model="[key, threshold]"
        :busy="busy"
        submit-label="提交审批"
        :disabled="!preview.length"
        @submit="act('submit')"
        @close="modal = ''"
      >
        <label
          >检查项<select v-model="key" required>
            <option v-for="(name, k) in indicators" :value="k">
              {{ name }}{{ k === "uptimeSec" ? "低于" : "达到" }}
            </option>
          </select></label
        >
        <label
          >阈值（{{ key === "uptimeSec" ? "秒" : "%" }}）<input
            type="number"
            min="1"
            :max="key === 'uptimeSec' ? 31536000 : 100"
            required
            v-model.number="threshold"
        /></label>
        <Table
          class="full"
          v-if="preview.length"
          :rows="preview"
          :cols="{ name: '试跑项', status: '结果', note: '观测 / 阈值' }"
        />
        <template #actions
          ><button
            type="button"
            class="btn"
            @click="act('preview')"
            :disabled="busy"
          >
            试跑
          </button></template
        >
      </ConfigDialog>
      <details v-if="data.items.length > 1">
        <summary>
          本页报告 #{{ data.items[0].id }} 与 #{{ data.items[1].id }} 对比 ·
          {{ diff.length }} 项变化
        </summary>
        <Table
          :rows="diff"
          :cols="{
            name: '检查项',
            before: '上次',
            status: '本次',
            change: '变化',
            advice: '建议',
          }"
        />
      </details>
    </div>
  </section>
</template>
<style scoped>
.check-tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 24px;
}
.check-tools details {
  min-width: 0;
  max-width: 100%;
}
.check-tools details[open] {
  flex-basis: 100%;
}
</style>
