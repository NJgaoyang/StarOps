import { navigate } from "./navigate.mjs";
import { preview } from "./preview.mjs";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
const b = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await b.newPage({ viewport: { width: 1440, height: 900 } });
p.setDefaultTimeout(8000);
const issues = [];
p.on("pageerror", (e) => issues.push(e.message));
const snap = async (n) => {
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/" + n + ".png" });
};
try {
  await preview(p);
  await p.goto(
    origin +
      (process.env.CLUSTER_ID
        ? "/#/c/" + process.env.CLUSTER_ID + "/overview"
        : ""),
  );
  await p.locator(".login-cluster").waitFor();
  await snap("login");
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await p.locator(".kpi").first().waitFor();
  for (const t of ["集群操作", "启动", "停止", "重启", "滚动重启"])
    assert.equal(
      await p.locator(".workspace").getByText(t, { exact: true }).count(),
      0,
    );
  const nav = async (n) => navigate(p, n);
  await nav("运维任务");
  await p.getByRole("button", { name: "集群操作", exact: true }).waitFor();
  await p
    .locator(".workspace")
    .getByRole("button", { name: "滚动重启", exact: true })
    .waitFor();
  await nav("钉钉机器人");
  const dialog = p.locator(".robot-page");
  await dialog.locator(".edit-robot").click();
  const d = p.locator(".dialog");
  await d.getByLabel("Webhook 地址").waitFor();
  assert.doesNotMatch(
    await d.innerText(),
    /预览|慢查询|数据导入|物化视图|运维结果|提醒所有人|合并间隔/,
  );
  assert.deepEqual(
    await d
      .getByRole("group", { name: "通知主题" })
      .locator("label")
      .allInnerTexts(),
    ["节点状态", "资源使用"],
  );
  await d.getByRole("switch", { name: "启用通知" }).waitFor();
  await snap("notification");
  await d.getByRole("button", { name: "取消" }).click();
  await d.waitFor({ state: "hidden" });
  console.log("通过 总览、运维入口、机器人主题与开关");
  const hints = p.waitForResponse((r) => r.url().endsWith("/desk/hints"));
  await navigate(p, "SQL 编辑器");
  const rows = (await (await hints).json()).items;
  assert(rows.some((r) => r.object === "activity" && r.name === "event_time"));
  await p.locator(".cm-content").click();
  const type = async (text) => p.keyboard.type(text, { delay: 35 });
  const complete = async (label, key = "Tab") => {
    await p
      .locator(
        ".cm-tooltip-autocomplete li[aria-selected=true] .cm-completionLabel",
      )
      .getByText(label, { exact: true })
      .or(
        p
          .locator(
            ".cm-tooltip-autocomplete li[aria-selected=true] .cm-completionLabel",
          )
          .filter({ hasText: new RegExp("^" + label + "$") }),
      )
      .first()
      .waitFor();
    await p.waitForTimeout(130);
    await p.keyboard.press(key);
  };
  await type("sel");
  await complete("SELECT");
  await type(" event_t");
  await complete("event_time", "Enter");
  await type("\nFROM act");
  await complete("activity");
  await p.keyboard.press("Control+Enter");
  await p.getByText("执行完成", { exact: false }).first().waitFor();
  await p.locator(".query-result td").first().waitFor();
  await snap("editor");
  await type("\nORDER BY eve");
  await p.locator(".cm-tooltip-autocomplete").waitFor();
  await snap("hint");
  await p.keyboard.press("Escape");
  await p.locator("[title=新建查询]").click();
  await p.locator(".cm-placeholder").waitFor();
  await type("SELECT cou");
  await complete("COUNT");
  await type("*");
  await p.keyboard.press("End");
  await type(" FROM activity");
  await p.locator(".query-tools button.primary").click();
  await p.locator(".query-result td").first().waitFor();
  await p.locator(".query-files button").first().click();
  assert((await p.locator(".cm-content").innerText()).includes("ORDER BY eve"));
  await p.locator("[title=全屏]").click();
  await p.keyboard.press("Escape");
  await navigate(p, "变更执行");
  await p.locator(".fleet").first().waitFor();
  await snap("fleet");
  for (const width of [1100, 390]) {
    await p.setViewportSize({ width, height: 850 });
    assert(
      await p.evaluate(() => document.body.scrollWidth <= window.innerWidth),
    );
  }
  await p.locator(".account-trigger").click();
  await p.click('[title="退出登录"]');
  await p.locator("[autocomplete=username]").waitFor();
  assert.deepEqual(issues, []);
  console.log(
    "PASS login, editor, keyword, column, table, function, Ctrl+Enter, result, drafts, fullscreen, changes, responsive",
  );
} catch (e) {
  console.log(issues);
  await snap("failure");
  throw e;
} finally {
  await b.close();
}
