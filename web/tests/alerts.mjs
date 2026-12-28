import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin } from "../../tests/api.mjs";
import { preview } from "./preview.mjs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const page = await browser.newPage({ viewport: { width: 1920, height: 911 } });
page.setDefaultTimeout(9000);
await preview(page);
const errors = [];
page.on("pageerror", (e) => errors.push(e.message));
import { call } from "../../tests/api.mjs";
// Changes thresholds on the isolated simulator only.
const api = (path, ...a) => call("/clusters/1/" + path, ...a);
const rules = async () => (await api("rules/thresholds")).rules;
const nav = (title) => navigate(page, title);
const reading = async (name) => (await rules()).find((v) => v.title === name);
const waitMessage = (text) =>
  page.locator(".el-message").filter({ hasText: text }).first().waitFor();
try {
  assert.equal(origin, "http://127.0.0.1:18181");
  await call.login("123456");
  assert.equal((await api("nav")).cluster.environment, "MOCK");
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", "123456");
  await page.click("button.primary");
  await nav("告警中心");
  await page.locator(".live-indicator.connected").waitFor();
  await page.getByLabel("自动刷新").selectOption("0");
  await page.locator(".list-tools").getByText("告警策略").click();
  await page.locator("button.edit-rule[data-instant=true]").first().waitFor();
  assert.equal(
    await page.locator("button.edit-rule[data-instant=true]").count(),
    5,
  );
  for (const name of ["集群离线", "集群健康异常", "节点离线"]) {
    await page.getByTitle("配置" + name).click();
    assert.equal(
      await page.locator("#rule-editor input[type=number]").count(),
      0,
    );
    await page.getByText("取消", { exact: true }).last().click();
  }
  for (const name of ["集群 CPU 使用率", "集群内存使用率"]) {
    const entry = await reading(name);
    const save = async (value) => {
      await page.getByTitle("配置" + name).click();
      const input = page.locator("#rule-editor input[type=number]");
      await input.fill("101");
      assert.equal(await input.evaluate((v) => v.checkValidity()), false);
      await input.fill(String(value));
      const response = page.waitForResponse(
        (r) =>
          r.request().method() === "PUT" &&
          r.url().endsWith("/rules/" + entry.id),
      );
      await page.click("button[form=rule-editor]");
      assert.equal((await response).ok(), true);
      await page.locator("#rule-editor").waitFor({ state: "detached" });
      assert.equal((await reading(name)).rule.threshold, value);
    };
    try {
      await save(1.5);
      await nav("告警中心");
      await page.locator(".live-indicator.connected").waitFor();
      assert.equal(await page.getByLabel("自动刷新").inputValue(), "0");
      await api("probe", {});
      await waitMessage(name + " 达到阈值");
      const rows = page.locator("tbody tr").filter({ hasText: name });
      await rows.filter({ hasText: "待确认" }).first().waitFor();
      await api("probe", {});
      const active = (await api("alerts?limit=100")).items.filter(
        (v) => v.title.includes(name) && v.state === "OPEN",
      );
      assert.equal(active.length, 1);
      await nav("告警策略");
      await save(entry.rule.threshold);
      await nav("告警中心");
      await api("probe", {});
      await waitMessage(name + " · 指标恢复正常");
      await rows.filter({ hasText: "待确认" }).waitFor({ state: "detached" });
      assert.equal((await api("alerts/" + active[0].id)).state, "CLOSED");
      console.log(name, "即时触发、去重、恢复和手动刷新模式推送通过");
    } finally {
      const latest = await reading(name);
      if (latest.rule.threshold !== entry.rule.threshold) {
        await api(
          "rules/" + entry.id,
          { ...entry.rule, version: latest.rule.version },
          "PUT",
        );
        await api("probe", {});
      }
    }
    await nav("告警策略");
  }
  assert.deepEqual(errors, []);
} catch (e) {
  await page.screenshot({ path: "build/alerts-ui-error.png" });
  throw e;
} finally {
  await browser.close();
}
