// 只操作本脚本在测试 FE 新建的客户端。禁止自动重连，逐步核实连接和审计。
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { spawn, execFileSync } from "node:child_process";
import { setTimeout as delay } from "node:timers/promises";
import { navigate } from "./navigate.mjs";
import { client, origin, labHost } from "../../tests/api.mjs";
const lab = origin === "http://127.0.0.1:18181";
assert(lab || origin === `http://${labHost()}:18180`);
const pass = process.env.LAB_PASS;
assert(pass);
const api = client();
await api.login(pass);
const key = lab ? "session_qa" : "test1";
let cluster = (await api("/clusters")).items.find((c) => c.clusterKey === key);
if (!cluster && lab) {
  cluster = await api("/clusters", {
    name: "会话测试",
    clusterKey: key,
    environment: "TEST",
    deployment: "LINUX",
    timezone: "Asia/Shanghai",
    seedAddresses: [`${labHost()}:9030`],
    connection: { username: "root", password: pass, tls: false },
    policy: { opsEnabled: false, minHealthyReplicas: 2 },
  });
  await delay(4500);
}
assert.equal(cluster.id, lab ? "1" : "3");
const base = "/clusters/" + cluster.id + "/desk/sessions";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await browser.newPage({ viewport: { width: 1440, height: 900 } });
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
p.setDefaultTimeout(8500);
const proc = spawn(
  "mysql",
  [
    `-h${labHost()}`,
    "-P9030",
    "-uroot",
    "-N",
    "-n",
    "-B",
    "--skip-reconnect",
    "--force",
    "starops_workspace",
  ],
  { env: { ...process.env, MYSQL_PWD: pass } },
);
let output = "",
  err = "";
proc.stdout.on("data", (buf) => (output += buf.toString()));
proc.stderr.on("data", (buf) => (err += buf.toString()));
const waitUntil = async (fn, ms = 6000) => {
  for (let i = 0; i < ms / 200; i++) {
    if (await fn()) return;
    await delay(200);
  }
  throw Error("未达到预期状态 " + err.slice(-170));
};
const snap = async (name) => {
  await delay(360);
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/" + name + ".png" });
};
try {
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", pass);
  await p.click("button.primary");
  await p
    .locator('nav button[title="会话管理"]')
    .waitFor({ state: "attached" });
  proc.stdin.write("select connection_id();\n");
  await waitUntil(() => output.includes("\n"));
  const id = output.trim();
  assert.match(id, /^[0-9]+$/);
  const session = async () =>
    (await api(base)).items.find((r) => r.connectionId === id);
  const idle = await session();
  assert.equal(idle.command, "Sleep");
  assert(idle.sessionKey);
  const body = {
    fe: idle.fe,
    connectionId: id,
    sessionKey: idle.sessionKey,
    confirmed: true,
  };
  if (lab) {
    const name = "qa" + Date.now(),
      secret = crypto.randomUUID();
    const u = await api("/users", {
      username: name,
      displayName: "会话测试",
      role: "USER",
      enabled: true,
      initialPassword: secret,
    });
    const grant = "/clusters/1/users/" + u.id + "/grant";
    await api(
      grant,
      {
        version: 0,
        actions: ["sql.view", "sql.connect"],
        scopeMode: "ALL",
        values: [],
      },
      "PUT",
    );
    const viewer = client(),
      nextPass = "Qa!" + crypto.randomUUID();
    await viewer.login(secret, name);
    await viewer("/auth/password", {
      oldPassword: secret,
      newPassword: nextPass,
    });
    await viewer.login(nextPass, name);
    assert((await viewer(base)).items.every((r) => !r.sessionKey));
    for (const action of ["disconnect", "stop-query"])
      await viewer(base + "/" + action, body, "POST", 403);
    const prev = await api(grant);
    await api(
      grant,
      {
        version: prev.version,
        actions: ["sql.view", "sql.connect", "sql.disconnect"],
        scopeMode: "ACCOUNT",
        values: ["other_qa"],
      },
      "PUT",
    );
    await viewer.login(nextPass, name);
    assert(!(await viewer(base)).items.some((r) => r.connectionId === id));
    await viewer(base + "/disconnect", body, "POST", 409);
    console.log("通过 只读授权拒绝操作、账号范围隔离");
  }
  await api(base + "/disconnect", { ...body, confirmed: false }, "POST", 400);
  await api(base + "/stop-query", body, "POST", 409);
  proc.stdin.write("select sleep(15);\n");
  await waitUntil(async () => !!(await session())?.activeQuery);
  await api(base + "/disconnect", body, "POST", 409);
  assert.equal((await session()).command, "Query");
  console.log("通过 未确认、空闲停止、旧快照均拦截");
  await navigate(p, "会话管理");
  const row = p
    .locator("table")
    .first()
    .locator("tbody tr")
    .filter({ has: p.getByText(id, { exact: true }) });
  const btn = (name) => row.getByRole("button", { name, exact: true });
  await btn("停止查询").waitFor();
  assert(await btn("停止查询").isEnabled());
  const dialog = p.locator(".el-message-box");
  const choose = (name) =>
    dialog.getByRole("button", { name, exact: true }).click();
  const submit = async (label, url) => {
    assert.equal(proc.exitCode, null);
    await btn(label).click();
    assert((await dialog.innerText()).includes("连接 " + id));
    await snap(label);
    const r = p.waitForResponse(
      (r) =>
        r.url().endsWith(base + "/" + url) && r.request().method() === "POST",
    );
    await choose(label);
    const response = await r,
      data = await response.json();
    assert(response.ok(), JSON.stringify(data));
    return data.requestId;
  };
  await btn("断开连接").click();
  await choose("取消");
  assert.equal((await session()).command, "Query");
  await snap("会话操作");
  const kill = await submit("停止查询", "stop-query");
  await waitUntil(() => /killed manually|cancelled/i.test(err), 19000);
  proc.stdin.write("select connection_id();\n");
  await waitUntil(() => output.trim().split("\n").length >= 2);
  assert.equal(output.trim().split("\n").at(-1), id);
  assert.equal((await session()).command, "Sleep");
  console.log(
    "通过 取消确认未执行，停止查询已中断测试 SQL，原连接可继续使用",
    id,
  );
  const reload = p.waitForResponse(
    (r) => r.url().endsWith(base) && r.request().method() === "GET",
  );
  await p.getByRole("button", { name: "刷新", exact: true }).click();
  await reload;
  await row.getByText("空闲", { exact: true }).waitFor();
  assert(await btn("停止查询").isDisabled());
  const disconnect = await submit("断开连接", "disconnect");
  await waitUntil(async () => !(await session()));
  await row.waitFor({ state: "detached" });
  console.log("通过 断开成功，列表刷新后移除连接");
  const sql = (q) =>
    execFileSync(
      "bash",
      ["build/time196/mysql", lab ? "starops_ui1931" : "starops_lab", "-e", q],
      { encoding: "utf8" },
    ).trim();
  for (const [req, op] of [
    [kill, "postDeskStopQuery"],
    [disconnect, "postDeskDisconnect"],
  ]) {
    assert.match(req, /^[0-9a-f-]{36}$/);
    const audit = sql(
      "select action_code,actor_name,outcome,detail_json->>'$.connectionId',detail_json->>'$.account' from audit_record where request_id='" +
        req +
        "'",
    );
    assert.equal(audit, [op, "admin", "OK", id, "root"].join("\t"));
  }
  assert.deepEqual(errors, []);
  console.log("通过 两次实际操作均记录操作人、目标账号、连接 ID 和成功结果");
} finally {
  proc.kill();
  await browser.close();
}
