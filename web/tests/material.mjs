import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin } from "../../tests/api.mjs";

const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const errors = [];
const focused = async (locator) =>
  assert(
    await locator.evaluate((element) => document.activeElement === element),
  );
const nav = (page, name) => page.locator('nav button[title="' + name + '"]');
async function open(touch) {
  const page = await browser.newPage({
    viewport: touch
      ? { width: 390, height: 844 }
      : { width: 1440, height: 900 },
    hasTouch: touch,
    reducedMotion: "reduce",
  });
  page.setDefaultTimeout(16000);
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("response", (r) => {
    if (r.status() >= 400 && !r.url().endsWith("/me"))
      errors.push([new URL(r.url()).pathname, r.status()]);
  });
  await preview(page);
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", "123456");
  await page.click("button.primary");
  await page.locator(".kpi").first().waitFor();
  return page;
}

try {
  const page = await open(false);
  const menu = page.locator(".sidebar-toggle button");
  assert.equal(await menu.getAttribute("aria-label"), "收起菜单");
  assert.deepEqual(await page.locator("aside nav p").allTextContents(), [
    "集群监控",
    "查询与负载",
    "数据开发",
    "集群运维",
    "监控告警",
    "系统管理",
  ]);
  assert.equal(await page.locator("nav button:visible").count(), 26);
  await menu.click();
  assert.equal(await menu.getAttribute("aria-expanded"), "false");
  await nav(page, "节点管理").click();
  await page.waitForSelector(".node-toolbar");
  assert.equal(await menu.getAttribute("aria-expanded"), "false");
  await page.reload();
  await page.waitForSelector(".node-toolbar");
  assert.equal(await menu.getAttribute("aria-label"), "展开菜单");
  assert.equal((await page.locator("aside").boundingBox()).width, 72);
  await menu.click();
  await page.locator(".skip-link").focus();
  await page.keyboard.press("Enter");
  await focused(page.locator(".workspace"));
  const group = page.getByRole("group", { name: "节点筛选" });
  const options = group.locator("button");
  await options.first().focus();
  await page.keyboard.press("ArrowRight");
  await focused(options.nth(1));
  assert.equal(await options.first().getAttribute("aria-pressed"), "true");
  await page.keyboard.press("End");
  await focused(options.last());
  await page.keyboard.press("Home");
  await focused(options.first());
  await page.keyboard.press("ArrowLeft");
  await focused(options.last());
  await page.keyboard.press("Home");
  await page.keyboard.press("ArrowRight");
  await page.keyboard.press("Enter");
  await group
    .locator("button[aria-pressed=true]")
    .filter({ hasText: /^FE$/ })
    .waitFor();
  await options.first().click();
  const check = page.getByLabel("全选本页");
  await page.getByLabel("选择第 2 行", { exact: true }).waitFor();
  await page.getByLabel("选择第 1 行", { exact: true }).check();
  assert(await check.evaluate((box) => box.indeterminate));
  await check.click();
  assert(await check.isChecked());
  await check.uncheck();
  await page.locator(".account-trigger").click();
  const password = page.locator('[title="修改密码"]');
  await password.click();
  const dialog = page.locator(".dialog");
  await focused(dialog);
  await page.keyboard.press("Shift+Tab");
  assert(await dialog.evaluate((el) => el.contains(document.activeElement)));
  await page.keyboard.press("Tab");
  await focused(dialog.getByLabel("关闭", { exact: true }));
  await page.keyboard.press("Escape");
  await dialog.waitFor({ state: "detached" });
  await focused(page.locator(".account-trigger"));
  await nav(page, "性能监控").click();
  await page.locator('.panel button[title^="全屏 ·"]').first().click();
  await page.waitForSelector(".panel.fullscreen");
  await page.keyboard.press("Escape");
  await page.locator(".panel.fullscreen").waitFor({ state: "hidden" });
  console.log("PASS 导航、键盘选择、半选、弹窗焦点与全屏退出");
  await page.close();
  const phone = await open(true);
  const toggle = phone.getByLabel("菜单", { exact: true });
  assert((await toggle.boundingBox()).width >= 48);
  await toggle.tap();
  await focused(nav(phone, "集群总览"));
  assert(await phone.locator("main").evaluate((el) => el.inert));
  await phone.keyboard.press("Escape");
  await focused(toggle);
  await toggle.tap();
  await phone.getByLabel("关闭菜单").tap();
  await toggle.tap();
  await nav(phone, "节点管理").tap();
  await phone.waitForSelector(".node-toolbar");
  assert(!(await phone.locator("aside").isVisible()));
  await focused(phone.locator(".workspace"));
  assert(await phone.evaluate(() => document.body.scrollWidth <= innerWidth));
  assert.deepEqual(errors, []);
  console.log("PASS 触屏抽屉、焦点恢复、导航跳转");
} finally {
  await browser.close();
}
