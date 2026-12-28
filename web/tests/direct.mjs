import { navigate } from "./navigate.mjs";
// Only run against an isolated, disposable management database with the lab FE.
import { client, origin, labHost } from "../../tests/api.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { setTimeout as pause } from "node:timers/promises";
assert.equal(origin, "http://127.0.0.1:18182");
const api = client(),
  seed = `${labHost()}:9030`,
  password = process.env.LAB_PASS;
assert(password);
await api.login("123456");
const run = Date.now(),
  key = "direct_" + run;
const data = {
  clusterKey: key,
  name: "已登记集群" + run,
  environment: "TEST",
  deployment: "LINUX",
  timezone: "Asia/Shanghai",
  seedAddresses: [seed],
  policy: { opsEnabled: false, minHealthyReplicas: 2 },
};
await api(
  "/clusters",
  { ...data, registerOnly: true, metricMode: "PROMETHEUS" },
  "POST",
  400,
);
const registered = await api("/clusters", { ...data, registerOnly: true });
assert(["PENDING_APPROVAL", "PENDING_MONITOR"].includes(registered.status));
const path = "/clusters/" + registered.id;
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await browser.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(9000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
p.on("response", (r) => {
  if (r.status() >= 400) console.log(r.status(), r.url().split("?")[0]);
});
const click = async (name) =>
  p.getByRole("button", { name, exact: true }).first().click();
const shot = async (name) => {
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/" + name + ".png" });
};
const menu = () => navigate(p, "集群管理");
const addr = p.locator('.dialog input[placeholder="host:9030"]');
const be = p.locator('input[aria-label^="BE 指标地址"]');
const fe = p.locator('input[aria-label^="FE 指标地址"]');
const login = async () => {
  assert.equal(await addr.inputValue(), seed);
  assert(
    !/Prometheus|普罗米修斯/i.test(await p.locator(".dialog").innerText()),
  );
  const input = p.locator('[aria-label="数据库密码"]');
  assert.equal(await input.inputValue(), "");
  assert.equal(await input.getAttribute("type"), "password");
  await p.getByLabel("数据库账号", { exact: true }).fill("root");
  await input.fill(password);
  await click("测试连接");
  await p.locator("summary").getByText("检测明细").click();
  await be.waitFor();
  await fe.waitFor();
};
const save = async (name) => {
  await fe.fill(`${labHost()}:8030`);
  await be.fill(`${labHost()}:8040`);
  await click(name);
  await p.locator(".dialog").waitFor({ state: "hidden" });
  await click("采集状态");
  await p.getByRole("button", { name: "一键检测", exact: true }).waitFor();
};
try {
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await menu();
  await p
    .locator("tbody tr")
    .filter({ hasText: key })
    .getByRole("button", { name: "连接数据库" })
    .click();
  await shot("connect");
  await login();
  await save("保存修改");
  let settings = await api(path + "/settings");
  assert(["CONNECTING", "ONLINE"].includes(settings.cluster.status));
  assert.equal(
    await p.getByText("集群未完全在线", { exact: false }).count(),
    0,
  );
  await p
    .locator('[role="status"][aria-label="在线"]')
    .waitFor({ timeout: 15000 });
  assert.equal(settings.cluster.webMonitor, true);
  assert.equal(settings.cluster.metricMode, "DIRECT");
  assert(!JSON.stringify(settings).includes('"password"'));
  assert.deepEqual(settings.cluster.pendingHosts, []);
  console.log("PASS 已登记集群通过账号密码直连，无需名单，保存后不返回密码");
  let nodes = [];
  for (let i = 0; i < 30; i++) {
    nodes = (await api(path + "/nodes")).items;
    if (nodes.length >= 2) break;
    await pause(1000);
  }
  assert(nodes.length >= 2);
  await api(path + "/probe", {});
  for (const [kind, metric] of [
    ["FE", "fe_heap_pct"],
    ["BE", "be_path_pct"],
  ]) {
    const n = nodes.find((n) => n.kind === kind);
    let ok = false;
    for (let i = 0; i < 20 && !ok; i++) {
      const range =
        "from=" +
        new Date(Date.now() - 3600000).toISOString() +
        "&to=" +
        new Date(Date.now() + 1000).toISOString();
      const values = await api(
        path + "/metrics?" + range + "&nodeId=" + n.id + "&metrics=" + metric,
      );
      ok = values[0].points.some((p) => p.value != null);
      if (!ok) await pause(1000);
    }
    assert(ok, metric);
  }
  console.log("PASS 自动发现节点、连接测试、直接采集 FE 和 BE 真实指标");
  const config = {
    ...data,
    version: settings.cluster.version,
    connection: {
      username: "root",
      password,
      tls: false,
      clusterId: "wrong-id",
    },
  };
  await api(path, config, "PUT", 409);
  assert.equal(
    (await api(path + "/settings")).cluster.version,
    settings.cluster.version,
  );
  await api(path + "/probe", {});
  console.log("PASS 身份不符拒绝覆盖、保留原配置");
  await click("集群列表");
  await p
    .locator("tbody tr")
    .filter({ hasText: key })
    .getByRole("button", { name: "编辑", exact: true })
    .click();
  await login();
  assert.equal(await be.inputValue(), `${labHost()}:8040`);
  await shot("mapped");
  await save("保存修改");
  assert.equal(
    (await api(path + "/settings")).cluster.version,
    settings.cluster.version + 1,
  );
  console.log("PASS 更新配置、保留自定义映射");
  await menu();
  await click("接入集群");
  await p.getByLabel("集群名称", { exact: true }).fill("新建直连" + run);
  await p.locator("summary").getByText("高级选项").click();
  await p.getByLabel("集群标识", { exact: true }).fill("new_" + run);
  await addr.fill(seed);
  await login();
  await save("确认接入");
  assert.equal(
    (await api("/clusters?limit=200")).items.find(
      (c) => c.clusterKey === "new_" + run,
    ).webMonitor,
    true,
  );
  assert.deepEqual(errors, []);
  console.log("PASS 新建集群账号密码直连");
} catch (e) {
  console.log(
    errors,
    await p.locator(".dialog [role=alert]").allTextContents(),
  );
  await shot("directfail");
  throw e;
} finally {
  await browser.close();
}
