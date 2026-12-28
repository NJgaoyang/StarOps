import { chromium } from "playwright";
import { pass, origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18180");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const page = await browser.newPage();
  page.setDefaultTimeout(10000);
  await page.goto(origin);
  async function login(which) {
    await page.fill("input[autocomplete=username]", "admin");
    await page.fill("input[autocomplete=current-password]", pass(which));
    await page.click(".primary");
  }
  await login("");
  await page.waitForSelector("input[autocomplete=new-password]");
  await page.fill("input[autocomplete=current-password]", pass(""));
  await page.fill("input[autocomplete=new-password]", pass(2));
  await page.click(".primary");
  await login(2);
  await page.waitForSelector(".workspace .kpi");
  console.log(
    "Browser: forced first-login rotation, re-login and overview passed",
  );
} finally {
  await browser.close();
}
