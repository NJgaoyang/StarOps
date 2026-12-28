<script setup lang="ts">
import { computed, ref, watch, nextTick, onUnmounted } from "vue";
import {
  ChevronRight,
  Database,
  Table2,
  Columns3,
  Search,
  RefreshCw,
  PanelLeftClose,
  ArrowRightToLine,
} from "lucide-vue-next";
import {
  fieldLabel,
  tableLabel,
  type Entry,
  type Catalog,
} from "./editorCatalog";

type Tip = {
  heading: string;
  detail: string;
  extra?: string;
  columns?: Entry[];
  inferred?: boolean;
};
const tip = ref<Tip>();
const popup = ref<HTMLElement>();
let anchor: HTMLElement | undefined;
function dismiss() {
  anchor?.removeAttribute("aria-describedby");
  anchor = undefined;
  tip.value = undefined;
}
function place() {
  const panel = popup.value;
  if (!anchor || !panel) return;
  if (!anchor.isConnected) return dismiss();
  const pos = anchor.getBoundingClientRect();
  const w = panel.offsetWidth,
    h = panel.offsetHeight;
  const clamp = (n: number, max: number) => Math.max(8, Math.min(max - 8, n));
  const room = pos.right + 10 + w <= window.innerWidth - 8;
  const x = room ? pos.right + 10 : pos.left;
  const y = room
    ? pos.top + (pos.height - h) / 2
    : pos.bottom + 8 + h < window.innerHeight
      ? pos.bottom + 6
      : pos.top - h - 6;
  panel.style.left = clamp(x, window.innerWidth - w) + "px";
  panel.style.top = clamp(y, window.innerHeight - h) + "px";
}
function show(event: Event, content: Tip) {
  dismiss();
  anchor = event.currentTarget as HTMLElement;
  anchor.setAttribute("aria-describedby", "schema-tip");
  tip.value = content;
  nextTick(place);
}
async function showTable(event: Event, db: string, table: Entry) {
  const target = event.currentTarget;
  show(event, {
    heading: db + "." + table.name,
    detail: tableLabel(db, table),
  });
  const columns =
    db === props.database
      ? current.value.get(table.name)
      : await load(db, table.name);
  if (anchor === target && tip.value && columns?.items.length) {
    tip.value.columns = columns.items;
    nextTick(place);
  }
}
function showColumn(event: Event, col: Entry) {
  const heading = fieldLabel(col),
    comment = col.columnComment?.trim();
  show(event, {
    heading,
    detail: col.name + " · " + col.type,
    extra: comment !== heading ? comment : undefined,
    inferred:
      heading !== comment && heading !== col.name && heading !== "暂无中文注释",
  });
}
window.addEventListener("resize", dismiss);
window.addEventListener("scroll", dismiss, true);
onUnmounted(() => {
  window.removeEventListener("resize", dismiss);
  window.removeEventListener("scroll", dismiss, true);
});

const props = defineProps<{
  catalog: Catalog;
  database?: string;
  canInsert: boolean;
  hints: (Entry & { object: string })[];
  loading: boolean;
  failed: boolean;
}>();
const emit = defineEmits<{ insert: [name: string]; close: []; refresh: [] }>();
const { load, level } = props.catalog;
const needle = ref("");

const expanded = ref(new Map<string, boolean>());
const searchExpansion = ref(new Map<string, boolean>());
watch(needle, () => searchExpansion.value.clear());
const openNodes = computed(() =>
  needle.value.trim() ? searchExpansion.value : expanded.value,
);
const key = (db?: string, table?: string) => JSON.stringify([db, table]);
function reset() {
  dismiss();

  expanded.value.clear();
  searchExpansion.value.clear();
  load();
}
watch(() => props.database, reset, { immediate: true });
function toggle(open: boolean, db: string, table?: string) {
  dismiss();
  openNodes.value.set(key(db, table), !open);
  if (!open && db !== props.database && !level(db, table)) load(db, table);
}
const current = computed(() => {
  const tables = new Map<
    string,
    {
      items: Entry[];
      tableComment?: string;
      loading?: boolean;
      failed?: boolean;
      partial?: boolean;
    }
  >();
  for (const col of props.hints) {
    if (!tables.has(col.object))
      tables.set(col.object, { items: [], tableComment: col.tableComment });
    tables.get(col.object)!.items.push(col);
  }
  return tables;
});
const tree = computed(() => {
  const term = needle.value.trim().toLowerCase();
  const match = (name: string) => name.toLowerCase().includes(term);
  const names = (level()?.items || [])
    .map((d) => d.name)
    .filter((n) => n !== props.database);
  if (props.database) names.unshift(props.database);
  return names.flatMap((db) => {
    const active = db === props.database;
    const source = active
      ? [...current.value].map(([name, level]) => ({
          name,
          type: "",
          tableComment: level.tableComment,
        }))
      : level(db)?.items || [];
    const tables = source.flatMap((t) => {
      const columns = active ? current.value.get(t.name) : level(db, t.name);
      const all = match(db) || match(t.name) || match(tableLabel(db, t));
      const fields = all
        ? columns?.items
        : columns?.items.filter(
            (f) =>
              match(f.name) ||
              match(f.columnComment || "") ||
              match(fieldLabel(f)),
          );
      if (!all && !fields?.length) return [];
      return [
        {
          ...t,
          fields,
          columns,
          open: openNodes.value.get(key(db, t.name)) ?? !all,
        },
      ];
    });
    if (!match(db) && !tables.length) return [];
    return [
      {
        name: db,
        active,
        tables,
        open: openNodes.value.get(key(db)) ?? (active || !match(db)),
      },
    ];
  });
});
</script>
<template>
  <section
    class="schema"
    aria-label="库表目录"
    @keydown.esc="tip && ($event.stopPropagation(), dismiss())"
    @click="dismiss"
  >
    <Teleport to="body">
      <div
        v-if="tip"
        class="schema-tip"
        role="tooltip"
        id="schema-tip"
        ref="popup"
      >
        <div>{{ tip.heading }}<small v-if="tip.inferred">释义</small></div>
        <div v-if="tip.detail" class="tip-detail">{{ tip.detail }}</div>
        <template v-if="tip.columns">
          <div
            class="tip-column"
            v-for="c in tip.columns.slice(0, 10)"
            :key="c.name"
          >
            <span>{{ c.name }}</span><span>{{ c.type }}</span
            ><span>{{
              fieldLabel(c) === "暂无中文注释" ? "" : fieldLabel(c)
            }}</span>
          </div>
          <div class="tip-detail" v-if="tip.columns.length > 10">
            共 {{ tip.columns.length }} 列，展开查看全部
          </div>
        </template>
        <div v-if="tip.extra" class="tip-detail">{{ tip.extra }}</div>
      </div>
    </Teleport>
    <div class="schema-head">
      <b>库表目录</b>
      <button
        title="刷新库表"
        :disabled="loading || level()?.loading"
        @click="
          reset();
          emit('refresh');
        "
      >
        <RefreshCw :class="{ spin: loading || level()?.loading }" />
      </button>
      <button title="收起库表" @click="emit('close')">
        <PanelLeftClose />
      </button>
    </div>
    <label class="schema-find"
      ><Search /><input
        type="search"
        v-model="needle"
        aria-label="搜索库、表或字段"
        placeholder="搜索库、表或字段"
    /></label>
    <div class="branches">
      <div v-for="db in tree" :key="db.name">
        <button
          class="branch database"
          :class="{ current: db.active }"
          :aria-expanded="db.open"
          :title="db.name"
          @click="toggle(db.open, db.name)"
        >
          <ChevronRight class="arrow" /><Database /><span>{{ db.name }}</span
          ><small v-if="db.active">当前</small>
        </button>
        <div v-if="db.open" class="nodes">
          <div v-for="table in db.tables" :key="table.name">
            <div class="table-line">
              <button
                class="branch table-name"
                :aria-expanded="table.open"
                @mouseenter="showTable($event, db.name, table)"
                @mouseleave="dismiss"
                @focus="showTable($event, db.name, table)"
                @blur="dismiss"
                @click="toggle(table.open, db.name, table.name)"
              >
                <ChevronRight class="arrow" /><Table2 /><span>{{
                  table.name
                }}</span>
              </button>
              <button
                v-if="db.active && canInsert"
                class="insert"
                :title="'插入表名 ' + table.name"
                @click="emit('insert', table.name)"
              >
                <ArrowRightToLine />
              </button>
            </div>
            <div v-if="table.open" class="columns">
              <component
                :is="db.active && canInsert ? 'button' : 'div'"
                class="branch field"
                v-for="col in table.fields"
                :key="col.name"
                tabindex="0"
                @mouseenter="showColumn($event, col)"
                @mouseleave="dismiss"
                @focus="showColumn($event, col)"
                @blur="dismiss"
                @click="db.active && canInsert && emit('insert', col.name)"
              >
                <Columns3 /><span>{{ col.name }}</span
                ><small>{{ col.type }}</small>
              </component>
              <div class="status" v-if="table.columns?.loading">读取中…</div>
              <button
                class="status link"
                v-else-if="table.columns?.failed"
                @click="load(db.name, table.name)"
              >
                字段读取失败，重试
              </button>
              <div class="status" v-else-if="!table.fields?.length">
                暂无可见字段
              </div>
              <div class="status" v-if="table.columns?.partial">
                仅显示部分字段
              </div>
            </div>
          </div>
          <div
            class="status"
            v-if="db.active ? loading : level(db.name)?.loading"
          >
            读取中…
          </div>
          <button
            class="status link"
            v-else-if="db.active ? failed : level(db.name)?.failed"
            @click="db.active ? emit('refresh') : load(db.name)"
          >
            表读取失败，重试
          </button>
          <div class="status" v-else-if="!db.tables.length">暂无可见表</div>
          <div class="status" v-if="level(db.name)?.partial">仅显示部分表</div>
        </div>
      </div>
      <div class="status" v-if="level()?.loading">读取中…</div>
      <button class="status link" v-else-if="level()?.failed" @click="load()">
        库列表读取失败，重试
      </button>
      <div class="status" v-else-if="!tree.length">
        {{ needle ? "已加载的库表中无匹配项" : "暂无可见库表" }}
      </div>
      <div class="status" v-if="level()?.partial">仅显示部分库</div>
    </div>
  </section>
</template>
<style scoped>
.schema-tip {
  pointer-events: none;
  position: fixed;
  z-index: 2200;
  max-width: min(460px, calc(100vw - 16px));
  max-height: calc(100dvh - 16px);
  overflow: hidden;
  padding: 10px 14px;
  border-radius: 8px;
  color: #fff;
  background: #182c49;
  box-shadow: 0 6px 18px #1426452b;
  font-size: 14px;
  font-weight: 600;
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.schema-tip small {
  display: inline-block;
  margin-left: 10px;
  padding: 0 5px;
  background: #314a69;
  border-radius: 4px;
  color: #c9defc;
  font-size: 11px;
  font-weight: 400;
  vertical-align: 1px;
}
.tip-column {
  display: grid;
  grid-template-columns: minmax(80px, 1fr) auto auto;
  gap: 12px;
  font: 12px/1.85 system-ui;
  color: #d2e3fb;
}
.tip-column span:first-child {
  color: white;
  font-family: monospace;
}
.tip-detail {
  margin-top: 3px;
  color: #d2e3fb;
  font-size: 12px;
  font-weight: 400;
}

.schema {
  display: flex;
  flex-direction: column;
  width: clamp(246px, 19vw, 320px);
  flex: none;
  min-height: 0;
  border-right: 1px solid var(--line);
  background: #fff;
  font-size: 13px;
}
.schema-head {
  height: 42px;
  flex: none;
  display: flex;
  align-items: center;
  padding: 0 9px 0 15px;
  gap: 3px;
  border-bottom: 1px solid var(--line);
  background: var(--glass);
}
.schema-head b {
  flex: 1;
  color: var(--ink);
  font-size: 14px;
}
.schema-head button,
.insert {
  width: 28px;
  height: 28px;
  border-radius: var(--field-radius);
  color: var(--secondary);
  flex: none;
}
.schema-head button:hover,
.insert:hover {
  color: var(--blue);
  background: var(--primary-soft);
}
.schema-find {
  display: flex;
  position: relative;
  margin: 12px 12px 9px;
  align-items: center;
}
.schema-find svg {
  position: absolute;
  left: 10px;
  color: var(--muted);
  pointer-events: none;
}
.schema-find input {
  width: 100%;
  padding-left: 32px;
  font-size: 13px;
  min-height: var(--control);
}
.branches {
  overflow: auto;
  padding: 0 7px 12px;
  scrollbar-width: thin;
}
.branch,
.table-line {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 6px;
  width: 100%;
  min-height: 33px;
  border-radius: var(--field-radius);
  min-width: 0;
  padding: 0 5px;
}
.branch span,
.branch small {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.branch small {
  font-size: 11px;
  margin-left: auto;
  color: var(--muted);
  flex: none;
  max-width: 44%;
}
.branch svg {
  color: var(--blue);
}
.branch .arrow {
  color: var(--muted);
  width: 14px;
}
.branch[aria-expanded="true"] .arrow {
  transform: rotate(90deg);
}
.database {
  font-weight: 600;
  color: var(--ink);
  margin: 2px 0;
}
.database small {
  font-weight: 400;
}
.current,
.database:hover,
.table-line:hover,
.field:hover,
.field:focus-visible {
  background: var(--bg);
}
.current,
.current svg,
.current small {
  color: var(--blue);
}
.current {
  background: var(--primary-soft);
}
.nodes {
  margin-left: 12px;
  border-left: 1px solid var(--line);
  padding-left: 3px;
}
.table-line {
  padding: 0 3px 0 0;
  gap: 1px;
}
.columns {
  margin-left: 27px;
  border-left: 1px solid var(--line);
  padding-left: 3px;
}
.field {
  min-height: 29px;
  font-size: 12px;
}
.field svg {
  color: var(--success);
  width: 14px;
}
.status {
  font-size: 12px;
  padding: 7px;
  color: var(--muted);
}
.status.link {
  color: var(--blue);
}
@media (max-width: 1000px) {
  .schema {
    position: absolute;
    inset: 0 auto 0 0;
    z-index: 7;
    width: min(300px, 91%);
    box-shadow: 4px 0 14px #18395b14;
  }
}
@media (pointer: coarse) {
  .schema-head {
    height: 52px;
  }
  .schema-head button,
  .insert {
    width: var(--control);
    height: var(--control);
  }
  .branches .branch,
  .branches .table-line {
    min-height: var(--control);
  }
}
</style>
