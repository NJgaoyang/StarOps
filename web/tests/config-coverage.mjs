import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { origin } from "../../tests/api.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(10000);
const dlg = p.locator(".dialog.configuration"),
  main = p.locator(".workspace"),
  errors = [];
const btn = (name, scope = main) =>
  scope.getByRole("button", { name, exact: true });
const nav = (name) => navigate(p, name);
const seen = new Set();
const closed = () => dlg.waitFor({ state: "detached" });
p.on("pageerror", (e) => errors.push(e.message));
p.on("request", (r) => {
  if (r.method() !== "GET" && r.url().includes("/clusters/"))
    errors.push(r.method() + " " + new URL(r.url()).pathname);
});
async function inspect(control, axe = true) {
  await control.click();
  await dlg.waitFor();
  const name = await dlg.getAttribute("aria-label");
  seen.add(name);
  if (name === "添加钉钉机器人") {
    const webhook = dlg.getByLabel("Webhook 地址");
    assert(
      await webhook.evaluate((el) => el.required && el.validity.valueMissing),
    );
  } else {
    assert(await dlg.evaluate((el) => !el.querySelector(":invalid")), name);
  }
  if (axe && process.env.AXE_PATH) {
    const violations = await dlg.evaluate(async (el) => {
      const report = await window.axe.run(el, {
        runOnly: {
          type: "tag",
          values: ["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"],
        },
        resultTypes: ["violations"],
      });
      return report.violations.map((v) => [v.id, v.nodes.map((n) => n.target)]);
    });
    if (violations.length) errors.push([name, violations]);
  }
  await dlg.locator(".head button").click();
  await closed();
  assert(
    await control.evaluate((el) => document.activeElement === el),
    name + " 焦点",
  );
}
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await main.locator(".kpi").first().waitFor();
  if (process.env.AXE_PATH)
    await p.addScriptTag({ path: process.env.AXE_PATH });
  await nav("告警策略");
  await p.getByLabel("自动刷新").selectOption("0");
  await main.locator("button.edit-rule[data-instant=true]").first().waitFor();
  const cards = main.locator("button.edit-rule[data-instant=true]");
  for (let i = 0; i < (await cards.count()); i++) await inspect(cards.nth(i));
  const rules = main.locator("button.edit-rule[data-instant=false]");
  assert((await rules.count()) > 0);
  for (let i = 0; i < (await rules.count()); i++)
    await inspect(rules.nth(i), i === 0);
  console.log(
    "通过 即时规则",
    await cards.count(),
    "常规规则",
    await rules.count(),
  );
  await p.getByLabel("自动刷新").selectOption("15");
  await rules.first().click();
  const input = dlg.locator("input[type=number]").first();
  await input.fill("41.25");
  await p.waitForTimeout(16500);
  assert.equal(await input.inputValue(), "41.25");
  await dlg.locator(".head button").click();
  await btn("确认", p.locator(".el-message-box")).click();
  await closed();
  console.log("通过 跨刷新周期保留草稿");
  for (const [page, actions] of Object.entries({
    告警策略: ["基础阈值"],
    健康巡检: ["配置计划", "自定义检查"],
    自定义看板: ["配置看板"],
    节点管理: ["自选列"],
    "SQL 分析": ["自选列与视图"],
    "慢 SQL": ["自选列与视图"],
    钉钉机器人: [/^(编辑配置|添加机器人)$/],
  })) {
    if (page !== "告警策略") await nav(page);
    await p
      .locator('.workspace[aria-label="' + page + '"] .panel')
      .first()
      .waitFor();
    for (const action of actions) await inspect(btn(action).first());
    console.log("通过", page, actions.join("、"));
  }
  console.log("弹窗标题去重", seen.size);
  assert.deepEqual(errors, []);
} finally {
  await b.close();
}
