import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18184");
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const page = await b.newPage({ viewport: { width: 1440, height: 900 } });
page.setDefaultTimeout(10000);
try {
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", "123456");
  await page.click("button.primary");
  await navigate(page, "变更执行");
  const section = page.locator(".dialog");
  for (const operation of ["CREATE_ROLE", "DROP_ROLE"]) {
    await page.getByRole("button", { name: "新建变更" }).click();
    await section.locator("select").nth(0).selectOption("trial");
    await section.locator("select").nth(1).selectOption(operation);
    await section.locator("fieldset input").fill("demo_browser");
    const planned = page.waitForResponse((r) =>
      r.url().endsWith("/fleet/plan"),
    );
    await section.getByText("生成执行计划").click();
    const response = await planned;
    assert(response.ok());
    const plan = await response.json();
    const run = section.getByText("确认执行", { exact: true });
    assert(await run.isDisabled());
    await section.locator(".review input").fill(plan.confirmation);
    await run.click();
    await page
      .locator("details")
      .filter({ hasText: "#" + plan.id + " " })
      .getByText("已验证", { exact: true })
      .waitFor();
    console.log("PASS", operation, plan.id);
  }
} finally {
  await b.close();
}
