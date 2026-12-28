import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";

const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const page = await browser.newPage();
  page.setDefaultTimeout(12000);
  await page.goto(origin);
  await page.fill('[autocomplete="username"]', "admin");
  await page.fill('[autocomplete="current-password"]', "123456");
  const response = page.waitForResponse((r) =>
    r.url().endsWith("/api/v1/auth/login"),
  );
  await page.click(".primary");
  const session = await (await response).json();
  assert.equal(session.user.username, "admin");
  assert.equal(session.user.mustChange, false);
  const view =
    process.argv[2] === "empty"
      ? page.getByText("接入第一个集群")
      : page.locator(".workspace .kpi").first();
  await view.waitFor();
  assert.equal(await page.locator('[autocomplete="new-password"]').count(), 0);
  await page.reload();
  await view.waitFor();
  console.log("admin login OK, mustChange=false. Reload OK.", process.argv[2]);
  await page.locator(".account-trigger").click();
  await page.click('[title="退出登录"]');
  await page.waitForSelector('input[autocomplete="username"]');
} finally {
  await browser.close();
}
