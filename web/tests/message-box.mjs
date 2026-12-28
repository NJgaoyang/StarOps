import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import assert from "node:assert/strict";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await browser.newPage({ viewport: { width: 1920, height: 911 } });
p.setDefaultTimeout(12000);
const errors = [],
  writes = [];
p.on("pageerror", (e) => errors.push(e.message));
let mentionPolicy = "ALWAYS";
try {
  await p.route(origin + "/**", (route) => {
    const req = route.request();
    const path = new URL(req.url()).pathname;
    if (path.includes("/dingtalk") && req.method() !== "GET") {
      writes.push(path);
      return route.abort();
    }
    if (path.endsWith("/dingtalk") && !process.env.USE_SAVED) {
      return route.fulfill({
        json: {
          name: "运维通知",
          enabled: true,
          secretConfigured: true,
          webhookConfigured: true,
          outboundEnabled: true,
          version: 1,
          topics: ["NODE", "RESOURCE"],
          levels: ["CRITICAL", "WARNING"],
          provider: "WEBHOOK",
          authMode: "KEYWORD",
          keywordMasked: "已设置",
          mergeSec: 300,
          mentionPolicy,
        },
      });
    }
    return route.continue();
  });
  await preview(p);
  await p.goto(origin + "/#/c/1/channels");
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  const btn = p.getByRole("button", { name: "发送测试", exact: true });
  await p
    .locator('nav button[title="钉钉机器人"]')
    .waitFor({ state: "attached" });
  if (!p.url().endsWith("/channels")) await navigate(p, "钉钉机器人");
  await btn.waitFor();
  const robot = p.locator(".robot-page");
  assert.doesNotMatch(await robot.innerText(), /@所有人|提醒所有人|合并间隔/);
  const box = p.locator(".el-message-box");
  for (const [width, height, close] of [
    [1920, 911, "cancel"],
    [1280, 768, "escape"],
    [390, 844, "close"],
    [320, 568, "cancel"],
    [844, 320, "escape"],
  ]) {
    await p.setViewportSize({ width, height });
    await btn.click();
    await box.waitFor();
    await p.waitForTimeout(350);
    const metrics = await box.evaluate((el) => {
      const rect = el.getBoundingClientRect();
      return {
        w: rect.width,
        h: rect.height,
        x: rect.x,
        y: rect.y,
        over: el.scrollWidth - el.clientWidth,
      };
    });
    console.log(width, metrics);
    if (process.env.SHOTS)
      await box.screenshot({ path: process.env.SHOTS + "/" + width + ".png" });
    if (!process.env.BASELINE) {
      assert.equal(metrics.w, Math.min(440, width - 32));
      assert(
        metrics.over <= 1 &&
          metrics.y >= 14 &&
          Math.abs(metrics.x * 2 + metrics.w - width) < 3,
      );
      assert(Math.abs(metrics.y * 2 + metrics.h - height) < 4);
      await box.getByText("发送钉钉测试通知", { exact: true }).waitFor();
      assert.doesNotMatch(await box.innerText(), /@|所有人/);
      if (!process.env.USE_SAVED)
        assert.match(
          await box.innerText(),
          /运维通知[\s\S]+节点状态[\s\S]+测试通知/,
        );
    }
    if (close === "cancel")
      await box.getByRole("button", { name: "取消", exact: true }).click();
    else if (close === "escape") await p.keyboard.press("Escape");
    else await box.locator(".el-message-box__headerbtn").click();
    await box.waitFor({ state: "hidden" });
    if (process.env.BASELINE) break;
  }
  if (!process.env.BASELINE && !process.env.USE_SAVED) {
    mentionPolicy = "SEVERE";
    await p.reload();
    await btn.click();
    await box.getByText("发送钉钉测试通知", { exact: true }).waitFor();
    assert.doesNotMatch(await box.innerText(), /@|所有人/);
    await p.keyboard.press("Escape");
    await box.waitFor({ state: "hidden" });
  }
  assert.deepEqual(errors, []);
  assert.deepEqual(writes, []);
  console.log("PASS 未发起钉钉写请求");
} finally {
  await browser.close();
}
