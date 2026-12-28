import { navigate } from "./navigate.mjs";
// Isolated empty management database. Test-only loopback relay forwards to the lab FE.
import { client, origin, labHost } from "../../tests/api.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import net from "node:net";
assert.equal(origin, "http://127.0.0.1:18182");
const api = client();
await api.login("123456");
const seed = "127.0.0.1:9031",
  unapproved = "not-approved.example:9031";
const run = Date.now();
const body = {
  clusterKey: "test_" + run,
  name: "登记验证",
  environment: "TEST",
  deployment: "LINUX",
  timezone: "UTC",
  metricMode: "DIRECT",
  seedAddresses: [unapproved],
  policy: { opsEnabled: false, minHealthyReplicas: 2 },
};
let connections = 0;
const relay = net.createServer((socket) => {
  connections++;
  const target = net.connect(9030, labHost());
  socket.on("error", () => target.destroy());
  target.on("error", () => socket.destroy());
  socket.on("close", () => target.destroy());
  target.on("close", () => socket.destroy());
  socket.pipe(target).pipe(socket);
});
await new Promise((resolve, reject) => {
  relay.once("error", reject);
  relay.listen(9031, "127.0.0.1", resolve);
});
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(9000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
const screenshot = async (n) => {
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/" + n + ".png" });
};
const click = async (n) =>
  p.getByRole("button", { name: n, exact: true }).first().click();
const open = async (key, addr, alias = "") => {
  await navigate(p, "集群管理");
  await click("接入集群");
  await p.getByLabel("集群名称", { exact: true }).fill("验证集群" + key);
  await p.locator("summary").getByText("高级选项").click();
  await p.getByLabel("集群标识", { exact: true }).fill(key);
  await p.locator('.dialog input[placeholder="host:9030"]').fill(addr);
  await p.getByLabel("接入方式").selectOption(alias ? "alias" : "register");
  if (alias) await p.getByLabel("监控凭据别名", { exact: false }).fill(alias);
};
try {
  await api("/clusters", body, "POST", 422);
  await api(
    "/clusters",
    { ...body, registerOnly: true, monitorAlias: "test" },
    "POST",
    422,
  );
  await api(
    "/clusters",
    { ...body, registerOnly: true, seedAddresses: ["localhost:65536"] },
    "POST",
    422,
  );
  await api(
    "/desk/discovery",
    { seed, seedAddresses: [seed, unapproved], alias: "test" },
    "POST",
    422,
  );
  assert.equal(connections, 0);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await open(body.clusterKey, unapproved);
  await click("仅登记集群");
  await p.getByText("待连接 · " + unapproved, { exact: true }).waitFor();
  assert.equal(await p.getByRole("button", { name: "一键检测" }).count(), 0);
  assert.equal(
    await p.getByText("集群未完全在线", { exact: false }).count(),
    0,
  );
  await screenshot("pending");
  const item = async (key) =>
    (await api("/clusters?limit=200")).items.find((c) => c.clusterKey === key);
  const registered = await item(body.clusterKey);
  assert.equal(registered.status, "PENDING_APPROVAL");
  const path = "/clusters/" + registered.id;
  assert.equal((await api(path + "/bindings")).items.length, 0);
  await api(path + "/probe", {}, "POST", 422);
  await api(
    path + "/bindings",
    { purpose: "MONITOR", name: "monitor", providerRef: "test" },
    "POST",
    422,
  );
  assert.equal(connections, 0);
  console.log("PASS 仅登记、无连接、未准入拦截、混合入口、非法端口");
  await open("mixed_" + run, seed + "," + unapproved, "test");
  await click("测试连接");
  await p.locator("#connect [role=alert]").waitFor();
  assert.equal(connections, 0);
  await p.getByLabel("接入方式").selectOption("register");
  await click("仅登记集群");
  await p
    .getByText("待连接 · " + seed + "、" + unapproved, { exact: true })
    .waitFor();
  const saved = await api("/clusters", {
    ...body,
    clusterKey: "later_" + run,
    seedAddresses: [seed],
    registerOnly: true,
  });
  assert.equal(saved.status, "PENDING_MONITOR");
  assert.equal(connections, 0);
  await api("/clusters/" + saved.id + "/bindings", {
    purpose: "MONITOR",
    name: "monitor",
    providerRef: "test",
  });
  await api("/clusters/" + saved.id + "/probe", {});
  assert((await api("/clusters/" + saved.id + "/nodes")).items.length >= 2);
  console.log("PASS 预览失败改为仅登记、后续绑定、9031 采集");
  await open("ok_" + run, seed, "test");
  await click("测试连接");
  await p.getByText("数据库入口").first().waitFor();
  await screenshot("preview");
  await click("确认接入");
  await click("采集状态");
  await p.getByRole("button", { name: "一键检测" }).waitFor();
  const live = await item("ok_" + run);
  assert.equal(
    (await api("/clusters/" + live.id + "/bindings")).items.length,
    1,
  );
  assert(connections >= 2);
  assert.deepEqual(errors, []);
  console.log("PASS 旧 9030 配置使用 9031 完成真实连接、预览、创建与绑定");
} catch (e) {
  await screenshot("failed");
  console.log(errors);
  throw e;
} finally {
  await b.close();
  relay.close();
}
