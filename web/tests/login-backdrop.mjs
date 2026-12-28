import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import { preview } from "./preview.mjs";
import assert from "node:assert/strict";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const page = await browser.newPage();
  page.setDefaultTimeout(10000);
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));
  await preview(page);
  await page.goto(origin);
  const form = page.locator(".loginbox");
  await form.waitFor();
  const cluster = page.locator(".login-cluster");
  assert.equal(await cluster.count(), 1);
  await cluster.evaluate((el) => el.decode());
  const button = (name) => page.getByRole("button", { name, exact: true });
  const ribbon = page.locator(".login-backdrop .ribbon:first-of-type");
  await ribbon.waitFor({ state: "attached" });
  for (const [width, height] of [
    [1920, 1080],
    [1440, 900],
    [1366, 768],
    [1024, 768],
    [768, 1024],
    [390, 844],
    [320, 568],
    [844, 390],
    [667, 375],
    [800, 600],
  ]) {
    await page.setViewportSize({ width, height });
    const rect = await form.boundingBox();
    const bounds = await page.locator(".login").boundingBox();
    const art = await cluster.boundingBox();
    assert(art.width > 0 && art.x >= 0 && art.y >= 0, String(width));
    if (width > 800) assert(art.x + art.width < rect.x, String(width));
    else assert(art.y + art.height < rect.y, String(width));
    assert(Math.abs(rect.x + rect.width / 2 - width / 2) < 1, String(width));
    assert(
      Math.abs(rect.y + rect.height / 2 - bounds.height / 2) < 1,
      String(height),
    );
    assert.equal(
      await page.evaluate(() => document.documentElement.scrollWidth),
      width,
    );
    const footer = await page.locator(".login-footer").boundingBox();
    assert(rect.y + rect.height <= footer.y);
    assert(
      await form.evaluate((el) =>
        [...el.querySelectorAll("button,input")].every(
          (c) =>
            c.getBoundingClientRect().right < el.getBoundingClientRect().right,
        ),
      ),
    );
    if (process.env.SHOTS && [1440, 390, 320].includes(width))
      await page.screenshot({
        path: process.env.SHOTS + "/login-" + width + ".png",
      });
  }
  await page.setViewportSize({ width: 1440, height: 900 });
  const offset = () => ribbon.evaluate((el) => getComputedStyle(el).transform);
  const initial = await offset();
  await page.waitForTimeout(160);
  assert.notEqual(initial, await offset());
  await button("暂停背景动画").click();
  await page.locator(".login-backdrop.paused").waitFor();
  await ribbon.evaluate(async (el) => {
    const animation = el.getAnimations()[0];
    await animation.ready;
    if (animation.playState !== "paused") throw Error("动画未暂停");
  });
  const paused = await offset();
  await page.waitForTimeout(180);
  assert.equal(paused, await offset());
  await button("播放背景动画").click();
  await page.waitForTimeout(160);
  assert.notEqual(paused, await offset());
  await page.emulateMedia({ reducedMotion: "reduce" });
  assert(await button("暂停背景动画").isHidden());
  assert.equal(
    await ribbon.evaluate((el) => getComputedStyle(el).animationName),
    "none",
  );
  assert(!(await form.evaluate((el) => el.checkValidity())));
  const pass = page.locator('[autocomplete="current-password"]');
  await page.fill('[autocomplete="username"]', "admin");
  await pass.fill("example");
  await button("显示密码").click();
  assert.equal(await pass.getAttribute("type"), "text");
  await page.route(
    "**/auth/login",
    (route) =>
      route.fulfill({ status: 401, json: { message: "账号或密码错误" } }),
    { times: 1 },
  );
  await pass.press("Enter");
  await form.getByText("账号或密码错误").waitFor();
  await page.setViewportSize({ width: 800, height: 600 });
  await page.waitForFunction(
    () => {
      const illustration = document
        .querySelector(".login-cluster")
        .getBoundingClientRect();
      const card = document.querySelector(".loginbox").getBoundingClientRect();
      return illustration.height > 0 && illustration.bottom < card.top;
    },
    null,
    { timeout: 1500 },
  );
  await page.setViewportSize({ width: 1440, height: 900 });
  assert.equal(await pass.inputValue(), "");
  assert.equal(await pass.getAttribute("type"), "password");
  await pass.fill(process.env.LAB_PASS || "123456");
  await pass.press("Enter");
  await page.locator(".account-trigger").click();
  await button("退出登录").click();
  await form.waitFor();
  assert.equal(await pass.inputValue(), "");
  assert.deepEqual(errors, []);
  console.log(
    "登录布局通过，10 种尺寸、集群插画单侧展示及避让、动画暂停与恢复、减少动态效果、必填校验、密码显隐、模拟失败、回车登录及退出通过",
  );
} finally {
  await browser.close();
}
