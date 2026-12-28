import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin, call } from "../../tests/api.mjs";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(9000);
let failures = [];
p.on("pageerror", (e) => failures.push(e.message));
const button = (name) => p.getByRole("button", { name, exact: true });
const menu = (title) => navigate(p, title);
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await menu("集群管理");
  const open = button("连通记录"),
    close = button("集群列表");
  const table = p.locator("#runtime-records table");
  await open.waitFor();
  assert.equal(await open.getAttribute("aria-pressed"), "false");
  for (const width of [1440, 390]) {
    await p.setViewportSize({ width, height: 850 });
    await open.click();
    await table.getByText("MySQL", { exact: true }).first().waitFor();
    assert.equal(await open.getAttribute("aria-pressed"), "true");
    await close.press("Enter");
    await table.waitFor({ state: "detached" });
  }
  await p.setViewportSize({ width: 1440, height: 900 });
  let release;
  const slow = new Promise((r) => (release = r));
  await p.route(
    "**/desk/runtime",
    async (r) => {
      await slow;
      await r.fulfill({ json: { items: [{ source: "过期响应" }] } });
    },
    { times: 1 },
  );
  await open.click();
  await p.getByText("正在加载记录…").waitFor();
  await close.click();
  await open.click();
  await table.getByText("MySQL", { exact: true }).first().waitFor();
  release();
  await p.waitForTimeout(350);
  assert(!(await p.getByText("过期响应").count()));
  await close.click();
  console.log("PASS 记录收起、再次展开、键盘和慢响应");
  await menu("告警中心");
  await p.locator(".list-tools").getByText("钉钉机器人").click();
  const robot = p.locator(".robot-page");
  await robot.waitFor();
  assert(!/凭据|凭证/.test(await robot.textContent()));
  assert.doesNotMatch(await robot.innerText(), /预览|测试通知/);
  const edit = () => robot.locator(".edit-robot").click();
  await edit();
  const dlg = p.locator(".dialog");
  const input = dlg.getByLabel("Webhook 地址");
  await input.fill("https://example.com/not-dingtalk");
  await dlg.getByRole("alert").waitFor();
  await input.clear();
  await button("取消").click();
  await dlg.waitFor({ state: "hidden" });
  if (origin === "http://127.0.0.1:18181") {
    await call.login("123456");
    const api = (path, ...a) => call("/clusters/1/" + path, ...a);
    assert.equal((await api("dingtalk")).outboundEnabled, false);
    const token = "QAonly" + crypto.randomUUID().replaceAll("-", "");
    const url = "https://oapi.dingtalk.com/robot/send?access_token=" + token;
    const sign = "SEC" + crypto.randomUUID();
    const save = async () => {
      const res = p.waitForResponse(
        (r) => r.request().method() === "PUT" && r.url().endsWith("/dingtalk"),
      );
      await button("保存配置").click();
      const result = await res;
      const s = await result.text();
      assert(!s.includes(token) && !s.includes(sign));
      assert.equal(result.status(), 200, s.slice(0, 80));
      await dlg.waitFor({ state: "hidden" });
      return JSON.parse(s);
    };
    if (await button("移除机器人").count()) {
      await button("移除机器人").click();
      await button("确认").click();
      await button("移除机器人").waitFor({ state: "detached" });
    }
    await edit();
    await input.fill(url);
    const modalSwitch = dlg.getByRole("switch", { name: "启用通知" });
    const listSwitch = robot.getByRole("switch", { name: "启用通知" });
    assert.equal(await modalSwitch.getAttribute("aria-checked"), "true");
    let state = await save();
    assert(state.webhookConfigured && state.enabled);
    await edit();
    assert.equal(await modalSwitch.getAttribute("aria-checked"), "true");
    await modalSwitch.click();
    await dlg.getByLabel("机器人名称").fill("值班群");
    state = await save();
    assert(
      state.webhookConfigured && state.name === "值班群" && !state.enabled,
    );
    assert.equal(await listSwitch.getAttribute("aria-checked"), "false");
    assert(await button("发送测试").isDisabled());
    for (const enabled of [true, false, true]) {
      const request = p.waitForResponse(
        (r) => r.request().method() === "PUT" && r.url().endsWith("/dingtalk"),
      );
      await listSwitch.click();
      const update = await (await request).json();
      assert.equal(update.enabled, enabled);
      assert.deepEqual(update.topics, ["NODE", "RESOURCE"]);
      assert(!("slowThresholdMs" in update));
      assert.equal((await api("dingtalk")).enabled, enabled);
      assert.equal(
        await listSwitch.getAttribute("aria-checked"),
        String(enabled),
      );
    }
    if (process.env.SHOTS)
      await p.screenshot({ path: process.env.SHOTS + "/robot.png" });
    console.log("通过 新建默认开启、编辑开关、列表即时保存与回读");
    await edit();
    await dlg.getByLabel("安全设置").selectOption("SIGNED");
    await dlg.getByLabel("加签密钥").fill(sign);
    state = await save();
    assert.equal(state.authMode, "SIGNED");
    const view = await api("dingtalk");
    assert(
      !JSON.stringify(view).includes(token) &&
        !JSON.stringify(view).includes(sign),
    );
    const {
      secretConfigured,
      webhookConfigured,
      outboundEnabled,
      keywordMasked,
      ...draft
    } = view;
    await api(
      "dingtalk",
      { ...draft, webhook: "https://example.com/robot/send?access_token=test" },
      "PUT",
      422,
    );
    const test = await api("dingtalk/test", {
      channelVersion: view.version,
      sampleTopic: "NODE",
    });
    assert.equal(test.state, "SKIPPED");
    await edit();
    await dlg.getByLabel("安全设置").selectOption("KEYWORD");
    await dlg.getByLabel("关键词").fill("巡检");
    state = await save();
    assert.equal(state.keywordMasked, "已设置");
    await button("移除机器人").click();
    await button("确认").click();
    await button("移除机器人").waitFor({ state: "detached" });
    assert.equal((await api("dingtalk")).secretConfigured, false);
    console.log(
      "PASS Webhook 保存、保留、加签、隐藏、关键词、非法地址拦截、移除",
    );
  }
  assert.deepEqual(failures, []);
  console.log("PASS 告警入口、移除预览、地址检查");
} finally {
  await b.close();
}
