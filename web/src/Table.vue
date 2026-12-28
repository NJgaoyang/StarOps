<script setup lang="ts">
import { display, tone } from "./api";
import { computed } from "vue";
import { Inbox } from "lucide-vue-next";
const props = defineProps<{
  rows: any[];
  cols: Record<string, string>;
  pick?: boolean;
  inspect?: (row: any) => void;
}>();
const selected = defineModel<string[]>({ default: () => [] });
const partial = computed(
  () =>
    !all.value && props.rows?.some((row) => selected.value.includes(row.id)),
);
const all = computed({
  get: () =>
    !!props.rows?.length &&
    props.rows.every((r) => selected.value.includes(r.id)),
  set: (b) => (selected.value = b ? props.rows.map((r) => r.id) : []),
});
</script>
<template>
  <div
    class="scroll"
    :class="{ selectable: pick }"
    :tabindex="rows?.length ? 0 : undefined"
  >
    <table>
      <thead>
        <tr>
          <th scope="col" v-if="pick">
            <span class="mobile-select-label">全选本页</span>
            <input
              type="checkbox"
              aria-label="全选本页"
              :indeterminate="partial"
              :disabled="!rows?.length"
              v-model="all"
            />
          </th>
          <th scope="col" v-for="v in cols">{{ v }}</th>
          <th scope="col" v-if="$slots.default" class="actions">操作</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="(r, i) in rows" :key="String(r.id || r.key || r.seq) + i">
          <td v-if="pick">
            <input
              type="checkbox"
              :aria-label="'选择第 ' + (i + 1) + ' 行'"
              v-model="selected"
              :value="r.id"
            />
          </td>
          <td
            v-for="(v, k) in cols"
            :data-field="k"
            :data-label="v"
            :title="
              k === 'displayAddress' && r.host !== r.displayAddress
                ? '指标映射 IP，节点上报主机名为 ' + r.host
                : display(k, r[k])
            "
          >
            <button
              v-if="inspect && k === 'displayAddress'"
              class="link"
              @click="inspect(r)"
            >
              {{ display(k, r[k]) }}
            </button>
            <span
              v-else-if="k === 'kind' && ['FE', 'BE'].includes(r.kind)"
              :class="['node-type', r.kind]"
              >{{ r.kind }}</span
            >
            <span v-else-if="k === 'sqlClass'" class="sql-type">{{
              display(k, r[k])
            }}</span>
            <span
              v-else-if="
                [
                  'state',
                  'status',
                  'severity',
                  'approvalState',
                  'outcome',
                  'verdict',
                ].includes(k)
              "
              :class="['badge', tone(r[k])]"
              >{{ display(k, r[k]) }}</span
            >
            <span
              v-else-if="k === 'warnings' && r[k]?.length"
              class="badge orange"
              >{{ display(k, r[k]) }}</span
            >
            <template v-else-if="k.endsWith('Pct') && r[k] != null"
              ><span class="percentage">{{ display(k, r[k]) }}</span
              ><meter
                :class="{ exceeded: r.warnings?.includes(k) }"
                :aria-label="v"
                min="0"
                max="100"
                :value="r[k]"
            /></template>
            <span
              v-else
              :class="{
                mono: k === 'maskedSql' || k === 'queryId',
                strong: k === 'name' || k === 'kind',
              }"
              >{{ display(k, r[k]) }}</span
            >
          </td>
          <td v-if="$slots.default" class="actions"><slot :row="r" /></td>
        </tr>
      </tbody>
    </table>
    <div v-if="!rows?.length" class="empty" role="status">
      <Inbox :size="28" /><slot name="empty">暂无匹配数据</slot>
    </div>
  </div>
</template>
