import assert from "node:assert/strict";
import { chromium } from "playwright";
import { origin, call } from "../../tests/api.mjs";
import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
const simulate = origin === "http://127.0.0.1:18181";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(14000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
const btn = (name, root = p) => root.getByRole("button", { name, exact: true });
const dialog = p.locator(".dialog");
const shot = async (name) => {
  if (process.env.SHOTS) {
    await p.mouse.move(2, 2);
    await p.waitForTimeout(180);
    await p.screenshot({
      path: process.env.SHOTS + "/" + name + ".png",
      animations: "disabled",
    });
  }
};
const close = () => dialog.waitFor({ state: "hidden" });
const api = (route, ...a) => call("/clusters/1/" + route, ...a);
const rules = async () => (await api("rules/thresholds")).rules;
const find = async (name) => (await rules()).find((v) => v.title === name);
const alerts = async (name) =>
  (await api("alerts?limit=100")).items.filter((r) => r.title.includes(name));
const save = async (method) => {
  const req = p.waitForResponse(
    (r) => r.request().method() === method && r.url().includes("/rules"),
  );
  await btn("保存", dialog).click();
  const result = await req;
  assert.equal(result.status(), 200, await result.text());
  await close();
  return result.json();
};
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill(
    "[autocomplete=current-password]",
    process.env.LAB_PASS || "123456",
  );
  await p.click("button.primary");
  await navigate(p, "告警策略");
  await p.locator(".edit-rule").first().waitFor();
  const count = await p.locator(".edit-rule").count();
  await shot("告警策略");
  const trigger = p.locator(".account-trigger");
  const menu = p.locator("#profile-actions");
  for (const width of [1440, 390]) {
    await p.setViewportSize({ width, height: 860 });
    assert(!(await menu.isVisible()));
    await trigger.click();
    await menu.waitFor();
    assert(await btn("退出登录").isVisible());
    if (width === 1440) await shot("账户菜单");
    await p.keyboard.press("Escape");
    await menu.waitFor({ state: "hidden" });
    await trigger.click();
    await p.mouse.click(3, 80);
    await menu.waitFor({ state: "hidden" });
    await btn("新增告警规则").click();
    await dialog.waitFor();
    assert.equal(
      await dialog.getByLabel("监控指标").locator("option").count(),
      count,
    );
    assert(
      !(await dialog
        .getByLabel("规则名称")
        .evaluate((el) => el.checkValidity())),
    );
    assert.equal(
      await dialog.getByLabel("监控指标").inputValue(),
      "clusterCpuPct",
    );
    await dialog.getByLabel("规则名称").fill("集群 CPU 高负载");
    for (const v of [
      "clusterPartial",
      "clusterMemPct",
      "diskPct",
      "clusterCpuPct",
    ]) {
      await dialog.getByLabel("监控指标").selectOption(v);
      assert.equal(
        await dialog.locator("input[type=number]").count(),
        v === "clusterPartial" ? 0 : v === "diskPct" ? 3 : 1,
      );
      assert(
        await dialog.evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
      );
    }
    await shot("新增规则" + width);
    await p.keyboard.press("Escape");
    await btn("确认", p.locator(".el-message-box")).click();
    await close();
  }
  await p.setViewportSize({ width: 1440, height: 900 });
  await p.getByLabel("筛选告警级别").selectOption("CRITICAL");
  assert((await p.locator(".edit-rule").count()) < count);
  await btn("重置").click();
  assert.equal(await p.locator(".edit-rule").count(), count);
  console.log("通过 账户菜单、桌面与手机、新增弹窗、指标联动、草稿保护、筛选");
  if (simulate) {
    await call.login("123456");
    assert.equal((await api("nav")).cluster.environment, "MOCK");
    const name = "高负载验证" + Date.now();
    const before = await find("集群 CPU 使用率");
    await btn("新增告警规则").click();
    await dialog.getByLabel("规则名称").fill(name);
    await dialog.getByLabel(/触发阈值/).fill("1.5");
    await dialog.getByLabel("告警级别").selectOption("CRITICAL");
    const created = await save("POST");
    assert.notEqual(created.id, before.id);
    assert.equal(created.rule.expressionKey, before.rule.expressionKey);
    assert.deepEqual(await find("集群 CPU 使用率"), before);
    const { version, ...params } = created.rule;
    await api("rules", { ...params, title: name }, "POST", 409);
    await api(
      "rules",
      { ...params, title: name + "2", expressionKey: "invalid" },
      "POST",
      400,
    );
    await api(
      "rules",
      { ...params, title: name + "2", threshold: 101 },
      "POST",
      400,
    );
    await api("rules/" + created.id, { version }, "DELETE", 409);
    await api(
      "rules/" + before.id,
      { version: before.rule.version },
      "DELETE",
      400,
    );
    await api("probe", {});
    await api("probe", {});
    const hit = await alerts(name);
    assert.equal(hit.length, 1);
    assert.equal(hit[0].severity, "CRITICAL");
    const row = p.locator(".rules-page tr").filter({ hasText: name });
    await btn("编辑", row).click();
    await dialog.getByLabel(/触发阈值/).fill("100");
    await dialog.getByLabel("规则名称").fill(name + "改");
    await save("PUT");
    assert((await find(name + "改")).rule.threshold === 100);
    await api("rules/" + created.id, created.rule, "PUT", 409);
    await api("probe", {});
    assert.equal((await api("alerts/" + hit[0].id)).state, "CLOSED");
    for (const action of ["停用", "启用", "停用", "删除"]) {
      await btn(action, row).click();
      const wait = p.waitForResponse(
        (r) =>
          r.url().endsWith("/rules/" + created.id) &&
          r.request().method() !== "GET",
      );
      await btn(action, p.locator(".el-message-box")).click();
      assert.equal((await wait).status(), 200);
    }
    await row.waitFor({ state: "detached" });
    assert(!(await find(name + "改")));
    assert.deepEqual(await find("集群 CPU 使用率"), before);
    assert.equal((await api("alerts/" + hit[0].id)).state, "CLOSED");
    console.log(
      "通过 独立保存、同名与越界拒绝、触发去重、恢复、重命名、版本冲突、启停与删除、保留历史",
    );
  }
  await trigger.click();
  await btn("退出登录").click();
  await p.locator("[autocomplete=username]").waitFor();
  assert.deepEqual(errors, []);
  console.log("通过 菜单退出并返回登录页");
} catch (e) {
  await shot("异常");
  throw e;
} finally {
  await b.close();
}
