// 仅在授权的测试库运行。创建两个短时只读客户端，核对页面显示的连接 ID。
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { origin, client, labHost } from "../../tests/api.mjs";
import { navigate } from "./navigate.mjs";
import { setTimeout as pause } from "node:timers/promises";
const local = origin === "http://127.0.0.1:18181";
assert(local || origin === `http://${labHost()}:18180`);
assert(process.env.LAB_PASS);
const api = client();
await api.login(process.env.LAB_PASS);
const id = local ? "2" : "3";
const sessions = () => api("/clusters/" + id + "/desk/sessions");
const clients = [];
async function connect() {
  const proc = spawn(
    "mysql",
    [
      `-h${labHost()}`,
      "-P9030",
      "-uroot",
      "-B",
      "-n",
      "-N",
      "starops_workspace",
    ],
    { env: { ...process.env, MYSQL_PWD: process.env.LAB_PASS } },
  );
  clients.push(proc);
  proc.stdin.write("select connection_id();\n");
  const cid = (
    await once(proc.stdout, "data", { signal: AbortSignal.timeout(5000) })
  )[0]
    .toString()
    .trim();
  assert.match(cid, /^\d+$/);
  return cid;
}
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const p = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  p.setDefaultTimeout(12000);
  const errors = [];
  p.on("pageerror", (e) => errors.push(e.message));
  if (!local) {
    await p.goto(origin);
    await p.fill("[autocomplete=username]", "admin");
    await p.fill("[autocomplete=current-password]", process.env.LAB_PASS);
    await p.click("button.primary");
    await p
      .locator('nav button[title="会话管理"]')
      .waitFor({ state: "attached" });
  }
  const idle = await connect(),
    active = await connect();
  clients[1].stdin.write("select sleep(25);\n");
  await pause(250);
  const result = await sessions();
  assert.equal(result.ready, true);
  assert.equal(
    result.items.find((r) => r.connectionId === idle)?.command,
    "Sleep",
  );
  assert.equal(
    result.items.find((r) => r.connectionId === active)?.command,
    "Query",
  );
  assert(
    !result.items.some((r) => r.clientMasked?.includes(labHost())),
  );
  console.log("通过 空闲、执行中、客户端脱敏", result.scope);
  if (local) {
    assert.equal(result.partial, true);
    assert.equal(result.scope, "入口快照");
    assert(result.warnings.some((w) => w.includes("入口快照")));
    console.log("通过 多 FE 地址无法匹配时仍可获取代理入口快照");
  } else {
    // 运行中查询来自轮询，等待本次连接被实际采到后，再核对两张表。
    for (let n = 0; n < 15; n++) {
      const live = await api("/clusters/" + id + "/queries/live?limit=200");
      if (live.items.some((r) => r.connectionId === active)) break;
      await pause(800);
    }
    await navigate(p, "会话管理");
    const row = (cid) =>
      p.locator("table").first().locator("tbody tr").filter({ hasText: cid });
    await row(active).getByText("执行中", { exact: true }).waitFor();
    await row(idle).getByText("空闲", { exact: true }).waitFor();
    await p
      .locator("table")
      .nth(1)
      .getByText(active, { exact: true })
      .waitFor();
    console.log("通过 运行中查询与当前会话的连接 ID 一致");
    if (process.env.SHOTS)
      await p.screenshot({ path: process.env.SHOTS + "/当前会话.png" });
    const search = p.getByLabel("筛选当前结果");
    await search.fill(idle);
    assert.equal(await row(active).count(), 0);
    await search.fill("");
    const refresh = () =>
      p.getByRole("button", { name: "刷新", exact: true }).click();
    await p.route("**/queries/live?*", (r) =>
      r.fulfill({
        status: 503,
        contentType: "application/json",
        body: '{"message":"模拟不可用"}',
      }),
    );
    await refresh();
    await p.getByText("运行中查询读取失败").waitFor();
    assert.equal(await row(idle).count(), 1);
    await p.unroute("**/queries/live?*");
    clients[0].stdin.end();
    await once(clients[0], "exit");
    await refresh();
    await row(idle).waitFor({ state: "detached" });
    assert.equal(await row(active).count(), 1);
    await p.getByText("运行中查询读取失败").waitFor({ state: "detached" });
    await p.setViewportSize({ width: 390, height: 844 });
    assert(await p.evaluate(() => document.body.scrollWidth <= innerWidth));
    assert.deepEqual(errors, []);
    console.log(
      "通过 页面状态、搜索、断开后刷新、查询接口失败隔离、移动端布局",
    );
  }
} finally {
  for (const c of clients) if (c.exitCode === null) c.kill();
  await browser.close();
}
