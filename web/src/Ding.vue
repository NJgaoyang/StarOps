<script setup lang="ts">
import { computed, inject, ref, watch } from "vue";
import { Send, ChevronRight, Bot, Plus, Pencil } from "lucide-vue-next";
import { api, label, ok, confirm, deliveryRow } from "./api";
import ConfigDialog from "./ConfigDialog.vue";
import Table from "./Table.vue";
import SettingTabs from "./SettingTabs.vue";
const active = ref("机器人配置");
const { data, go } = inject<any>("app");
const editing = ref(false);
const attempted = ref(false);
const modes: Record<string, string> = {
  NONE: "仅 Webhook",
  SIGNED: "加签",
  KEYWORD: "自定义关键词",
  ENTERPRISE: "企业机器人",
};
function editRobot() {
  reset();
  if (!saved.value.secretConfigured) {
    form.value.enabled = true;
    form.value.topics = [...topics];
  }
  editing.value = true;
}
function closeRobot() {
  editing.value = false;
  reset();
}
const topics = ["NODE", "RESOURCE"];
const levels = ["CRITICAL", "WARNING", "RECOVERY"];
const saved = ref<any>(),
  form = ref<any>(),
  records = ref<any[]>([]);
const webhook = ref(""),
  sign = ref(""),
  keyword = ref(""),
  message = ref(""),
  busy = ref(false);
const oldChannel = computed(
  () =>
    saved.value?.secretConfigured &&
    !saved.value?.webhookConfigured &&
    !webhook.value,
);
const address = "https://oapi.dingtalk.com/robot/send?access_token=";
const validUrl = computed(
  () =>
    webhook.value.startsWith(address) &&
    /^[a-zA-Z0-9_.=-]{1,2048}$/.test(webhook.value.slice(address.length)),
);
function fields(v: any) {
  const {
    name,
    enabled,
    topics,
    levels,

    provider,
    authMode,
    version,
  } = v;
  return {
    name,
    enabled,
    topics: [...topics],
    levels: [...levels],
    mentionPolicy: "NONE",
    mergeSec: 0,
    provider,
    authMode,
    version,
  };
}
function reset() {
  form.value = fields(saved.value);
  webhook.value = sign.value = keyword.value = message.value = "";
  attempted.value = false;
}
watch(webhook, (v) => {
  if (v && form.value.authMode === "ENTERPRISE") {
    form.value.authMode = "NONE";
    form.value.provider = "WEBHOOK";
  }
});
watch(
  () => form.value?.authMode,
  () => {
    sign.value = keyword.value = "";
  },
);
const error = computed(() => {
  const v = form.value;
  if (!v) return "";
  if (webhook.value && !validUrl.value)
    return "请粘贴完整的钉钉机器人 Webhook，包含 access_token 参数";
  if (!webhook.value && !saved.value.secretConfigured)
    return "请填写机器人 Webhook";
  if (!v.name.trim()) return "请填写机器人名称";
  if (!v.topics.length || !v.levels.length)
    return "请至少选择一种通知主题和一个通知级别";
  if (
    v.authMode === "SIGNED" &&
    !sign.value &&
    (webhook.value ||
      !saved.value.secretConfigured ||
      saved.value.authMode !== "SIGNED")
  )
    return "请填写机器人的加签密钥";
  if (
    v.authMode === "KEYWORD" &&
    !keyword.value &&
    (webhook.value || !saved.value.keywordMasked)
  )
    return "请填写机器人设置的关键词";
  return "";
});
let serial = 0;
async function history() {
  records.value = (await api("deliveries?limit=5")).items.map(deliveryRow);
}
watch(
  data,
  async () => {
    const id = ++serial;
    if (editing.value || busy.value) return;
    const v = await api("dingtalk");
    if (id !== serial || editing.value || busy.value) return;
    saved.value = v;
    reset();
    if (active.value === "最近通知") await history();
  },
  { immediate: true },
);
watch(active, (section) => {
  message.value = "";
  if (section === "最近通知") history();
});
async function save(action: "edit" | "toggle" | "remove" = "edit") {
  const remove = action === "remove";
  if (busy.value) return;
  if (remove && !(await confirm("确定移除当前集群的机器人并关闭通知？")))
    return;
  if (action === "edit" && error.value) {
    attempted.value = true;
    return;
  }
  const body =
    action === "toggle"
      ? { ...fields(saved.value), enabled: !saved.value.enabled }
      : remove
        ? { ...fields(saved.value), enabled: false, clearWebhook: true }
        : {
            ...form.value,
            webhook: webhook.value || undefined,
            signSecret:
              (form.value.authMode === "SIGNED" && sign.value) || undefined,
            keyword:
              (form.value.authMode === "KEYWORD" && keyword.value) || undefined,
          };
  busy.value = true;
  try {
    saved.value = await api("dingtalk", body, "PUT");
    closeRobot();
    active.value = "机器人配置";
    ok(
      remove
        ? "已移除机器人"
        : action === "toggle"
          ? saved.value.enabled
            ? "已启用机器人"
            : "已停用机器人"
          : "已保存机器人配置",
    );
  } finally {
    busy.value = false;
  }
}
async function test() {
  const { name, version } = saved.value;
  const topic = saved.value.topics[0];
  if (
    !(await confirm(
      `向「${name}」发送一条「${label(topic)}」测试通知。`,
      "发送钉钉测试通知",
      "确认发送",
    ))
  )
    return;
  busy.value = true;
  try {
    const row = await api("dingtalk/test", {
      channelVersion: version,
      sampleTopic: topic,
    });
    message.value =
      "测试通知 · " +
      label(deliveryRow(row).state) +
      (row.reason ? " · " + row.reason : "");
    await history();
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <section v-if="form" class="panel robot-page">
    <SettingTabs
      v-model="active"
      label="机器人管理"
      :items="['机器人配置', '最近通知']"
    >
      <button class="primary edit-robot" :disabled="busy" @click="editRobot">
        <template v-if="saved.secretConfigured"><Pencil />编辑配置</template>
        <template v-else><Plus />添加机器人</template>
      </button>
    </SettingTabs>
    <template v-if="active === '机器人配置'">
      <div v-if="!saved.secretConfigured" class="robot-empty">
        <Bot aria-hidden="true" />
        <strong>暂未添加机器人</strong>
      </div>
      <template v-else>
        <div class="robot-name">
          <Bot aria-hidden="true" />
          <h2>{{ saved.name }}</h2>
          <button
            class="robot-switch"
            type="button"
            role="switch"
            aria-label="启用通知"
            :aria-checked="saved.enabled"
            :disabled="busy || !saved.topics.length || !saved.levels.length"
            @click="save('toggle')"
          >
            {{ saved.enabled ? "已开启" : "已关闭" }}
          </button>
          <button
            class="btn tool-end"
            :disabled="busy || !saved.enabled || !saved.outboundEnabled"
            @click="test"
          >
            <Send />发送测试
          </button>
          <button class="link red" :disabled="busy" @click="save('remove')">
            移除机器人
          </button>
        </div>
        <dl>
          <div>
            <dt>通知主题</dt>
            <dd>{{ saved.topics.map(label).join("、") || "—" }}</dd>
          </div>
          <div>
            <dt>通知级别</dt>
            <dd>{{ saved.levels.map(label).join("、") || "—" }}</dd>
          </div>
          <div>
            <dt>安全设置</dt>
            <dd>{{ modes[saved.authMode] }}</dd>
          </div>
        </dl>
        <p v-if="!saved.topics.length" class="note warn">未选择通知主题</p>
        <p v-if="message" role="status">{{ message }}</p>
      </template>
    </template>
    <template v-else>
      <div class="list-tools test-tools">
        <h2>最近投递记录</h2>
        <button class="link tool-end" @click="go('deliveries')">
          查看通知记录<ChevronRight />
        </button>
      </div>
      <Table
        :rows="records"
        :cols="{
          createdAt: '创建时间',
          topic: '主题',
          state: '状态',
          attempts: '尝试次数',
          reason: '说明',
        }"
      />
    </template>
    <p
      v-if="
        saved.secretConfigured &&
        !saved.outboundEnabled &&
        active !== '最近通知'
      "
      class="note warn"
    >
      平台外发已关闭
    </p>
    <ConfigDialog
      v-if="editing"
      :title="saved.secretConfigured ? '编辑钉钉机器人' : '添加钉钉机器人'"
      :model="[form, webhook, sign, keyword]"
      :busy="busy"
      @close="closeRobot"
      @submit="save()"
      submit-label="保存配置"
    >
      <label
        >机器人名称<input
          v-model.trim="form.name"
          maxlength="40"
          required
          placeholder="如：运维通知"
      /></label>
      <label
        >安全设置<select
          v-model="form.authMode"
          :disabled="oldChannel"
          aria-label="安全设置"
        >
          <option value="NONE">仅 Webhook</option>
          <option value="SIGNED">加签</option>
          <option value="KEYWORD">自定义关键词</option>
          <option v-if="form.authMode === 'ENTERPRISE'" value="ENTERPRISE">
            企业机器人
          </option>
        </select></label
      >
      <label class="full"
        >Webhook 地址<input
          type="password"
          autocomplete="new-password"
          :required="!saved.secretConfigured"
          v-model.trim="webhook"
          :placeholder="
            saved.secretConfigured ? '已配置，留空保留原地址' : address + '…'
          "
          maxlength="2112"
          spellcheck="false"
      /></label>
      <label v-if="form.authMode === 'SIGNED' && !oldChannel" class="full"
        >加签密钥<input
          type="password"
          autocomplete="new-password"
          :required="
            !!webhook || !saved.secretConfigured || saved.authMode !== 'SIGNED'
          "
          v-model.trim="sign"
          maxlength="512"
          :placeholder="
            !webhook && saved.authMode === 'SIGNED' && saved.secretConfigured
              ? '已设置，留空保留原密钥'
              : '请输入机器人安全设置中的密钥'
          "
      /></label>
      <label v-if="form.authMode === 'KEYWORD'" class="full"
        >关键词<input
          :required="!!webhook || !saved.keywordMasked"
          v-model.trim="keyword"
          maxlength="80"
          :placeholder="
            !webhook && saved.keywordMasked
              ? '已设置，留空保留原关键词'
              : '请输入机器人安全设置中的关键词'
          "
      /></label>

      <div
        class="config-options full robot-options"
        v-for="row of [
          { title: '通知主题', key: 'topics', items: topics },
          { title: '通知级别', key: 'levels', items: levels },
        ]"
        :key="row.key"
        role="group"
        :aria-label="row.title"
      >
        <strong class="config-required">{{ row.title }}</strong>
        <label v-for="v of row.items" :key="v"
          ><input type="checkbox" :value="v" v-model="form[row.key]" />{{
            label(v)
          }}</label
        >
      </div>
      <div class="config-options full robot-options">
        <strong>启用通知</strong>
        <button
          class="robot-switch"
          type="button"
          role="switch"
          aria-label="启用通知"
          :aria-checked="form.enabled"
          @click="form.enabled = !form.enabled"
        >
          {{ form.enabled ? "已开启" : "已关闭" }}
        </button>
      </div>
      <p
        class="full red"
        role="alert"
        v-if="
          error &&
          (attempted || webhook || !form.topics.length || !form.levels.length)
        "
      >
        {{ error }}
      </p>
    </ConfigDialog>
  </section>
</template>
<style scoped>
.robot-empty,
.robot-name {
  display: flex;
  align-items: center;
  gap: 12px;
}
.robot-empty {
  flex-direction: column;
  justify-content: center;
  min-height: 240px;
}
.robot-empty > svg,
.robot-name > svg {
  color: var(--blue);
  width: 42px;
  height: 42px;
  padding: 9px;
  border-radius: 12px;
  background: var(--primary-soft);
}
.robot-empty > svg {
  width: 62px;
  height: 62px;
  padding: 14px;
  border-radius: 20px;
}
.robot-name {
  flex-wrap: wrap;
  margin: 20px 0;
}
.robot-name h2 {
  overflow-wrap: anywhere;
}
dl {
  margin: 0;
  display: grid;
  gap: 14px;
  padding: 16px 20px;
  background: var(--bg);
  border-radius: 10px;
}
dl > div {
  display: flex;
  align-items: baseline;
  gap: 16px;
}
dt {
  color: var(--muted);
  min-width: 5em;
  font-size: 13px;
}
dd {
  margin: 0;
}
.test-tools,
.robot-page > .note {
  margin-top: 18px;
}
p[role="status"] {
  padding: 14px;
  background: var(--primary-soft);
  border-radius: var(--field-radius);
  overflow-wrap: anywhere;
  white-space: pre-line;
}
.robot-options {
  border-top: 1px solid var(--line);
  padding-top: 12px;
}
.robot-options strong {
  min-width: 5em;
}
.robot-switch {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-height: 32px;
  color: var(--muted);
  font-size: 13px;
}
.robot-switch::before {
  content: "";
  width: 36px;
  height: 20px;
  border-radius: 12px;
  background: radial-gradient(circle at 10px 50%, white 7px, transparent 8px)
    #919cae;
}
.robot-switch[aria-checked="true"] {
  color: var(--blue);
}
.robot-switch[aria-checked="true"]::before {
  background: radial-gradient(circle at 26px 50%, white 7px, transparent 8px)
    var(--blue);
}
</style>
