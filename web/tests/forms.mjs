import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin, client, labHost } from "../../tests/api.mjs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const page = await browser.newPage({ viewport: { width: 1920, height: 911 } });
page.setDefaultTimeout(9000);
await preview(page);
const errors = [];
page.on("pageerror", (e) => errors.push(e.message));
import { mkdirSync, writeFileSync } from "node:fs";
const sample = origin === "http://127.0.0.1:18181";
const out = process.env.SHOTS;
const p = page,
  dlg = p.locator(".dialog"),
  main = p.locator(".workspace"),
  box = p.locator(".el-message-box:visible"),
  pop = p.locator(".el-popover:visible");
const wait = (ms) => p.waitForTimeout(ms);
const button = (n, scope = main) =>
  scope.getByRole("button", { name: n, exact: true }).first();
const click = (n, scope) => button(n, scope).click();
const nav = async (n) => {
  await navigate(p, n);
  await p
    .locator('.workspace[aria-label="' + n + '"] .panel')
    .first()
    .waitFor();
  await wait(200);
};
const widths = (process.env.WIDTHS || "1440,1024,768,390")
    .split(",")
    .map(Number),
  results = [];
p.setDefaultTimeout(12000);
async function measure(name, root = dlg, sizes = widths) {
  await root.waitFor();
  await wait(190);
  if (root === dlg)
    await dlg.getByText("正在读取…").waitFor({ state: "hidden" });
  for (const width of sizes) {
    await p.setViewportSize({
      width,
      height: width === 390 ? 720 : width === 1024 ? 620 : 880,
    });
    await wait(87);
    const issues = await root.evaluate((el) => {
      const problems = [],
        rect = (x) => x.getBoundingClientRect(),
        r = rect(el);
      if (
        r.x < -1 ||
        r.right > innerWidth + 1 ||
        (r.y < -1 && el.matches(".dialog,.el-popover,.el-message-box")) ||
        (el.matches(".dialog,.el-popover,.el-message-box") &&
          r.bottom > innerHeight + 1)
      )
        problems.push("边界 " + [r.x, r.y, r.width, r.height].map(Math.round));
      for (const child of [
        el,
        ...el.querySelectorAll(
          ".content,form,fieldset,.foot,.pair,.field-stack,.tools,.rule-fields,.line,.form-row,.choices",
        ),
      ]) {
        if (child.scrollWidth > child.clientWidth + 3)
          problems.push(
            "横向溢出 " +
              child.className +
              " " +
              (child.scrollWidth - child.clientWidth),
          );
      }
      const footer = el.querySelector(".foot");
      if (footer) {
        const a = footer.querySelector(".primary"),
          b = footer.querySelector(".btn");
        if (
          a &&
          b &&
          (Math.abs(rect(a).top - rect(b).top) > 2 ||
            rect(a).left < rect(b).right + 6)
        )
          problems.push("底部按钮错位");
        if (Math.abs(rect(footer).bottom - r.bottom) > 2) problems.push("底栏");
      }
      for (const c of el.querySelectorAll("button,select,input,textarea")) {
        if (!rect(c).width || c.closest("tbody,.scroll,.branches")) continue;
        if (rect(c).right > r.right + 2 || rect(c).left < r.left - 2)
          problems.push("控件越界 " + (c.placeholder || c.className));
        if (c.matches("button") && c.scrollWidth > c.clientWidth + 3)
          problems.push("截断 " + c.textContent.trim().slice(0, 10));
      }
      return problems;
    });
    results.push({ name, width, issues });
    if (issues.length) errors.push([name, width, ...issues]);
    if (out && [390, 1440].includes(width)) {
      mkdirSync(out + "/" + width, { recursive: true });
      await root.screenshot({
        path: out + "/" + width + "/" + name + ".png",
        animations: "disabled",
      });
    }
  }
  console.log(
    name,
    results
      .slice(-sizes.length)
      .flatMap((v) => v.issues)
      .join(",") || "OK",
  );
  if (name !== "时间选择器")
    await p.setViewportSize({ width: 1440, height: 880 });
  await wait(90);
}
async function dismiss() {
  await p.keyboard.press("Escape");
  await wait(110);
  if (await box.count()) {
    await measure("放弃更改", box);
    await click("确认", box);
  }
  await dlg.waitFor({ state: "hidden" });
}
async function check(n, title = n, scope = main) {
  await click(n, scope);
  await measure(title);
  await dismiss();
}
async function popup(n, title = n) {
  await click(n);
  await measure(title, pop);
  await click(n);
  await pop.waitFor({ state: "hidden" });
}
try {
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await main.locator(".kpi").first().waitFor();
  if (process.env.GROUP === "confirmations") {
    await nav("告警策略");
    await click("设置静默");
    const fields = dlg.locator("input[type=datetime-local]");
    const localDate = (i) => {
      const d = new Date(Date.now() + i * 3600000);
      return new Date(d.getTime() - d.getTimezoneOffset() * 60000)
        .toISOString()
        .slice(0, 16);
    };
    await fields.nth(0).fill(localDate(1));
    await fields.nth(1).fill(localDate(2));
    await measure("静默时段");
    await click("保存", dlg);
    await measure("静默确认", box);
    await click("取消", box);
    await wait(450);
    await dismiss();
    await nav("健康巡检");
    await click("自定义检查");
    await click("试跑", dlg);
    await click("提交审批", dlg);
    await measure("检查模板确认", box);
    await click("取消", box);
    await wait(450);
    await dismiss();
    await nav("钉钉机器人");
    await main.locator(".edit-robot").click();
    const robot = dlg;
    const mode = robot.getByLabel("安全设置");
    for (const m of ["SIGNED", "KEYWORD", "NONE"]) {
      await mode.selectOption(m);
      await measure("通知-" + m, robot);
    }
    await dismiss();
    await nav("节点管理");
    await click("滚动重启");
    await dlg
      .locator("label")
      .filter({ hasText: "操作原因" })
      .locator("input")
      .fill("只读检查表单布局");
    await click("执行预检", dlg);
    await button("返回修改", dlg).waitFor();
    await measure("预检报告", dlg);
    await click("返回修改", dlg);
    await button("执行预检", dlg).waitFor();
    await dismiss();
    await nav("集群管理");
    assert.equal(await p.getByText("自动装机", { exact: true }).count(), 0);
    await p
      .getByRole("button", { name: "移除接入", exact: true })
      .first()
      .click();
    await measure("移除接入");
    await dismiss();
    await navigate(p, "SQL 编辑器");
    await p.locator(".cm-content").waitFor();
    await p.locator(".close-tab").first().click();
    await measure("关闭查询", box);
    await click("取消", box);
  } else if (process.env.GROUP === "calendar") {
    const range = p.getByLabel("时间范围", { exact: true });
    for (const width of widths) {
      await p.setViewportSize({
        width,
        height: width === 390 ? 720 : width === 1024 ? 620 : 880,
      });
      await range.selectOption("custom");
      await wait(220);
      await p.locator(".el-date-editor input").first().click();
      const picker = p.locator(".range-window:visible .el-date-range-picker");
      await wait(450);
      if (!(await picker.isVisible()))
        await p.locator(".el-date-editor input").first().click();
      await picker.waitFor();
      await measure("时间选择器", picker, [width]);
      const days = picker.locator(
        "td.available:not(.next-month):not(.prev-month)",
      );
      await days.nth(0).click();
      await days.nth(1).click();
      await picker.locator(".el-picker-panel__footer button").last().click();
      await picker.waitFor({ state: "hidden" });
      assert(await p.locator(".el-date-editor input").first().inputValue());
      await range.selectOption("3600");
    }
    await p.setViewportSize({ width: 1440, height: 880 });
    await navigate(p, "SQL 编辑器");
    await p.locator(".cm-content").waitFor();
    for (const width of widths) {
      await p.setViewportSize({
        width,
        height: width === 390 ? 720 : width === 1024 ? 620 : 880,
      });
      await wait(160);
      if (width <= 1000) await p.locator(".schema-open").click();
      await measure("库表目录", p.locator(".schema"), [width]);
    }
    await p.setViewportSize({ width: 390, height: 720 });
    await wait(210);
    await p.locator(".schema-open").click();
    await p.getByLabel("搜索库、表或字段").focus();
    await p.keyboard.press("Escape");
    await p.locator(".schema-open").waitFor();
  } else if (process.env.GROUP === "accounts") {
    const admin = client();
    await admin.login("123456");
    const name = "qa_layout_" + Date.now();
    const u = await admin("/users", {
      username: name,
      displayName: "表单验证",
      role: "USER",
      enabled: true,
      initialPassword: crypto.randomUUID(),
    });
    try {
      await nav("用户与权限");
      await p.getByLabel("搜索用户").fill(name);
      await click("查询");
      const row = main.locator("tbody tr").filter({ hasText: name });
      await row.waitFor();
      for (const item of ["编辑", "重置密码", "删除"])
        await check(item, "用户" + item, row);
      await click("停用", row);
      await measure("停用确认", box);
      await click("取消", box);
      await click("权限设置", row);
      await click("只读监控", dlg);
      await measure("权限设置");
      await click("预览变更", dlg);
      await dlg.getByText("确认授权变更", { exact: true }).waitFor();
      await measure("授权预览");
      await click("返回修改", dlg);
      await dismiss();
    } finally {
      await admin("/users/" + u.id, null, "DELETE");
    }
  } else if (["fleet", "simulation"].includes(process.env.GROUP)) {
    if (process.env.GROUP === "simulation") {
      assert(sample);
      await p.route("**/api/v1/fleet", (route) =>
        route.fulfill({
          json: {
            jobs: [],
            sites: [
              {
                clusterId: "1",
                site: "演示目标",
                seed: "192.0.2.1:9030",
                versions: ["3.3.22"],
                actions: [
                  "UPGRADE",
                  "ADD_BE",
                  "REMOVE_BE",
                  "ADD_OBSERVER",
                  "REMOVE_OBSERVER",
                ],
              },
            ],
          },
        }),
      );
    }
    await nav("变更执行");
    await click("新建变更");
    const panel = dlg;
    const site = panel.locator("select").first(),
      action = panel.locator("select").nth(1);
    const options = (x) =>
      x
        .locator("option")
        .evaluateAll((list) => list.map((item) => item.value).filter(Boolean));
    const tested = new Set();
    for (const v of await options(site)) {
      await site.selectOption(v);
      for (const a of await options(action)) {
        if (tested.has(a)) continue;
        await action.selectOption(a);
        tested.add(a);
        await measure("变更-" + a, dlg);
      }
    }
    assert(tested.size > 0);
    console.log("可用变更表单", tested.size);
  } else if (sample) {
    await nav("节点管理");
    await click("日志");
    await measure("节点日志");
    await click("刷新", dlg);
    await wait(200);
    await dismiss();
    await nav("告警中心");
    const close = main
      .locator("tbody")
      .getByRole("button", { name: "关闭", exact: true })
      .first();
    if (await close.count()) {
      await close.click();
      await box.locator("input").fill(" ");
      await click("确认", box);
      await box.getByText("请输入 1 至 240 个字符").waitFor();
      await measure("告警关闭说明", box);
      await click("取消", box);
    }
    for (const [n, b, t] of [
      ["SQL 分析", "详情", "SQL 执行详情"],
      ["告警中心", "查看现场", "告警详情"],
      ["物化视图", "详情", "物化视图"],
      ["运维任务", "详情", "运维任务"],
      ["存储分析", "查看分区", "分区明细"],
      ["健康巡检", "详情", "巡检报告"],
    ]) {
      await nav(n);
      await check(b, t);
    }
  } else {
    if (process.env.GROUP !== "settings") {
      await p.locator(".account-trigger").click();
      await p.locator('[title="修改密码"]').click();
      await measure("修改密码");
      await p.keyboard.press("Tab");
      assert(await dlg.evaluate((el) => el.contains(document.activeElement)));
      await dismiss();
      await click("指标详情");
      await measure("指标详情");
      await dismiss();
      await nav("节点管理");
      await check("自选列");
      await click("详情");
      await measure("节点详情");
      if (await button("核验并批准资产", dlg).count()) {
        await click("核验并批准资产", dlg);
        await box.locator("input").fill("!");
        await click("确认", box);
        await box.getByText(/请输入 1 至 64/).waitFor();
        await measure("资产证据别名", box);
        await click("取消", box);
        await wait(400);
        await dlg.waitFor();
      }
      await dismiss();
      for (const b of ["日志", "SSH", "运维", "滚动重启"])
        await check(b, "节点" + b);
      await main.getByLabel("全选本页").check();
      await check("批量 SSH");
      await nav("自定义看板");
      await check("配置看板");
      await nav("存储分析");
      await check("容量预测与缩容影响");
      if (await button("查看分区").count()) await check("查看分区");
      await nav("SQL 分析");
      await check("自选列与视图");
      await click("更多筛选");
      await measure("更多筛选", main.locator("form.filter"));
      await nav("运维任务");
      await check("引擎升级预检");
      await check("集群操作");
      for (const n of ["日志中心", "诊断中心"]) {
        await nav(n);
        await popup("选择节点", n + "选节点");
      }
      await nav("健康巡检");
      await check("详情", "巡检报告");
      await check("配置计划", "巡检计划");
      await check("自定义检查");
      await nav("告警策略");
      await check("基础阈值");
      await check("新增告警规则");
      await main
        .locator("button.edit-rule[data-instant=false]")
        .first()
        .click();
      await measure("规则试算");
      await dismiss();
      await main.locator("button.edit-rule[data-instant=true]").first().click();
      await measure("即时告警");
      await dismiss();
      await nav("钉钉机器人");
      await measure("钉钉机器人", main.locator(".robot-page"));
      await main.locator(".edit-robot").click();
      await measure("机器人配置");
      await dismiss();
    }
    if (process.env.GROUP !== "dialogs") {
      await nav("集群管理");
      await click("接入集群");
      await measure("接入集群");
      await dlg.getByLabel("集群名称", { exact: true }).fill("布局验证");
      await dlg.locator("summary").getByText("高级选项").click();
      await dlg.getByLabel("集群标识", { exact: true }).fill("layout_185");
      await measure("账号密码");
      await dlg.getByLabel("接入方式").selectOption("alias");
      await measure("已有凭据");
      await dlg.getByLabel("接入方式").selectOption("register");
      await dlg.getByPlaceholder("host:9030").fill(`${labHost()}:9030`);
      await measure("核对接入");
      await dismiss();
      await nav("用户与权限");
      await check("新增用户");
      await nav("操作审计");
      await check("详情", "审计详情");
      await nav("集群管理");
      await click("高级设置");
      for (const b of ["凭据管理", "采样与变更", "采集配置", "保留策略"])
        await check(b);
    }
  }
} finally {
  if (out) {
    mkdirSync(out, { recursive: true });
    writeFileSync(
      out + "/checks.json",
      JSON.stringify({ errors, results }, null, 2),
    );
  }
  await browser.close();
}
assert.deepEqual(errors, []);
assert.deepEqual(
  results.filter((row) => row.issues.length),
  [],
);
