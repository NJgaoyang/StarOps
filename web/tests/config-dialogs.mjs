import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin, call } from "../../tests/api.mjs";
import { preview } from "./preview.mjs";
assert.equal(origin, "http://127.0.0.1:18181");
await call.login("123456");
const api = (path) => call("/clusters/1/" + path);
assert.equal((await api("nav")).cluster.environment, "MOCK");
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(9000);
const errors = [];
p.on("pageerror", (e) => errors.push(e.message));
const d = p.locator(".dialog"),
  box = p.locator(".el-message-box:visible");
const btn = (n, root = p) =>
  root.getByRole("button", { name: n, exact: true }).first();
const click = (n, root) => btn(n, root).click();
const nav = (n) => navigate(p, n);
const closed = () => d.waitFor({ state: "detached" });
const confirm = async (n = "确认") => {
  await click(n, box);
  await p.locator(".el-message-box").waitFor({ state: "detached" });
};
const save = async (n = "保存") => {
  await click(n, d);
  await closed();
};
const number = d.locator("input[type=number]").first();
try {
  await preview(p);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await p.locator(".kpi").first().waitFor();
  await nav("告警策略");
  await p.locator("button.edit-rule[data-instant=false]").first().click();
  const old = await number.inputValue(),
    v = old === "77" ? "78" : "77";
  await number.fill(v);
  await p.setViewportSize({ width: 390, height: 660 });
  await p.keyboard.press("Escape");
  await confirm("取消");
  assert.equal(await number.inputValue(), v);
  await p.mouse.click(2, 2);
  await confirm();
  await closed();
  await p.setViewportSize({ width: 1440, height: 900 });
  await p.locator("button.edit-rule[data-instant=false]").first().click();
  assert.equal(await number.inputValue(), old);
  await number.fill(v);
  await click("历史试算", d);
  await d.getByText("预计恢复").waitFor();
  await number.fill(old);
  assert.equal(await d.getByText("预计恢复").count(), 0);
  await number.fill(v);
  await save();
  await p.locator("button.edit-rule[data-instant=false]").first().click();
  assert.equal(await number.inputValue(), v);
  await number.fill(old);
  await save();
  console.log("通过 告警草稿、关闭保护、试算失效、保存回读及恢复");
  await click("设置静默");
  const t = (i) => {
    const dt = new Date(Date.now() + i * 3600000);
    return new Date(dt.getTime() - dt.getTimezoneOffset() * 60000)
      .toISOString()
      .slice(0, 16);
  };
  const from = t(1),
    to = t(2),
    f = d.locator("input");
  await f.first().fill(from);
  await f.last().fill(t(180));
  await click("保存", d);
  await d.getByRole("alert").waitFor();
  await f.last().fill(to);
  await click("保存", d);
  await confirm();
  await closed();
  await click("设置静默");
  assert.equal(await f.last().inputValue(), to);
  await click("取消", d);
  await click("解除静默");
  await confirm();
  assert.equal((await api("desk/silence")).to, 0);
  console.log("通过 静默时长校验、二次确认、时间回填、解除");
  await nav("健康巡检");
  await click("配置计划");
  await number.fill("137");
  await d.getByRole("checkbox").check();
  await save();
  await click("配置计划");
  assert.equal(await number.inputValue(), "137");
  await d.getByRole("checkbox").uncheck();
  await save();
  assert.equal((await api("desk/check")).enabled, false);
  await click("自定义检查");
  assert(await btn("提交审批", d).isDisabled());
  await click("试跑", d);
  await d.getByText("试跑项").waitFor();
  await number.fill("76");
  assert(await btn("提交审批", d).isDisabled());
  await click("试跑", d);
  await click("提交审批", d);
  await confirm();
  await closed();
  await click("停用并撤回");
  await confirm();
  console.log("通过 巡检启停、试跑、修改后重新试跑、提交与撤回");
  await nav("自定义看板");
  await click("配置看板");
  await d.locator("select").last().selectOption("21600");
  while (await d.locator("input:checked").count())
    await d.locator("input:checked").first().uncheck();
  assert(await btn("应用并保存", d).isDisabled());
  await d.getByRole("checkbox").first().check();
  await save("应用并保存");
  await nav("SQL 分析");
  await click("自选列与视图");
  await d.getByRole("textbox").fill("本机视图");
  await save();
  await click("自选列与视图");
  await click("删除视图 本机视图", d);
  await click("取消", d);
  await confirm();
  await closed();
  await click("自选列与视图");
  await click("删除视图 本机视图", d);
  await save();
  await click("自选列与视图");
  assert.equal(await d.locator(".saved-views").count(), 0);
  await click("取消", d);
  await nav("自定义看板");
  await click("配置看板");
  assert.equal(await d.locator("select").last().inputValue(), "21600");
  assert.equal(await d.locator("input:checked").count(), 1);
  await click("取消", d);
  console.log("通过 看板指标、时间窗及视图保存、删除、取消");
  await p.route("**/api/v1/fleet", (r) =>
    r.fulfill({
      json: {
        jobs: [],
        sites: [
          {
            site: "演示",
            seed: "192.0.2.1:9030",
            actions: ["ADD_BE"],
            clusterId: "1",
          },
        ],
      },
    }),
  );
  let runs = 0;
  await p.route("**/api/v1/fleet/plan", (r) =>
    r.fulfill({
      json: {
        id: 13,
        summary: "测试确认",
        confirmation: "ADD_BE",
        steps: ["检查"],
        state: "DRAFT",
        expires: new Date(Date.now() + 60000).toISOString(),
      },
    }),
  );
  await p.route("**/api/v1/fleet/execute", async (r) => {
    runs++;
    assert.equal(r.request().postDataJSON().confirmation, "ADD_BE");
    await r.fulfill({ json: { id: 13 } });
  });
  await nav("存储分析");
  await click("容量预测与缩容影响");
  await click("新建扩容计划", d);
  await d.locator("input").fill("192.0.2.22");
  await click("生成执行计划", d);
  await d.locator(".review").waitFor();
  await d.locator("input").fill("错误");
  assert(await btn("确认执行", d).isDisabled());
  await click("返回修改", d);
  assert.equal(await d.locator("input").inputValue(), "192.0.2.22");
  await click("生成执行计划", d);
  await d.locator(".review input").fill("ADD_BE");
  await p.keyboard.press("Enter");
  await p.waitForTimeout(250);
  assert.equal(runs, 0);
  await save("确认执行");
  assert.equal(runs, 1);
  console.log("通过 模拟变更跳转、计划回退、口令防误操作、执行确认");
  assert.deepEqual(errors, []);
} finally {
  await b.close();
}
