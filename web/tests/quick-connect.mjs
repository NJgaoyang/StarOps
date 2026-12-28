import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin, client, labHost } from "../../tests/api.mjs";
assert.equal(origin, "http://127.0.0.1:18181");
const api = client();
await api.login("123456");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await browser.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(12000);
p.on("pageerror", (e) => console.log(e.message));
p.on("response", (r) => {
  if (r.status() >= 400) console.log(r.status(), new URL(r.url()).pathname);
});
const click = (name) =>
  p.getByRole("button", { name, exact: true }).first().click();
const fill = (name, value) => p.getByLabel(name, { exact: true }).fill(value);
const clusters = async () => (await api("/clusters")).items;
const seed = `${labHost()}:9030`;
const logs = "/opt/starrocks/fe/log";
async function edit() {
  await click("集群列表");
  await p
    .locator("tbody tr")
    .filter({ hasText: seed })
    .first()
    .getByRole("button", { name: "编辑", exact: true })
    .click();
  await p.locator("#connect fieldset:enabled").waitFor();
  assert.equal(
    await p.getByLabel("数据库密码", { exact: true }).inputValue(),
    "",
  );
}
try {
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  if (!(await clusters()).length) {
    await click("接入集群");
    await fill("FE 地址与查询端口", seed);
    await fill("数据库账号", "root");
    await fill("数据库密码", process.env.LAB_PASS);
    await click("确认接入");
    await p.locator(".collection").first().waitFor();
    console.log("通过 首次仅填写数据库连接，自动发现并进入采集状态");
  } else {
    await p.locator('nav button[title="集群管理"]').click();
  }
  const c = (await clusters()).find((c) => c.name === seed);
  assert(c?.webMonitor);
  const sources = () => api("/clusters/" + c.id + "/sources");
  let old = await sources();
  for (let i = 0; i < 24 && !old.nodes.length; i++) {
    await p.waitForTimeout(1000);
    old = await sources();
  }
  assert(
    old.nodes.some((n) => n.kind === "FE") &&
      old.nodes.some((n) => n.kind === "BE"),
  );
  await edit();
  if (old.hosts.some((h) => h.configured)) {
    await p.locator("summary").getByText("高级选项").click();
    await p.getByLabel("更换共用 SSH 账号").check();
  }
  await fill("FE 审计日志位置", "/missing");
  await fill("SSH 账号", "qa");
  await fill("SSH 密码", "demo-test-only");
  if (!(await p.getByLabel("SSH 端口").isVisible()))
    await p.locator("summary").getByText("高级选项").click();
  await fill("SSH 端口", "29127");
  await click("保存修改");
  await p.locator(".host-key code").first().waitFor();
  await click("确认并保存");
  await p.locator("#connect [role=alert]").waitFor();
  const error = await p.locator("#connect [role=alert]").innerText();
  assert.match(error, /日志|audit/, error);
  assert.equal(
    (await clusters()).find((v) => v.id === c.id).version,
    c.version,
  );
  assert.deepEqual((await sources()).hosts, old.hosts);
  console.log("通过 无效日志目录回滚，未覆盖原连接");
  await fill("FE 审计日志位置", logs + "/fe.audit.log");
  await click("保存修改");
  await click("确认并保存");
  await p.locator(".dialog").waitFor({ state: "hidden" });
  const saved = await sources();
  assert(!JSON.stringify(saved).includes("demo-test-only"));
  assert(
    saved.hosts.some(
      (h) => h.configured && h.auditEnabled && h.auditDir === logs,
    ),
  );
  console.log("通过 SSH 指纹、主机采样、SFTP 文件读取、密码不回显");
  await edit();
  assert.equal(await p.getByLabel("FE 审计日志位置").inputValue(), logs);
  await fill("FE 审计日志位置", logs + "/");
  assert.equal(await p.getByLabel("SSH 密码").count(), 0);
  await click("保存修改");
  await p.locator(".dialog").waitFor({ state: "hidden" });
  assert(
    (await sources()).hosts.some(
      (h) => h.configured && h.auditEnabled && h.auditDir === logs,
    ),
  );
  console.log("通过 直接沿用已有账号与主机凭据");
  await click("集群列表");
  await click("接入集群");
  const name = "带主机采集" + Date.now();
  await fill("集群名称", name);
  await fill("FE 地址与查询端口", seed);
  await fill("数据库账号", "root");
  await fill("数据库密码", process.env.LAB_PASS);
  await fill("FE 审计日志位置", logs);
  await fill("SSH 账号", "qa");
  await fill("SSH 密码", "demo-test-only");
  await p.locator("summary").getByText("高级选项").click();
  await fill("SSH 端口", "29127");
  await click("确认接入");
  await p.locator(".host-key code").first().waitFor();
  assert(!(await clusters()).some((v) => v.name === name));
  await click("确认并保存");
  await p.locator(".dialog").waitFor({ state: "hidden" });
  const added = (await clusters()).find((v) => v.name === name);
  assert(added.webMonitor);
  let state = await api("/clusters/" + added.id + "/sources");
  for (let i = 0; i < 24 && !state.nodes.length; i++) {
    await p.waitForTimeout(1000);
    state = await api("/clusters/" + added.id + "/sources");
  }
  assert(
    state.hosts.some(
      (h) => h.configured && h.auditEnabled && h.auditDir === logs,
    ),
  );
  console.log("通过 新建时一次填写数据库与日志来源，指纹确认前不保存");
} catch (e) {
  console.log(
    (await p.locator("[role=alert]").allInnerTexts()).map((s) =>
      s.slice(0, 100),
    ),
  );
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/connect-failed.png" });
  throw e;
} finally {
  await browser.close();
}
