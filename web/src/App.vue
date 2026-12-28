<script setup lang="ts">
import Fleet from "./Fleet.vue";
import LoginBackdrop from "./LoginBackdrop.vue";
import {
  ref,
  computed,
  watchEffect,
  watch,
  reactive,
  nextTick,
  onMounted,
  onUnmounted,
  provide,
} from "vue";
import {
  X,
  LayoutDashboard,
  Server,
  ChartSpline,
  Database,
  SquareTerminal,
  Timer,
  Layers,
  ClipboardList,
  Bell,
  ShieldCheck,
  FileClock,
  Users,
  Menu,
  PanelLeftClose,
  PanelLeftOpen,
  RefreshCw,
  UserRound,
  LockKeyhole,
  Eye,
  EyeOff,
  Pause,
  Play,
  LogOut,
  ChevronDown,
  Plus,
  ChevronRight,
  Boxes,
  Activity,
  KeyRound,
  Download,
  ChevronLeft,
} from "lucide-vue-next";
import { ElMessage, ElDatePicker, ElConfigProvider } from "element-plus";
import zh from "element-plus/es/locale/lang/zh-cn";
import dayjs from "dayjs";
import "dayjs/locale/zh-cn";
import {
  session,
  api,
  can,
  admin,
  clear,
  clean,
  cid,
  query,
  ok,
  num,
  date,
  label,
  tone,
  confirm,
  keys,
} from "./api";
import ConfigDialog from "./ConfigDialog.vue";
import Overview from "./Overview.vue";
import Data from "./Data.vue";
import AccountDialog from "./AccountDialog.vue";
import ClusterDialog from "./ClusterDialog.vue";
import Actions from "./Actions.vue";
import Config from "./Config.vue";
dayjs.locale("zh-cn");
import Workspace from "./Workspace.vue";
import {
  Monitor,
  PanelsTopLeft,
  Cable,
  History,
  Braces,
  SlidersHorizontal,
  ScrollText,
  Stethoscope,
  Radio,
  Send,
  Info,
  Waypoints,
  Shield,
  ListChecks,
  Workflow,
} from "lucide-vue-next";
const menu: any[] = [
  ["overview", "集群总览", LayoutDashboard, "overview", "集群监控"],
  ["nodes", "节点管理", Server, "node"],
  ["hosts", "主机监控", Monitor, "node"],
  ["performance", "性能监控", ChartSpline, "performance"],
  ["boards", "自定义看板", PanelsTopLeft, "performance"],
  ["storage", "存储分析", Database, "storage"],
  ["sessions", "会话管理", Cable, "sql", "查询与负载", "sql.connect"],
  ["sql", "SQL 分析", SquareTerminal, "sql"],
  ["slow", "慢 SQL", Timer, "sql"],
  ["groups", "资源组管理", Layers, "sql", "", "sql.groups"],
  ["mvs", "物化视图", Boxes, "mv"],
  ["editor", "SQL 编辑器", Braces, "sql", "数据开发", "sql.editor"],
  ["history", "查询历史", History, "sql", "", "sql.editor"],
  ["tasks", "运维任务", ClipboardList, "task", "集群运维"],
  ["changes", "变更执行", Workflow, "task", "", "ADMIN"],
  ["parameters", "参数管理", SlidersHorizontal, "node", "", "node.config"],
  ["logs", "日志中心", ScrollText, "node", "", "node.logs"],
  ["inspection", "健康巡检", ShieldCheck, "inspection"],
  ["diagnostic", "诊断中心", Stethoscope, "inspection"],
  ["alerts", "告警中心", Bell, "alert", "监控告警"],
  ["rules", "告警策略", Shield, "alert", "", "alert.rule"],
  ["channels", "钉钉机器人", Radio, "alert", "", "alert.ding"],
  ["deliveries", "通知记录", Send, "alert", "", "alert.ding"],
  ["settings", "集群管理", Waypoints, "settings", "系统管理"],
  ["users", "用户与权限", Users, "users", "", "ADMIN"],
  ["audit", "操作审计", FileClock, "audit"],
];
let heading = "";
for (const m of menu) {
  heading = m[4] || heading;
  m[4] = heading;
}

const allowed = computed(() =>
  menu.filter((m) =>
    m[0] === "settings" && admin()
      ? true
      : m[5] === "ADMIN"
        ? admin()
        : cid.value &&
          (can(m[5] || m[3] + ".view") ||
            (m[0] === "logs" && can("sql.editor"))),
  ),
);
const extraPages =
  "changes hosts boards sessions groups editor history parameters logs diagnostic rules channels deliveries".split(
    " ",
  );
const ready = ref(false),
  busy = ref(false),
  error = ref(""),
  collapsed = ref(false),
  menuOpen = ref(false),
  show = ref(false),
  backdropPaused = ref(false),
  user = ref(""),
  password = ref(""),
  next = ref(""),
  page = ref("overview"),
  nav = ref<any>({}),
  clusters = ref<any[]>([]),
  data = ref<any>({}),
  summary = ref<any>({}),
  drawer = ref(""),
  row = ref<any>({}),
  draft = ref<any>({}),
  dirty = ref(false);
const selected = ref<string[]>([]),
  range = ref("3600"),
  custom = ref<any>(),
  interval = ref(30),
  tab = ref("HISTORY"),
  filters = ref<any>({}),
  pending = ref(false),
  cursor = ref(""),
  prev = ref<string[]>([]),
  windowTime = ref<any>({}),
  alertOnly = ref(false);
let epoch = 0,
  timer: any,
  clockDelta = 0,
  lastPoll = 0;
const entry = computed(() => allowed.value.find((m) => m[0] === page.value));
const title = computed(() => entry.value?.[1]);
watchEffect(() => {
  document.title =
    session.value && !session.value.user.mustChange && title.value
      ? title.value + " · StarOps"
      : "StarOps · StarRocks 集群运维平台";
});
const current = computed(() => clusters.value.find((c) => c.id === cid.value));
const domain = computed(() => entry.value?.[3]);
const timed = computed(() =>
  [
    "performance",
    "overview",
    "sql",
    "slow",
    "audit",
    "diagnostic",
    "logs",
    "rules",
  ].includes(page.value),
);
import { windowCN } from "./time.mjs";
function timeWindow() {
  const bounds = windowCN(range.value, Date.now() + clockDelta, custom.value);
  if (page.value !== "performance") return bounds;
  const span = Date.parse(bounds.to) - Date.parse(bounds.from);
  if (filters.value.stepSec * 600000 < span) delete filters.value.stepSec;
  return { ...bounds, stepSec: filters.value.stepSec };
}
async function login() {
  busy.value = true;
  error.value = "";
  try {
    if (session.value?.user.mustChange || drawer.value === "password") {
      await api("/auth/password", {
        oldPassword: password.value,
        newPassword: next.value,
      });
      logout(false);
      ok("密码已更新，请重新登录");
      return;
    }
    await api("/auth/csrf");
    await enter(
      await api("/auth/login", {
        username: user.value,
        password: password.value,
      }),
    );
  } catch (e: any) {
    error.value = e.message;
  } finally {
    password.value = "";
    show.value = false;
    next.value = "";
    busy.value = false;
  }
}
async function logout(remote = true) {
  if (remote) await api("/auth/logout", {});
  clear();
  reset();
  epoch++;
  session.value = undefined;
  nav.value = {};

  cid.value = "";
  clusters.value = [];
  data.value = {};
  summary.value = {};
  dirty.value = false;
  close();
  location.hash = "/login";
}
async function allClusters() {
  let cursor = "",
    items: any[] = [];
  do {
    const data = await api("/clusters" + query({ limit: 200, cursor }));
    items.push(...data.items);
    cursor = data.cursor;
  } while (cursor);
  return { items };
}
async function enter(me: any) {
  session.value = me;
  menuOpen.value = false;
  collapsed.value = localStorage.getItem("nav.collapsed." + me.user.id) === "1";
  clockDelta = Date.parse(me.serverTime) - Date.now();
  if (me.user.mustChange) return;
  clusters.value = (await allClusters()).items;
  const parts = location.hash.slice(2).split("/");
  cid.value =
    clusters.value.find((c) => c.id === parts[1])?.id ??
    clusters.value[0]?.id ??
    "";
  await go(
    parts[0] === "users"
      ? "users"
      : parts[3] === "slow"
        ? "slow"
        : parts[2] ||
          (!cid.value && admin()
            ? "settings"
            : localStorage.getItem("home." + me.user.id) || "overview"),
  );
  if (parts[2] === "tasks" && /^\d+$/.test(parts[3]) && can("task.view"))
    open("tasks", await api("tasks/" + parts[3]));
}
let returnHash = "";
function open(type: string, item: any = {}, extra: any = {}) {
  if (type === "tasks" && drawer.value !== "tasks") {
    returnHash = location.hash;
    history.replaceState(null, "", "#/c/" + cid.value + "/tasks/" + item.id);
  }
  row.value = item;
  draft.value = extra;
  drawer.value = type;
}
function close() {
  if (drawer.value === "tasks" && returnHash) {
    history.replaceState(null, "", returnHash);
    returnHash = "";
  }
  drawer.value = "";
  row.value = {};
  draft.value = {};
  password.value = "";
  next.value = "";
}
function reset(nextTab = page.value === "slow" ? "SLOW" : "HISTORY") {
  tab.value = nextTab;
  filters.value = ["sql", "slow"].includes(page.value)
    ? { sqlScope: "DML" }
    : {};
  if (nextTab === "SLOW")
    Object.assign(filters.value, { slowThresholdMs: 5000, outcome: "SUCCESS" });
  prev.value = [];
  cursor.value = "";
  selected.value = [];
}
async function go(target: string, cluster = cid.value, extra: any = {}) {
  if (target === "onboard") target = "settings";
  if (dirty.value && !(await confirm("尚有未保存的修改，确认离开？"))) return;
  dirty.value = false;
  clear();
  close();
  epoch++;
  cid.value = cluster;
  if (menuOpen.value) {
    menuOpen.value = false;
    nextTick(() => workspace.value?.focus({ preventScroll: true }));
  }
  window.scrollTo(0, 0);
  page.value = allowed.value.some((a) => a[0] === target)
    ? target
    : allowed.value[0]?.[0] || "";
  nextTick(() =>
    sidebar.value
      ?.querySelector('[aria-current="page"]')
      ?.scrollIntoView({ block: "nearest" }),
  );
  nav.value = {};
  data.value = {};
  summary.value = {};
  reset();
  if (extra.live) {
    tab.value = "LIVE";
    extra = { ...extra };
    delete extra.live;
  }
  if (target === "settings" && extra.section) tab.value = extra.section;
  else Object.assign(filters.value, extra);
  history.replaceState(
    null,
    "",
    page.value === "users"
      ? "#/users"
      : "#/c/" +
          cid.value +
          "/" +
          (page.value === "slow" ? "sql/slow" : page.value),
  );
  await load();
}
function params() {
  return clean({
    ...filters.value,
    ...(timed.value ? windowTime.value : {}),
    ...(["sql", "slow"].includes(page.value)
      ? {
          view: tab.value === "LIVE" ? undefined : tab.value,
        }
      : {}),
    ...(page.value === "performance"
      ? {
          metrics:
            keys.join(",") +
            ",write_Bps,write_qps,successful_batches,online_pct,topology_down,latency_p50_ms,latency_p90_ms,latency_p99_ms",
        }
      : {}),
  });
}
async function load(fresh = false, keepWindow = false) {
  if (!session.value || session.value.user.mustChange) return;
  const serial = ++epoch;
  pending.value = true;
  error.value = "";
  lastPoll = Date.now();
  if (fresh) {
    cursor.value = "";
    prev.value = [];
    selected.value = [];
  }
  try {
    if (!keepWindow && !prev.value.length) windowTime.value = timeWindow();
    const path = page.value,
      par = params(),
      q = query({ ...par, limit: 20, cursor: cursor.value });
    let url =
      (
        {
          performance: "metrics",
          users: "/users",
          inspection: "inspections",
          slow: "queries",
          sql: tab.value === "LIVE" ? "queries/live" : "queries",
        } as any
      )[path] || path;
    const [n, a, side, registry] = await Promise.all([
      cid.value
        ? api(
            "nav",
            undefined,
            "GET",
            ["users", "settings"].includes(path),
          ).catch((e) => {
            if (!["users", "settings"].includes(path)) throw e;
            return {};
          })
        : {},
      extraPages.includes(path)
        ? { items: [], serial }
        : path && (cid.value || path === "users")
          ? api(url + q)
          : { items: [] },
      path === "inspection"
        ? api("inspections?manual=true&limit=1")
        : path === "nodes"
          ? api("nodes/summary")
          : path === "storage"
            ? api("storage/summary")
            : path === "settings" && cid.value
              ? api("collectors")
              : {},
      path === "settings" && admin() ? allClusters() : undefined,
    ]);
    if (serial !== epoch) return;
    const s = ["slow", "sql"].includes(path)
      ? await api(
          "queries/summary" +
            query({
              ...par,
              view: undefined,
              snapshot: (a as any).snapshot,
              slowThresholdMs: filters.value.slowThresholdMs || 5000,
            }),
        )
      : side;
    if (serial !== epoch) return;
    nav.value = n;
    if (registry) clusters.value = registry.items;
    data.value = a;
    summary.value = s;
  } catch (e: any) {
    if (serial === epoch && e.name !== "AbortError") error.value = e.message;
  } finally {
    if (serial === epoch) pending.value = false;
  }
}
function paginate(forward: boolean) {
  if (forward) {
    prev.value.push(cursor.value);
    cursor.value = data.value.cursor;
  } else cursor.value = prev.value.pop() || "";
  selected.value = [];
  load(false, true);
}
const nodeSelection = ref<{ nodeId: string; metrics: string } | null>(null);
async function download() {
  let filters: any = params();
  if (page.value === "performance" && nodeSelection.value)
    Object.assign(filters, nodeSelection.value);
  if (
    ["nodes", "storage", "sql", "slow", "audit"].includes(page.value) &&
    data.value.snapshot
  )
    filters.snapshot = data.value.snapshot;
  if (page.value === "inspection")
    filters.inspectionId = data.value.items?.[0]?.id;
  if (filters.metrics) filters.metrics = filters.metrics.split(",");
  if (tab.value === "LIVE") filters.view = tab.value;
  await api("exports", {
    domain: domain.value.toUpperCase(),
    filters: clean(filters),
  });
}
async function refreshClusters(id: string, removed = false) {
  session.value = await api("/me");
  clusters.value = (await allClusters()).items;
  if (removed)
    await go(
      "settings",
      clusters.value.find((c) => c.id === id)?.id ??
        clusters.value[0]?.id ??
        "",
    );
  else await go("settings", id, { section: "sources" });
}
function exit(e: BeforeUnloadEvent) {
  if (dirty.value) e.preventDefault();
}
const alertLive = ref(false);
watch(
  () =>
    session.value &&
    !session.value.user.mustChange &&
    cid.value &&
    can("alert.view")
      ? cid.value
      : "",
  (cluster, _, cleanup) => {
    alertLive.value = false;
    if (!cluster) return;
    const stream = new EventSource(
      "/api/v1/clusters/" + cluster + "/alerts/stream",
    );
    let refresh: number | undefined,
      connected = false,
      closed = false;
    function sync() {
      clearTimeout(refresh);
      refresh = window.setTimeout(async () => {
        if (closed || cluster !== cid.value) return;
        if (
          ["alerts", "overview"].includes(page.value) &&
          !prev.value.length &&
          !drawer.value &&
          !document.querySelector(".shade .dialog") &&
          !dirty.value
        ) {
          await load();
        } else {
          const n = await api("nav", undefined, "GET", true).catch(() => null);
          if (n && !closed) nav.value = n;
        }
      }, 120);
    }
    stream.addEventListener("ready", () => {
      alertLive.value = true;
      if (connected) sync();
      connected = true;
    });
    stream.addEventListener("revoked", () => {
      alertLive.value = false;
      stream.close();
    });
    stream.onerror = () => {
      alertLive.value = false;
    };
    stream.onmessage = (event) => {
      if (closed || cid.value !== cluster) return;
      const item = JSON.parse(event.data);
      if (item.message)
        ElMessage({
          message: item.message,
          type:
            item.severity === "RECOVERY"
              ? "success"
              : item.severity === "CRITICAL"
                ? "error"
                : "warning",
          duration: 6500,
          showClose: true,
        });
      sync();
    };
    cleanup(() => {
      closed = true;
      clearTimeout(refresh);
      stream.close();
    });
  },
  { immediate: true },
);
const narrow = window.matchMedia("(max-width: 900px)");
const mobile = ref(narrow.matches);
const menuButton = ref<HTMLButtonElement>();
const profileButton = ref<HTMLButtonElement>();
const profileActions = ref<HTMLElement>();
function accountAction(action: "password" | "logout") {
  profileActions.value?.hidePopover();
  profileButton.value?.focus();
  if (action === "password") open("password");
  else logout();
}
const sidebar = ref<HTMLElement>();
const workspace = ref<HTMLElement>();
function cycleNavigation(event: KeyboardEvent) {
  if (!menuOpen.value || !sidebar.value) return;
  const buttons = sidebar.value.querySelectorAll("button");
  const first = buttons[0],
    last = buttons[buttons.length - 1];
  if (event.target === (event.shiftKey ? first : last)) {
    event.preventDefault();
    (event.shiftKey ? last : first).focus();
  }
}
function resetNavigation() {
  mobile.value = narrow.matches;
  menuOpen.value = false;
}
function toggleSidebar() {
  collapsed.value = !collapsed.value;
  localStorage.setItem(
    "nav.collapsed." + session.value.user.id,
    collapsed.value ? "1" : "0",
  );
}
async function toggleNavigation() {
  menuOpen.value = !menuOpen.value;
  await nextTick();
  if (menuOpen.value)
    (
      sidebar.value?.querySelector<HTMLElement>('[aria-current="page"]') ??
      sidebar.value?.querySelector("button")
    )?.focus();
  else menuButton.value?.focus();
}
const compactScreen = window.matchMedia("(max-width: 700px)");
const singleCalendar = ref(compactScreen.matches);
const resizeCalendar = () => {
  singleCalendar.value = compactScreen.matches;
};
onMounted(async () => {
  narrow.addEventListener("change", resetNavigation);
  compactScreen.addEventListener("change", resizeCalendar);
  try {
    await enter(await api("/me", undefined, "GET", true));
  } catch {
  } finally {
    ready.value = true;
  }
  timer = setInterval(() => {
    if (
      !document.hidden &&
      interval.value &&
      !drawer.value &&
      !document.querySelector(".shade .dialog") &&
      !dirty.value &&
      !pending.value &&
      !prev.value.length &&
      Date.now() - lastPoll >=
        (nav.value.cluster?.status === "CONNECTING"
          ? 1500
          : interval.value * 1000)
    )
      load();
  }, 1000);
  window.addEventListener("beforeunload", exit);
});
onUnmounted(() => {
  narrow.removeEventListener("change", resetNavigation);
  compactScreen.removeEventListener("change", resizeCalendar);
  clearInterval(timer);
  window.removeEventListener("beforeunload", exit);
});
provide("app", {
  alertLive,
  nodeSelection,
  page,
  nav,
  clusters,
  current,
  filters,
  tab,
  data,
  summary,
  load,
  go,
  open,
  close,
  drawer,
  row,
  draft,
  dirty,
  selected,
  windowTime,
  cursor,
  prev,
  range,
  custom,
  refreshClusters,
  reset,
});
</script>

<template>
  <ElConfigProvider :locale="zh">
    <div v-if="!ready" class="empty">正在连接 StarOps…</div>
    <main class="login" v-else-if="!session || session.user.mustChange">
      <LoginBackdrop :class="{ paused: backdropPaused }" />
      <img class="login-cluster" src="./database-cluster.svg" alt="" />
      <form
        class="loginbox"
        @submit.prevent="login"
        aria-labelledby="login-title"
      >
        <h1 id="login-title">
          <img src="./mark.svg" alt="" width="46" height="46" />
          StarOps
        </h1>
        <p class="login-subtitle">
          {{ session ? "首次登录，请设置新密码" : "StarRocks 集群运维平台" }}
        </p>
        <label v-if="!session"
          >账号
          <div class="input">
            <UserRound /><input
              v-model.trim="user"
              autocomplete="username"
              placeholder="请输入账号"
              required
            /></div
        ></label>
        <label
          >{{ session ? "当前密码" : "密码" }}
          <div class="input">
            <LockKeyhole /><input
              autocomplete="current-password"
              v-model="password"
              :type="show ? 'text' : 'password'"
              placeholder="请输入密码"
              required
            /><button
              type="button"
              :aria-label="show ? '隐藏密码' : '显示密码'"
              @click="show = !show"
            >
              <EyeOff v-if="show" /><Eye v-else />
            </button></div
        ></label>
        <label v-if="session"
          >新密码
          <div class="input">
            <KeyRound /><input
              type="password"
              autocomplete="new-password"
              v-model="next"
              minlength="12"
              placeholder="至少 12 位"
              required
            /></div
        ></label>
        <p v-if="error" class="red" role="alert">{{ error }}</p>
        <button class="primary" :disabled="busy">
          {{ busy ? "验证中…" : session ? "确认修改" : "登录" }}
        </button>
        <button v-if="session" type="button" @click="logout()" class="link">
          退出
        </button>
      </form>
      <footer class="login-footer">
        <small>StarOps v1.9.31</small>
        <button
          type="button"
          :aria-label="backdropPaused ? '播放背景动画' : '暂停背景动画'"
          :title="backdropPaused ? '播放背景动画' : '暂停背景动画'"
          @click="backdropPaused = !backdropPaused"
        >
          <Play v-if="backdropPaused" /><Pause v-else />
        </button>
      </footer>
    </main>
    <div v-else :class="['shell', { collapsed, 'menu-open': menuOpen }]">
      <a
        class="skip-link"
        :inert="menuOpen"
        href="#workspace"
        @click.prevent="workspace?.focus()"
        >跳至主要内容</a
      >
      <div class="cover" @click="toggleNavigation"></div>
      <aside
        id="navigation"
        ref="sidebar"
        aria-label="功能导航"
        :role="mobile ? 'dialog' : undefined"
        :aria-modal="menuOpen || undefined"
        @keydown.esc="menuOpen && toggleNavigation()"
        @keydown.tab="cycleNavigation"
      >
        <button
          v-if="mobile"
          class="nav-close"
          aria-label="关闭菜单"
          @click="toggleNavigation"
        >
          <X />
        </button>
        <div class="brand">
          <img src="./mark.svg" alt="" width="36" height="36" /><span
            >StarOps</span
          >
        </div>
        <nav aria-label="主菜单">
          <template v-for="(m, i) in allowed" :key="m[0]">
            <p v-if="m[4] !== allowed[i - 1]?.[4]">{{ m[4] }}</p>
            <button
              :data-section="m[4]"
              :class="{ selected: m[0] === page }"
              :aria-current="m[0] === page ? 'page' : undefined"
              @click="go(m[0])"
              :title="m[1]"
              :aria-label="m[1]"
            >
              <component :is="m[2]" /><span>{{ m[1] }}</span
              ><b v-if="m[0] === 'alerts' && nav.pendingAlerts">{{
                nav.pendingAlerts
              }}</b>
            </button></template
          >
        </nav>
      </aside>
      <main :inert="menuOpen">
        <header class="appbar">
          <div v-if="!mobile" class="row sidebar-toggle">
            <button
              :aria-label="collapsed ? '展开菜单' : '收起菜单'"
              aria-controls="navigation"
              :aria-expanded="!collapsed"
              :title="collapsed ? '展开菜单' : '收起菜单'"
              @click="toggleSidebar"
            >
              <PanelLeftOpen v-if="collapsed" /><PanelLeftClose v-else />
            </button>
          </div>
          <div class="row environment">
            <button
              v-if="mobile"
              ref="menuButton"
              aria-label="菜单"
              aria-controls="navigation"
              :aria-expanded="menuOpen"
              @click="toggleNavigation"
            >
              <Menu /></button
            ><Boxes v-if="clusters.length" class="blue" /><select
              v-if="clusters.length"
              class="cluster"
              aria-label="切换集群"
              :value="cid"
              @change="go(page, ($event.target as HTMLSelectElement).value)"
            >
              <option v-for="c of clusters" :value="c.id">
                {{ c.name }}
              </option></select
            ><span
              v-if="current"
              :class="[
                'badge',
                'desktop',
                current.environment === 'PROD' ? 'production' : 'blue',
              ]"
              >{{ label(current.environment) }}</span
            >
            <span
              v-if="nav.cluster"
              role="status"
              :title="label(nav.cluster.status)"
              :aria-label="label(nav.cluster.status)"
              :class="
                nav.cluster.status === 'ONLINE'
                  ? 'health-dot'
                  : ['badge', tone(nav.cluster.status)]
              "
            >
              {{
                nav.cluster.status === "ONLINE" ? "" : label(nav.cluster.status)
              }}
            </span>
          </div>
          <div class="row profile-tools">
            <small v-if="nav.cluster" class="desktop">{{
              nav.lastSuccessAt
                ? "采集于 " + date(nav.lastSuccessAt).slice(-8)
                : "暂无采集记录"
            }}</small>
            <button
              v-if="can('alert.view') && cid"
              class="bell"
              :title="
                alertLive
                  ? '待确认告警 · 实时接收中'
                  : '待确认告警 · 实时连接未就绪'
              "
              aria-label="待确认告警"
              @click="go('alerts', cid, { state: 'OPEN' })"
            >
              <Bell /><b v-if="nav.pendingAlerts"></b></button
            ><i></i>
            <button
              ref="profileButton"
              class="account-trigger"
              popovertarget="profile-actions"
              title="账户菜单"
              :aria-label="session.user.displayName + '，账户菜单'"
            >
              <span
                class="avatar"
                aria-hidden="true"
                :data-initial="session.user.displayName[0]"
              ></span>
              <span class="desktop">{{ session.user.displayName }}</span>
              <ChevronDown aria-hidden="true" />
            </button>
            <div
              id="profile-actions"
              popover="auto"
              ref="profileActions"
              role="group"
              aria-label="账户操作"
            >
              <button @click="accountAction('password')" title="修改密码">
                <KeyRound />修改密码
              </button>
              <button @click="accountAction('logout')" title="退出登录">
                <LogOut />退出登录
              </button>
            </div>
          </div>
        </header>
        <article
          class="workspace"
          :data-page="page"
          ref="workspace"
          id="workspace"
          tabindex="-1"
          :aria-busy="pending"
          :aria-label="title"
          :class="{ editing: page === 'editor' }"
        >
          <div class="page-head" :class="{ 'sr-only': page === 'editor' }">
            <div class="row page-title">
              <h1>{{ title || "暂无访问权限" }}</h1>
              <span
                v-if="page === 'overview' && nav.cluster"
                :class="['badge', tone(nav.cluster.status)]"
                >{{
                  nav.cluster.status === "ONLINE"
                    ? "运行中"
                    : label(nav.cluster.status)
                }}</span
              >
            </div>
            <div class="row toolbar">
              <div id="page-filters"></div>
              <template
                v-if="!['changes', 'editor'].includes(page) && tab !== 'ENGINE'"
              >
                <template v-if="timed"
                  ><select
                    aria-label="时间范围"
                    v-model="range"
                    @change="range !== 'custom' && load(true)"
                  >
                    <option
                      v-for="s in [
                        ['900', '最近 15 分钟'],
                        ['3600', '最近 1 小时'],
                        ['21600', '最近 6 小时'],
                        ['86400', '最近 24 小时'],
                        ['604800', '最近 7 天'],
                        ['2592000', '最近 30 天'],
                        ['today', '今天'],
                        ['yesterday', '昨天'],
                        ['custom', '自定义'],
                      ]"
                      :value="s[0]"
                    >
                      {{ s[1] }}
                    </option>
                  </select>
                  <ElDatePicker
                    v-if="range === 'custom'"
                    v-model="custom"
                    type="datetimerange"
                    :single-panel="singleCalendar"
                    popper-class="range-window"
                    value-format="YYYY-MM-DDTHH:mm:ss"
                    range-separator="至"
                    start-placeholder="开始时间"
                    end-placeholder="结束时间"
                    :clearable="false"
                    @change="load(true)"
                /></template>
                <div class="refresh-group">
                  <button
                    class="btn"
                    title="刷新"
                    aria-label="刷新"
                    @click="load(true)"
                  >
                    <RefreshCw :class="{ spin: pending }" />
                  </button>
                  <select aria-label="自动刷新" v-model.number="interval">
                    <option :value="0">手动刷新</option>
                    <option v-for="t of [15, 30, 60]" :value="t">
                      {{ t }} 秒刷新
                    </option>
                  </select>
                </div>
                <button
                  class="primary export-btn"
                  v-if="
                    cid &&
                    [
                      'overview',
                      'nodes',
                      'performance',
                      'storage',
                      'sql',
                      'slow',
                      'inspection',
                      'audit',
                    ].includes(page) &&
                    can(domain + '.export')
                  "
                  @click="download"
                >
                  <Download />导出
                </button>
              </template>
            </div>
          </div>
          <p class="note" v-if="nav.cluster?.environment === 'MOCK'">
            合成数据 · 操作仅在隔离模拟库执行
          </p>
          <p
            class="note warn"
            v-if="
              nav.partial &&
              !['PENDING_APPROVAL', 'PENDING_MONITOR', 'CONNECTING'].includes(
                nav.cluster?.status,
              )
            "
          >
            集群未完全在线，数据可能延迟。
          </p>
          <div v-if="error" class="note warn">
            {{ error }} <button class="link" @click="load(true)">重试</button>
          </div>
          <div v-if="!page" class="empty">请联系管理员分配集群和模块权限。</div>
          <Fleet v-else-if="page === 'changes' && admin()" :key="cid" />
          <div
            v-else-if="
              admin() &&
              !clusters.length &&
              !['settings', 'users'].includes(page)
            "
            class="panel empty"
          >
            <Database />尚未接入集群<button
              class="primary"
              @click="open('create')"
            >
              接入第一个集群
            </button>
          </div>
          <template
            v-else-if="
              data.items || data.nav || data.cluster || Array.isArray(data)
            "
          >
            <Overview
              v-if="['overview', 'performance', 'storage'].includes(page)"
              :key="page + cid"
            />
            <Config
              v-else-if="['settings', 'users'].includes(page)"
              :key="page + cid"
            />
            <Workspace
              v-else-if="extraPages.includes(page)"
              :key="page + cid"
            />
            <Data v-else :key="page + cid" />
            <div
              v-if="
                (data.total != null &&
                  !['nodes', 'settings', 'overview'].includes(page) &&
                  tab !== 'ENGINE') ||
                (page === 'nodes' && data.items)
              "
              class="pager"
              role="group"
              aria-label="分页"
            >
              共 {{ data.total }} 条
              <button
                class="btn"
                :disabled="!prev.length"
                aria-label="上一页"
                @click="paginate(false)"
              >
                <ChevronLeft /></button
              >{{ prev.length + 1
              }}<button
                class="btn"
                :disabled="!data.cursor"
                aria-label="下一页"
                @click="paginate(true)"
              >
                <ChevronRight />
              </button>
            </div>
          </template>
          <p v-else-if="pending" class="empty">读取中…</p>
        </article>
      </main>
      <ConfigDialog
        v-if="drawer === 'password'"
        title="修改密码"
        :model="[password, next]"
        :busy="busy"
        form-id="password-form"
        submit-label="修改并重新登录"
        @close="close()"
        @submit="login"
      >
        <label
          >当前密码<input
            type="password"
            autocomplete="current-password"
            v-model="password"
            required /></label
        ><label
          >新密码<input
            type="password"
            autocomplete="new-password"
            v-model="next"
            minlength="12"
            required
        /></label>
      </ConfigDialog>
      <AccountDialog
        v-else-if="['person', 'resetUser', 'deleteUser'].includes(drawer)"
        :key="drawer + row.id"
      />
      <ClusterDialog v-else-if="drawer === 'create'" />
      <Actions v-else-if="drawer" :key="drawer + row.id" />
    </div>
  </ElConfigProvider>
</template>
