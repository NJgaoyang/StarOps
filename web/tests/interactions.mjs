import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin } from "../../tests/api.mjs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const page = await browser.newPage({
    viewport: { width: 1440, height: 920 },
    permissions: ["clipboard-read", "clipboard-write"],
  });
  page.setDefaultTimeout(8000);
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));
  const nav = (s) => navigate(page, s);
  const click = (s) => page.getByText(s, { exact: true }).first().click();
  const wait = (s) => page.waitForSelector(s);
  const count = (s) => page.locator(s).count();
  await page.goto(origin);
  await page.fill("input[autocomplete=username]", "admin");
  await page.fill(
    "input[autocomplete=current-password]",
    process.env.STAROPS_TEST_PASSWORD ?? "123456",
  );
  await page.click(".primary");
  await wait(".workspace .kpi");
  for (const span of [
    "900",
    "3600",
    "21600",
    "86400",
    "604800",
    "2592000",
    "today",
    "yesterday",
  ]) {
    await nav("性能监控");
    await wait(".pair section");
    await page.selectOption("select[aria-label=时间范围]", span);
    await page.waitForTimeout(320);
    assert.equal(await count(".pair section"), 8);
    await click("全部全屏");
    await page
      .locator(".pair.fullscreen section .head button:last-child")
      .first()
      .click();
    await wait(".pair.fullscreen section.fullscreen");
    await page.keyboard.press("Escape");
    assert.equal(await count(".fullscreen"), 1);
    await page.keyboard.press("Escape");
    assert.equal(await count(".fullscreen"), 0);
    await nav("节点管理");
    await wait(".actions button");
    assert.equal(await count(".pair canvas"), 0);
    console.log("T13 T42 T44", span, "8 charts, Esc x2 and unmount");
  }
  await nav("SQL 分析");
  await page.selectOption("select[aria-label=时间范围]", "86400");
  await page.locator(".tabs button").filter({ hasText: "SQL 模板" }).click();
  await click("下钻");
  await click("返回模板");
  await click("下钻");
  await click("详情");
  await click("复制 ID");
  const id = await page.evaluate(() => navigator.clipboard.readText());
  assert(id.length > 1);
  await click("复制当前文本");
  const sql = await page.evaluate(() => navigator.clipboard.readText());
  assert(sql.length > 1 && sql !== id);
  console.log(
    "T47 T48 template drill, return, drill, copy query id and masked SQL",
  );
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
