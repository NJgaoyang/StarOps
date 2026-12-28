import assert from "node:assert/strict";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";

const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const page = await browser.newPage({ viewport: { width: 1536, height: 900 } });
  page.setDefaultTimeout(12000);
  await preview(page);
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", process.env.LAB_PASS);
  await page.click("button.primary");
  await page.locator("nav").first().waitFor();
  const scope = page.getByLabel("SQL 类型", { exact: true });
  async function check(action, expected, view) {
    const nextSummary = page.waitForResponse((response) => {
      const url = new URL(response.url());
      return url.pathname.endsWith("/queries/summary") &&
        url.searchParams.get("sqlScope") === expected;
    });
    const nextList = page.waitForResponse((response) => {
      const url = new URL(response.url());
      return url.pathname.endsWith("/queries") &&
        url.searchParams.get("view") === view &&
        url.searchParams.get("sqlScope") === expected;
    });
    await action();
    const [summary, list] = await Promise.all([nextSummary, nextList]);
    assert(summary.ok() && list.ok());
    await scope.waitFor();
    assert.equal(await scope.inputValue(), expected);
    const data = await list.json();
    if (expected === "DML")
      assert(data.items.every((row) => row.sqlClass === "DML"));
    console.log(view, expected, data.total);
  }
  for (const [title, view] of [["SQL 分析", "HISTORY"], ["慢 SQL", "SLOW"]]) {
    await check(() => navigate(page, title), "DML", view);
    await check(() => scope.selectOption("BUSINESS"), "BUSINESS", view);
    await check(() => page.getByRole("button", { name: "重置", exact: true }).click(), "DML", view);
    await check(() => scope.selectOption("ALL"), "ALL", view);
    await check(() => page.reload(), "DML", view);
    if (view === "SLOW")
      assert.equal(await page.locator('input[step=".001"]').first().inputValue(), "5");
    if (process.env.SHOT_DIR)
      await page.screenshot({ path: process.env.SHOT_DIR + "/" + view + ".png" });
  }
  assert.deepEqual(errors, []);
  console.log("通过 SQL 分析与慢 SQL 默认类型、切换、重置、刷新及汇总请求");
} finally {
  await browser.close();
}
