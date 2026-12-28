import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin } from "../../tests/api.mjs";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const page = await b.newPage({ viewport: { width: 1440, height: 900 } });
page.setDefaultTimeout(5500);
const nav = (n) => navigate(page, n);
const wait = (n) => page.getByText(n).first().waitFor();
const click = (n) => page.getByText(n, { exact: true }).first().click();
const errors = [];
page.on("pageerror", (e) => errors.push(e.message));
try {
  await preview(page);
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", "123456");
  await page.click("button.primary");
  await nav("集群管理");
  assert.equal(await page.getByText("编制清单", { exact: true }).count(), 0);
  await nav("存储分析");
  await click("容量预测与缩容影响");
  await page.getByLabel("拟移除节点").selectOption({ index: 1 });
  await wait("禁止缩容");
  await page.keyboard.press("Escape");
  await nav("运维任务");
  await click("引擎升级预检");
  await page.fill('[placeholder="如 3.3.22"]', "3.3.22");
  await wait("✓ 同系列更高补丁版本");
  await wait("待确认 有效重启窗口");
  await page.keyboard.press("Escape");
  await nav("节点管理");
  await click("滚动重启");
  await page
    .locator(".dialog label")
    .filter({ hasText: "操作原因" })
    .locator("input")
    .fill("只读预检验证");
  await click("执行预检");
  await wait("重新预检");
  const resp = page.waitForResponse((r) => r.url().endsWith("/preflights"));
  await click("重新预检");
  assert.equal((await (await resp).json()).verdict, "BLOCK");
  await page.locator("button[aria-label=关闭]").last().click();
  await page
    .locator(".el-message-box")
    .getByText("确认", { exact: true })
    .click();
  await nav("集群管理");
  assert.equal(await page.getByText("自动装机", { exact: true }).count(), 0);
  await nav("SQL 分析");
  assert.equal(await page.getByText("SQL 模板", { exact: true }).count(), 0);
  assert.equal(await page.locator("nav button").count(), 26);
  assert.equal(await page.getByPlaceholder("查找菜单").count(), 0);
  assert.deepEqual(errors, []);
  console.log(
    "PASS inventory input, capacity, upgrade and rolling prechecks, removed installation entry and menus",
  );
} finally {
  if (errors.length) console.log(errors);
  await b.close();
}
