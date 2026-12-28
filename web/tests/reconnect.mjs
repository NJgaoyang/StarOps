import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { call, origin, client, pass } from "../../tests/api.mjs";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
assert.equal(origin, "http://127.0.0.1:18181");
const db = (s) =>
  execFileSync(
    "mysql",
    ["-h127.0.0.1", "-P13384", "-uroot", "-N", "starops_fixture", "-e", s],
    { encoding: "utf8" },
  ).trim();
const api = (p, ...args) => call("/clusters/1/" + p, ...args);
await call.login("123456");
assert.equal((await api("nav")).cluster.environment, "MOCK");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const page = await browser.newPage({ viewport: { width: 1500, height: 980 } });
page.setDefaultTimeout(6500);
const el = (s) => page.locator(s),
  wait = (s) => el(s).first().waitFor(),
  click = (s) => el(s).first().click();
async function login(u, p) {
  await page.fill("input[autocomplete=username]", u);
  await page.fill("input[autocomplete=current-password]", p);
  await click(".primary");
  await wait(".workspace nav button,nav button");
}
let uid, t;
try {
  await page.goto(origin);
  await login("admin", "123456");
  await wait(".kpi");
  await navigate(page, "性能监控");
  await page.selectOption("select[aria-label=时间范围]", "custom");
  await click(".el-date-editor input");
  await wait(".el-date-table");
  assert.equal(await el(".el-date-table").count(), 2);
  assert.match(await el(".el-date-table th").first().innerText(), /一/);
  await page.keyboard.press("Escape");
  await page.selectOption("select[aria-label=时间范围]", "3600");
  console.log("PASS T44 two calendars, Monday start");
  const user = {
    username: "viewer" + Date.now(),
    displayName: "仅节点",
    role: "USER",
    enabled: true,
  };
  uid = (await call("/users", user)).id;
  await api(
    "users/" + uid + "/grant",
    { actions: ["node.view"], scopeMode: "NONE", values: [], version: 0 },
    "PUT",
  );
  execFileSync(
    "java",
    ["-jar", "build/v5/mock.jar", "password", user.username],
    {
      input: pass("") + "\n",
      env: {
        ...process.env,
        STAROPS_MODE: "MOCK",
        STAROPS_MYSQL_URL:
          "jdbc:mysql://127.0.0.1:13384/starops_fixture?connectionTimeZone=Asia/Shanghai&allowPublicKeyRetrieval=true&sslMode=DISABLED",
      },
    },
  );
  const low = client();
  await low.login(pass(""), user.username);
  await low("/auth/password", { oldPassword: pass(""), newPassword: pass(2) });
  await page.locator(".account-trigger").click();
  await click('[title="退出登录"]');
  await login(user.username, pass(2));
  await wait(".workspace tbody tr");
  assert.deepEqual(
    await el("nav button").evaluateAll((ns) => ns.map((n) => n.title)),
    ["节点管理"],
  );
  assert.equal(await el(".kpi").count(), 0);
  await page.locator(".account-trigger").click();
  await click('[title="退出登录"]');
  await login("admin", "123456");
  await wait(".kpi");
  console.log(
    "PASS T38 admin -> node-only -> admin, one browser, navigation and data reset",
  );
  const p = await api("preflights", {
    action: "ROLLING_RESTART",
    scope: "CLUSTER",
    reason: "断线验证",
    graceful: true,
    drainTimeoutSec: 60,
    notify: true,
  });
  assert.equal(p.verdict, "PASS");
  t = await api("tasks", {
    preflightId: p.preflightId,
    planHash: p.planHash,
    acknowledged: [],
  });
  const id = t.id;
  let first = true,
    history = [],
    streams = [];
  page.on("request", (req) => {
    if (req.url().includes("/" + id + "/history"))
      history.push(new URL(req.url()).searchParams);
  });
  await page.route("**/tasks/" + id + "/events**", (route) => {
    streams.push(new URL(route.request().url()).searchParams.get("after"));
    if (!first) return route.continue();
    first = false;
    db(
      "begin;select last_event_no into @n from op_task where id=" +
        id +
        " for update;insert into op_event with recursive nums as (select 1 i union all select i+1 from nums where i<401) select 1," +
        id +
        ",@n+i,null,'INFO','NOTE','backfill',now() from nums;update op_task set last_event_no=last_event_no+401 where id=" +
        id +
        ";commit",
    );
    return route.abort("connectionreset");
  });
  await navigate(page, "运维任务");
  await click(".workspace tbody tr .actions button");
  await page.waitForFunction(
    () => document.querySelectorAll(".console div").length > 401,
  );
  await page.waitForTimeout(500);
  const seq = await el(".console div").evaluateAll((ns) =>
    ns.map((n) => parseInt(n.innerText)),
  );
  assert(seq.every((v, i) => v === i + 1));
  assert(
    history.length >= 4 &&
      history[1].get("after") === streams[0] &&
      history[2].has("cursor") &&
      history[3].has("cursor"),
  );
  assert(+streams[1] >= 401);
  console.log(
    "PASS T35 T67 SSE connection reset, 401 intervening events, paged recovery, ordered unique events",
    seq.length,
    "streams",
    streams,
  );
  await page.keyboard.press("Escape");
  db("delete from op_event where task_id=" + id + " and event_no=3");
  await click(".workspace tbody tr .actions button");
  await wait(".dialog .note.warn");
  assert.match(
    await el(".dialog .note.warn").first().innerText(),
    /过期或不连续/,
  );
  console.log("PASS T67 gap warning after event removed");
} finally {
  await browser.close();
  if (uid) await call("/users/" + uid, null, "DELETE");
  if (t) {
    const url = "tasks/" + t.id,
      task = await api(url);
    if (task.allowedControls.includes("CANCEL_REMAINING"))
      await api(url + "/control", {
        action: "CANCEL_REMAINING",
        version: task.version,
        reason: "结束测试",
      });
  }
}
