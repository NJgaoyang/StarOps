import { navigate } from "./navigate.mjs";
// Run against a local disposable live instance. Only the temporary registration is removed.
import { client, origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
import { chromium } from "playwright";
assert.equal(new URL(origin).hostname, "127.0.0.1");
const api = client(),
  pass = process.env.STAROPS_TEST_PASSWORD || "123456";
await api.login(pass);
const live = (await api("/clusters")).items.find((c) => c.webMonitor);
assert(live, "测试实例需要已连接的测试集群");
const path = "/clusters/" + live.id + "/sources";
const { detected, hosts, ...data } = await api(path);
assert(!hosts.some((h) => "secret" in h));
assert.equal(detected.length, 4);
const r = await api(path + "/check", {
  ...data,
  hosts: hosts.map(({ configured, ...row }) => row),
});
assert(r.items.some((i) => i.name === "副本状态"));
assert(r.items.some((i) => i.name === "SQL 审计"));
assert(
  r.items.some((i) => i.name.startsWith("数据库 ") && i.status === "PASS"),
);
await api(
  "/fleet/plan",
  { site: "notconfigured", action: "INSTALL", version: "3.3.22" },
  "POST",
  400,
);
const clusterKey = "reg_" + Date.now();
const temp = await api("/clusters", {
  clusterKey,
  name: clusterKey,
  registerOnly: true,
  environment: "TEST",
  deployment: "LINUX",
  timezone: "Asia/Shanghai",
  metricMode: "DIRECT",
  seedAddresses: ["unavailable.invalid:9031"],
  policy: { opsEnabled: false, minHealthyReplicas: 2 },
});
const endpoint = "/clusters/" + temp.id;
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  await api(
    endpoint,
    { clusterKey, expectedVersion: temp.version + 1 },
    "DELETE",
    409,
  );
  const page = await browser.newPage({
    viewport: { width: 1366, height: 768 },
  });
  page.setDefaultTimeout(10000);
  const nav = (n) => navigate(page, n);
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", pass);
  await page.click("button.primary");
  await nav("变更执行");
  await page.locator(".fleet").first().waitFor();
  assert(!(await page.getByText("自动装机").count()));
  await nav("集群管理");
  const row = page.locator("tbody tr").filter({ hasText: clusterKey });
  await row.waitFor();
  assert(!(await page.getByText("自动装机").count()));
  await row.getByRole("button", { name: "移除接入" }).click();
  const confirm = page.getByRole("button", { name: "确认移除" });
  assert(await confirm.isDisabled());
  await page.locator(".dialog input").fill(clusterKey);
  await confirm.click();
  await row.waitFor({ state: "detached" });
  assert(!(await api("/clusters")).items.some((c) => c.id === temp.id));
  assert((await api("/clusters")).items.some((c) => c.id === live.id));
  console.log(
    "通过 自动探测、凭据不回显、装机计划拒绝、取消装机入口和仅登记集群移除",
  );
} finally {
  await browser.close();
  if (
    (await api("/clusters")).items.some(
      (c) => c.id === temp.id && c.clusterKey === clusterKey,
    )
  )
    await api(
      endpoint,
      { clusterKey, expectedVersion: temp.version },
      "DELETE",
    );
}
