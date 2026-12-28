import { chromium } from "playwright";
import assert from "node:assert/strict";
import { pass, origin } from "../../tests/api.mjs";
assert.equal(origin, "http://127.0.0.1:18181");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const page = await browser.newPage();
  page.setDefaultTimeout(8000);
  await page.goto(origin);
  await page.fill("input[autocomplete=username]", "admin");
  await page.fill(
    "input[autocomplete=current-password]",
    process.env.STAROPS_TEST_PASSWORD ?? "123456",
  );
  const cookie = async (name) =>
    (await page.context().cookies()).find((c) => c.name === name);
  assert(!(await cookie("STAROPS_SID")));
  await page.click(".primary");
  await page.waitForSelector(".workspace .kpi");
  assert((await cookie("STAROPS_SID")).httpOnly);
  const result = await page.evaluate(
    async () =>
      (
        await fetch("/api/v1/auth/logout", {
          method: "POST",
          headers: {
            "X-CSRF-Token": "0".repeat(64),
            "Idempotency-Key": crypto.randomUUID(),
            "Content-Type": "application/json",
          },
          body: "{}",
        })
      ).status,
  );
  assert.equal(result, 403);
  console.log("New HttpOnly session, bad CSRF rejected 403");
  await page
    .locator("nav button")
    .filter({ hasText: "节点管理" })
    .first()
    .click();
  await page.waitForSelector(".workspace tbody tr");
  const small = await page
    .locator("select.cluster option")
    .filter({ hasText: "测试集群 · 合成" })
    .getAttribute("value");
  for (const [cluster, total] of [
    ["1", 9],
    [small, 4],
    ["1", 9],
  ]) {
    await page.selectOption("select.cluster", cluster);
    await page.waitForFunction(
      (n) => document.querySelectorAll(".workspace tbody tr").length === n,
      total,
    );
    console.log("Cluster", cluster, "visible nodes", total);
  }
  await page.locator(".account-trigger").click();
  await page.click('[title="退出登录"]');
  await page.waitForSelector("input[autocomplete=username]");
  assert(!(await cookie("STAROPS_SID")));
  console.log("Logout cleared cookie");
} finally {
  await browser.close();
}
