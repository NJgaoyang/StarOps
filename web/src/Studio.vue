<script setup lang="ts">
import { computed, inject, ref, watch, onUnmounted, nextTick } from "vue";
import { api, query, cid, can, confirm } from "./api";
import { download, asCSV, personal } from "./work";
import { editorCatalog } from "./editorCatalog";
import QuerySchema from "./QuerySchema.vue";
import { SqlCode } from "./lazy";
import {
  Database,
  FileCode2,
  Play,
  History,
  Maximize,
  Minimize,
  Plus,
  PanelLeftOpen,
  X,
  Download,
  WandSparkles,
  Table2,
} from "lucide-vue-next";
const wide = ref(false),
  code = ref<any>(),
  cursor = ref("1 : 1"),
  tabList = ref<HTMLElement>(),
  hintLoading = ref(false),
  hints = ref<any[]>([]),
  hintError = ref("");
import Table from "./Table.vue";
const { data, page, open, go } = inject<any>("app");
const result = ref<any>({}),
  error = ref(""),
  search = ref("");
const catalog = editorCatalog();
const dbKey = personal("editor.database");
const database = ref(sessionStorage.getItem(dbKey) || "");
const databaseOptions = computed(
  () => catalog.level()?.items.map((item) => item.name) || [],
);
const target = ref({ sql: "", selected: 0 });
async function reloadCatalog() {
  catalog.reset();
  await read();
}
const k = personal("drafts");
const narrow = window.matchMedia("(max-width: 1000px)");
const schemaOpen = ref(!narrow.matches);
const compact = ref(narrow.matches);
const workbench = ref<HTMLElement>();
async function setSchema(show: boolean) {
  schemaOpen.value = show;
  await nextTick();
  if (compact.value || !show)
    workbench.value
      ?.querySelector<HTMLElement>(show ? ".schema-find input" : ".schema-open")
      ?.focus({ preventScroll: true });
}
function resizeSchema() {
  compact.value = narrow.matches;
  schemaOpen.value = !narrow.matches;
}
narrow.addEventListener("change", resizeSchema);
onUnmounted(() => narrow.removeEventListener("change", resizeSchema));
function insert(name: string) {
  code.value?.insertIdentifier(name);
  if (narrow.matches) schemaOpen.value = false;
}
let serial = 0;
function draft(sql: string) {
  return { id: ++serial, sql, output: null as any };
}
const saved: string[] = JSON.parse(sessionStorage.getItem(k) ?? '[""]');
const drafts = ref(saved.map(draft));
const index = ref(0),
  limit = ref(100),
  working = ref(false);
const active = computed(() => drafts.value[index.value]);
const output = computed(() => active.value?.output);
const list = computed(() =>
  (result.value.items || []).filter((r: any) =>
    JSON.stringify(r).toLowerCase().includes(search.value.toLowerCase()),
  ),
);
watch(active, () => {
  cursor.value = "1 : 1";
  target.value = { sql: "", selected: 0 };
});
function revealTab() {
  const list = tabList.value;
  const tab = list?.querySelector<HTMLElement>(".chosen");
  if (!list || !tab) return;
  const bounds = list.getBoundingClientRect(),
    box = tab.getBoundingClientRect();
  const right =
    bounds.right -
    (list.querySelector<HTMLElement>(":scope > button")?.offsetWidth || 0);
  if (box.left < bounds.left) list.scrollLeft += box.left - bounds.left;
  else if (box.right > right) list.scrollLeft += box.right - right;
}
watch(active, revealTab, { flush: "post" });
watch(tabList, (node, _, cleanup) => {
  if (!node) return;
  const observer = new ResizeObserver(revealTab);
  observer.observe(node);
  cleanup(() => observer.disconnect());
});
let hintRequest = 0;
async function refreshHints() {
  if (page.value !== "editor") return;
  const request = ++hintRequest;
  hintLoading.value = true;
  try {
    const m = await api(
      "desk/hints" + (database.value ? query({ db: database.value }) : ""),
      undefined,
      "GET",
      true,
    );
    if (request !== hintRequest) return;
    database.value = m.database || "";
    hints.value = m.items || [];
    hintError.value = m.partial ? "字段提示不完整" : "";
  } catch {
    if (request !== hintRequest) return;
    hints.value = [];
    hintError.value = "当前库字段加载失败，请检查集群连接和库表权限";
  } finally {
    if (request === hintRequest) hintLoading.value = false;
  }
}
function changeDatabase() {
  sessionStorage.setItem(dbKey, database.value);
  hints.value = [];
  hintError.value = "";
  refreshHints();
}
let clock = 0;
async function read() {
  const s = ++clock;
  error.value = "";
  try {
    const r = await api("desk/history");
    if (clock !== s) return;
    result.value = r;
    if (page.value === "editor") {
      const dbs = await catalog.load();
      if (clock !== s) return;
      if (
        !dbs.failed &&
        database.value &&
        !dbs.items.some((d) => d.name === database.value)
      )
        database.value = "";
    }
    if (r.identity) await refreshHints();
    else {
      hints.value = [];
      hintError.value = "";
    }
  } catch (e: any) {
    if (s === clock) {
      result.value = {};
      error.value = e.message;
    }
  }
}
watch(data, read, { immediate: true });
watch(
  () => drafts.value.map((d) => d.sql),
  (texts) => sessionStorage.setItem(k, JSON.stringify(texts)),
);
function add(text = "") {
  drafts.value.push(draft(text));
  index.value = drafts.value.length - 1;
}
async function remove(i: number) {
  const d = drafts.value[i];
  if (
    working.value ||
    !(await confirm(
      "关闭后将删除「查询 " + d.id + "」的草稿，确认关闭？",
      "关闭查询",
    ))
  )
    return;
  drafts.value.splice(i, 1);
  if (i <= index.value) index.value = Math.max(0, index.value - 1);
}
async function exportResult() {
  const r = output.value;
  await api("desk/result", { queryId: r.queryId });
  download(
    "result",
    asCSV([r.columns, ...r.items.map((v: any) => v.cells)]),
    true,
  );
}
async function run() {
  const sql = target.value.sql;
  if (!active.value || working.value || !sql || !result.value.identity) return;
  working.value = true;
  const current = active.value;
  current.output = null;
  try {
    current.output = await api("desk/run", {
      sql,
      database: database.value,
      limit: limit.value,
    });
  } catch (e: any) {
    current.output = {
      status: "FAILED",
      message: e.message,
      items: [],
      columns: [],
      elapsedMs: 0,
    };
  } finally {
    working.value = false;
  }
}
function profile(q: any) {
  go("sql", cid.value, { queryId: q.queryId, sqlScope: "ALL" });
}
</script>
<template>
  <template v-if="page === 'editor'">
    <section
      ref="workbench"
      class="workbench"
      :class="{ wide }"
      @keydown.esc="compact && schemaOpen ? setSchema(false) : (wide = false)"
    >
      <button
        v-if="schemaOpen"
        class="schema-backdrop"
        aria-hidden="true"
        tabindex="-1"
        @click="setSchema(false)"
      ></button>
      <QuerySchema
        :catalog="catalog"
        :can-insert="!!active"
        v-if="schemaOpen && (result.items || error)"
        :database="database"
        :hints="hints"
        :loading="hintLoading"
        :failed="!!hintError && !hints.length"
        @insert="insert"
        @close="setSchema(false)"
        @refresh="reloadCatalog"
      />
      <div class="query-main" :inert="compact && schemaOpen">
        <div class="query-tabs">
          <button
            v-if="!schemaOpen"
            class="schema-open"
            title="展开库表"
            @click="setSchema(true)"
          >
            <PanelLeftOpen />
          </button>
          <div class="query-files" ref="tabList">
            <div
              v-for="(d, i) in drafts"
              :key="d.id"
              class="query-file"
              :class="{ chosen: i === index }"
            >
              <button :aria-pressed="i === index" @click="index = i">
                <FileCode2 />查询 {{ d.id }}
              </button>
              <button
                class="close-tab"
                :title="'关闭查询 ' + d.id"
                :aria-label="'关闭查询 ' + d.id"
                :disabled="working"
                @click="remove(i)"
              >
                <X />
              </button>
            </div>
            <button title="新建查询" v-if="drafts.length < 10" @click="add()">
              <Plus />
            </button>
          </div>
          <button title="查询历史" @click="go('history')">
            <History /><span class="history-label">查询历史</span>
          </button>
          <button :title="wide ? '退出全屏' : '全屏'" @click="wide = !wide">
            <Minimize v-if="wide" /><Maximize v-else />
          </button>
        </div>
        <template v-if="active">
          <div class="query-tools">
            <button
              class="primary"
              :disabled="working || !result.identity || !target.sql"
              @click="run"
            >
              <Play fill="currentColor" />{{
                working ? "执行中…" : target.selected ? "运行选中" : "运行当前"
              }}<kbd>Ctrl ↵</kbd>
            </button>
            <select v-model.number="limit" aria-label="最大行数">
              <option v-for="n in [10, 100, 500]" :value="n">{{ n }} 行</option>
            </select>
            <label v-if="result.identity" class="db-name"
              ><Database />
              <select
                v-model="database"
                aria-label="当前数据库"
                :disabled="working || !databaseOptions.length"
                @change="changeDatabase"
              >
                <option disabled value="">选择数据库</option>
                <option
                  v-for="name in databaseOptions"
                  :key="name"
                  :value="name"
                >
                  {{ name }}
                </option>
              </select>
            </label>
            <div class="grow"></div>
            <button title="代码提示 Ctrl + Space" @click="code?.suggest()">
              <WandSparkles />提示
            </button>
            <button
              v-if="database === 'starops_workspace'"
              @click="add('SELECT *\nFROM activity\nORDER BY event_time DESC')"
              :disabled="drafts.length >= 10"
            >
              <FileCode2 />示例查询
            </button>
          </div>
          <SqlCode
            :catalog="catalog"
            :key="active.id"
            ref="code"
            v-model="active.sql"
            :hints="hints"
            :database="database"
            @target="target = $event"
            @cursor="cursor = $event"
            @run="run"
          />
          <div class="query-footer">
            <span v-if="error || result.message" class="warn">{{
              error || result.message
            }}</span>
            <span v-if="hintError" class="warn">{{ hintError }}</span>
            <span class="grow"></span>
            <span v-if="target.selected">已选 {{ target.selected }} 字符</span>
            <span>{{ cursor }}</span><span>{{ active.sql.length }} / 8192</span>
          </div>
          <div class="query-result">
            <div class="query-tools">
              <strong><Table2 />查询结果</strong>
              <span v-if="working" class="muted">正在查询…</span>
              <span
                v-else-if="output && output.status !== 'FAILED'"
                class="muted"
                >{{ output.message }} · {{ output.items.length }} 行 ·
                {{ output.elapsedMs }} ms</span
              >
              <div class="grow"></div>
              <button
                v-if="
                  output?.items.length && output.queryId && can('sql.export')
                "
                @click="exportResult"
              >
                <Download />导出本次结果
              </button>
            </div>
            <div class="scroll" tabindex="0" v-if="output?.columns.length">
              <table>
                <thead>
                  <tr>
                    <th>#</th>
                    <th v-for="v in output.columns">{{ v }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(r, i) in output.items">
                    <td>{{ Number(i) + 1 }}</td>
                    <td v-for="v in r.cells" :title="v">{{ v }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div class="query-empty" v-else-if="output?.status === 'FAILED'">
              {{ output.message }}
            </div>
            <div class="query-empty" v-else-if="!output">
              <Table2 />{{ working ? "执行中…" : "暂无结果" }}
            </div>
          </div>
        </template>
      </div>
    </section>
  </template>
  <template v-else>
    <section class="panel">
      <Teleport to="#page-filters"
        ><input
          type="search"
          placeholder="筛选最近 100 条记录"
          v-model="search"
        /><button class="btn" @click="go('editor')">
          打开编辑器
        </button></Teleport
      >
      <p v-if="error" class="note warn">{{ error }}</p>
      <Table
        :rows="list"
        :cols="{
          at: '执行时间',
          summary: '脱敏 SQL',
          status: '结果',
          rowCount: '返回行数',
          elapsedMs: '耗时',
          queryId: 'Query ID',
        }"
        ><template #default="{ row }"
          ><button
            class="link"
            v-if="row.target"
            @click="
              async () => open('query', await api('queries/' + row.target))
            "
          >
            查看 Profile</button
          ><button class="link" v-else-if="row.queryId" @click="profile(row)">
            查找审计样本
          </button></template
        ></Table
      >
    </section>
  </template>
</template>
<style scoped>
.query-main {
  display: flex;
  flex-direction: column;
  min-width: 0;
  flex: 1;
}
.schema-backdrop {
  display: none;
}
.schema-open {
  padding-left: 14px;
}
.workbench {
  display: flex;
  position: relative;
  background: white;
  border: 1px solid var(--line);
  border-radius: var(--card-radius);
  overflow: hidden;
  height: calc(100dvh - var(--topbar) - 32px);
  min-height: 520px;
  box-shadow: var(--shadow);
  color: var(--secondary);
}
.workbench.wide {
  position: fixed;
  inset: 0;
  height: 100dvh;
  z-index: 1100;
  border-radius: 0;
}
.query-tabs,
.query-files,
.query-tools,
.query-footer,
.workbench span,
.workbench strong {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 13px;
}
.query-tabs,
.query-tools,
.query-footer {
  border-bottom: 1px solid var(--line);
  padding: 0 16px;
  gap: 16px;
}
.query-tabs {
  min-height: 42px;
  background: var(--bg);
  padding-left: 0;
}
.query-tabs button,
.query-tools button:not(.primary) {
  height: var(--control);
}
.query-tabs > button,
.query-tools button:not(.primary) {
  border-radius: var(--pill);
  min-width: var(--control);
}
.query-tabs > button:hover,
.query-tools button:not(.primary):enabled:hover {
  background: var(--container);
}
.query-files {
  align-self: stretch;
  overflow: auto;
  flex: 1;
  gap: 0;
  scrollbar-width: thin;
}
.query-files > button,
.query-file {
  display: flex;
  align-items: center;
  flex: none;
  height: 100%;
  border-right: 1px solid var(--line);
}
.query-files > button {
  position: sticky;
  right: 0;
  width: 42px;
  background: var(--bg);
}
.query-file {
  padding-right: 7px;
}
.query-file button:first-child {
  height: 100%;
  padding: 0 7px 0 13px;
}
.query-file .close-tab {
  width: 24px;
  height: 24px;
  border-radius: var(--pill);
  color: var(--muted);
}
.query-file .close-tab:hover:not(:disabled),
.query-file .close-tab:focus-visible {
  color: var(--ink);
  background: var(--hover);
}
.query-files .chosen {
  color: var(--blue);
  background: white;
  box-shadow: inset 0 3px var(--blue);
  font-weight: 600;
}
.workbench :deep(svg) {
  width: 16px;
  height: 16px;
}
.query-tools {
  flex-wrap: wrap;
  min-height: 52px;
  padding: 8px 15px;
  gap: 13px;
}

.query-tools .db-name select {
  max-width: min(220px, 50vw);
}
.query-tools .db-name {
  display: flex;
  align-items: center;
  gap: 6px;
  padding-left: 12px;
  border-left: 1px solid var(--line);
  color: var(--secondary);
  overflow-wrap: anywhere;
}
.query-tools kbd {
  font: 11px system-ui;
  color: #e3ecff;
  margin-left: 2px;
}
.grow {
  flex: 1;
}
.codebox {
  height: 45%;
  min-height: 135px;
  max-height: 75%;
  resize: vertical;
  overflow: auto;
}
.query-footer {
  padding: 6px 14px;
  color: var(--muted);
  background: var(--bg);
  border-top: 1px solid var(--line);
}
.query-footer span {
  font-size: 12px;
}
.query-result {
  display: flex;
  flex-direction: column;
  min-height: 120px;
  flex: 1;
}
.query-result strong {
  color: var(--ink);
  font-size: 14px;
}
.query-result strong svg {
  color: var(--blue);
}
.query-result .scroll {
  flex: 1;
  overflow: auto;
}
.query-result table {
  width: 100%;
  font:
    13px/1.5 Consolas,
    monospace;
}
.query-result td,
.query-result th {
  border-right: 1px solid var(--line);
  padding: 8px 14px;
  text-align: left;
}
.query-result th {
  position: sticky;
  top: 0;
  background: var(--bg);
}
.query-result td:first-child,
.query-result th:first-child {
  width: 48px;
  color: var(--muted);
}
.query-empty {
  flex: 1;
  display: grid;
  align-content: center;
  justify-items: center;
  gap: 11px;
  color: var(--muted);
  font-size: 13px;
}
.query-empty :deep(svg) {
  width: 34px;
  height: 34px;
  stroke-width: 1.3;
  color: #bfcee3;
}
@media (max-width: 1000px) {
  .schema-backdrop {
    display: block;
    position: absolute;
    inset: 0;
    background: #112d5326;
    z-index: 6;
  }
}
@media (max-width: 600px) {
  .query-tabs .history-label {
    display: none;
  }
  .query-tabs {
    padding-right: 10px;
  }
  .query-files > button {
    width: 34px;
  }
}
@media (max-width: 760px) {
  .query-tools,
  .query-footer {
    gap: 8px;
    padding: 7px;
    flex-wrap: wrap;
  }
  .query-tabs {
    gap: 9px;
  }
  .query-tools kbd,
  .query-tools .grow {
    display: none;
  }
  .workbench {
    height: calc(100dvh - 92px);
  }
  .codebox {
    height: 40%;
  }
}
@media (pointer: coarse) {
  .query-file .close-tab,
  .query-files > button {
    width: var(--control);
    height: var(--control);
  }
  .query-tabs {
    min-height: 52px;
    gap: 4px;
    padding-right: 2px;
  }
  .schema-open {
    padding-left: 0;
  }
}
</style>
