import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import assert from "node:assert/strict";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1920, height: 940 } });
p.setDefaultTimeout(13000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
p.on("request", (r) => {
  if (r.url().includes("/clusters/") && r.method() !== "GET")
    errors.push(r.method() + " " + new URL(r.url()).pathname);
});
const button = (name) => p.getByRole("button", { name, exact: true }).first();
const click = (name) => button(name).click();
const snap = async (name) => {
  await p.mouse.move(1, 1);
  await p.waitForTimeout(220);
  if (process.env.SHOTS)
    await p.screenshot({
      path: process.env.SHOTS + "/" + name + ".png",
      animations: "disabled",
    });
};
const check = async (name, selector) => {
  await click(name);
  await p.locator(selector).first().waitFor();
  assert.equal(await button(name).getAttribute("aria-pressed"), "true");
  for (const width of [390, 768, 1280, 1440]) {
    await p.setViewportSize({ width, height: 900 });
    await p.waitForTimeout(80);
    assert(
      await p.evaluate(
        () =>
          document.body.scrollWidth <= innerWidth &&
          [
            ...document.querySelectorAll(
              ".setting-tabs button,.setting-row .link",
            ),
          ].every(
            (e) =>
              e.getBoundingClientRect().right <= innerWidth &&
              e.scrollWidth <= e.clientWidth + 1,
          ),
      ),
      name + " " + width,
    );
  }
  await snap(name);
  console.log("通过", name);
};
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill(
    "[autocomplete=current-password]",
    process.env.LAB_PASS || "123456",
  );
  await p.click("button.primary");
  await p.locator(".node-health").waitFor();
  for (const width of [1920, 1440, 1280, 1024]) {
    await p.setViewportSize({ width, height: 920 });
    await p.waitForTimeout(250);
    const ratio = await p.evaluate(
      () =>
        document.querySelector(".summary-aside").clientWidth /
        document.querySelector(".summary-grid").clientWidth,
    );
    assert(ratio < (width === 1024 ? 0.37 : width === 1280 ? 0.32 : 0.29));
    console.log(width, "右栏占比", Math.round(ratio * 1000) / 10 + "%");
    if (width === 1920) await snap("集群总览");
  }
  await navigate(p, "集群管理");
  await check("集群列表", ".settings-page table");
  await click("接入集群");
  await p.getByLabel("FE 审计日志位置").waitFor();
  await snap("接入集群");
  await p.keyboard.press("Escape");
  await p.locator(".dialog").waitFor({ state: "hidden" });
  await check("高级设置", ".settings-list");
  assert.equal(await p.locator(".settings-list button").count(), 4);
  for (const name of ["采集配置", "采样与变更", "凭据管理", "保留策略"]) {
    await click(name);
    const dlg = p.getByRole("dialog").last();
    await dlg.waitFor();
    await p.keyboard.press("Escape");
    await dlg.waitFor({ state: "hidden" });
    console.log("通过弹窗", name);
  }
  await check("采集状态", ".collection tbody tr");
  await click("采集统计");
  await click("收起统计");
  await check("集群节点", ".inventory tbody tr");
  await check("元数据库", ".capacity .stats");
  await click("各表明细");
  await click("收起明细");
  await check("连通记录", "#runtime-records table");
  await click("刷新记录");
  await p.locator("#runtime-records table").waitFor();
  await navigate(p, "钉钉机器人");
  await check("机器人配置", ".edit-robot");
  await p.locator(".edit-robot").click();
  await p.getByLabel("Webhook 地址").waitFor();
  await snap("机器人弹窗");
  await p.keyboard.press("Escape");
  assert.doesNotMatch(
    await p.locator(".robot-page").innerText(),
    /预览|慢查询|运维结果/,
  );
  await check("最近通知", ".robot-page .test-tools");
  await click("查看通知记录");
  await p.locator(".workspace[aria-label=通知记录]").waitFor();
  assert.deepEqual(errors, []);
  console.log("通过分组、配置、记录跳转和只读检查");
} finally {
  await b.close();
}
