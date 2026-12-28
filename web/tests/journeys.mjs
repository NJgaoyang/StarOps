import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { origin, call } from "../../tests/api.mjs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18181");
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
await call.login("123456");
const cases = {};
let page;
const el = (s) => page.locator(s),
  wait = (s) => el(s).first().waitFor(),
  click = (s) => el(s).first().click(),
  text = (s) => el(s).first().innerText(),
  count = (s) => el(s).count(),
  btn = (name, root = "body") =>
    el(root).getByRole("button", { name, exact: true }).first(),
  nav = (name) => navigate(page, name),
  esc = () => page.keyboard.press("Escape");
async function login() {
  await page.goto(origin);
  await page.fill("input[autocomplete=username]", "admin");
  await page.fill("input[autocomplete=current-password]", "123456");
  await click(".primary");
  await wait(".kpi");
}
const rows = (n) =>
  page.waitForFunction(
    (n) => document.querySelectorAll(".workspace tbody tr").length === n,
    n,
  );
cases.nav = async () => {
  assert.equal(await count(".query-metrics .kpi"), 3);
  for (const name of ["查询延迟 P95", "连接数", "业务 QPS"]) {
    const button = page
      .locator(".query-metrics button")
      .filter({ hasText: name });
    await button.click();
    assert.equal(await button.getAttribute("aria-pressed"), "true");
  }
  await btn("接收吞吐").click();
  await btn("返回查询").click();
  await click(".bell");
  await wait(".segments .active");
  assert.equal(await text(".segments .active"), "待确认");
  await nav("节点管理");
  await rows(9);
  let release, signal;
  const suspended = new Promise((r) => (release = r)),
    started = new Promise((r) => (signal = r));
  await page.route("**/clusters/1/nodes/1", async (route) => {
    const response = await route.fetch();
    signal();
    await suspended;
    await route.fulfill({ response }).catch(() => {});
  });
  await click(".actions button");
  await started;
  await page.selectOption("select.cluster", "2");
  await rows(4);
  release();
  await page.waitForTimeout(250);
  assert.equal(await count(".dialog"), 0);
  assert(!(await text(".workspace")).includes("10.20.1."));
  assert((await text(".workspace")).includes("10.20.2."));
  await page.setViewportSize({ width: 390, height: 800 });
  await click('[aria-label="菜单"]');
  await wait(".menu-open nav");
  await nav("存储分析");
  await wait(".workspace tbody tr");
  await click(".workspace .actions button");
  await wait(".dialog");
  await esc();
  assert.equal(await count(".dialog"), 0);
  await page.locator(".account-trigger").click();
  await click('[title="退出登录"]');
  await wait("[autocomplete=username]");
  await page.goBack();
  assert.equal(await count(".workspace"), 0);
  console.log(
    "PASS T05 T37 T39 T40 delayed cluster detail, 9->4, same storage id, narrow nav, Escape, pending bell, KPI and three trends, logout/back",
  );
};
cases.sameId = async () => {
  await nav("存储分析");
  await wait(".workspace tbody tr .actions button");
  let release, signal;
  const hold = new Promise((r) => (release = r)),
    started = new Promise((r) => (signal = r));
  for (const cid of ["1", "2"]) {
    await page.route(
      "**/clusters/" + cid + "/storage/1/partitions",
      async (route) => {
        const res = await route.fetch(),
          json = await res.json();
        json.items[0].name = "cluster-" + cid;
        if (cid === "1") {
          signal();
          await hold;
        }
        await route.fulfill({ response: res, json }).catch(() => {});
      },
    );
  }
  await click(".workspace tbody tr .actions button");
  await started;
  await page.selectOption("select.cluster", "2");
  await page.waitForTimeout(450);
  await click(".workspace tbody tr .actions button");
  await wait(".dialog tbody tr");
  assert.match(await text(".dialog"), /cluster-2/);
  release();
  await page.waitForTimeout(460);
  assert.match(await text(".dialog"), /cluster-2/);
  assert(!(await text(".dialog")).includes("cluster-1"));
  console.log(
    "PASS T05 two clusters, table ID 1, delayed partition response released after second dialog, no overwrite",
  );
};
cases.nodes = async () => {
  await nav("节点管理");
  await rows(9);
  await btn("FE", ".segments").click();
  await rows(3);
  await click('input[aria-label="全选本页"]');
  assert.equal(await count("tbody input:checked"), 3);
  await btn("批量停止").click();
  await wait(".dialog");
  assert.match(await text(".dialog"), /1、2、3/);
  await esc();
  await btn("BE", ".segments").click();
  await rows(6);
  assert.equal(await count("tbody input:checked"), 0);
  assert.equal(await btn("批量停止").count(), 0);
  await click('input[aria-label="全选本页"]');
  await btn("清空").click();
  assert.equal(await btn("批量停止").count(), 0);
  const ip = (await call("/clusters/1/nodes?kind=BE")).items[0].host;
  await page.fill(".filter input[type=search]", ip);
  await page.press(".filter input[type=search]", "Enter");
  await rows(1);
  await click(".actions button");
  await wait(".dialog canvas");
  assert.match(await text(".dialog"), /CPU 使用率/);
  assert.equal(await count(".dialog tbody tr"), 0);
  await esc();
  await page.fill(".filter input[type=search]", "");
  await btn("预警", ".segments").click();
  await page.waitForTimeout(600);
  assert.equal(
    await count(".workspace tbody tr"),
    (await call("/clusters/1/nodes?resourceWarning=true")).total,
  );
  console.log(
    "PASS T41 T63 FE/BE, batch explicit 1/2/3, clear and filter reset, IP, CPU trend, no unrelated BE SQL, warning count",
  );
};
cases.plan = async () => {
  await nav("SQL 分析");
  await wait(".tabs button");
  await page.getByLabel("SQL 类型", { exact: true }).selectOption("BUSINESS");
  await page.selectOption("select[aria-label=时间范围]", "86400");
  await wait(".workspace .actions button");
  await click(".workspace .actions button");
  await wait("[data-operator]");
  assert.equal(await count("[data-operator]"), 3);
  assert.match(await text(".dialog"), /\d\d:\d\d:\d\d\.\d{3}/);
  await btn("查看原文").click();
  await btn("隐藏原文").waitFor();
  const raw = await text(".dialog pre");
  await btn("隐藏原文").click();
  assert.notEqual(await text(".dialog pre"), raw);
  await btn("折叠", ".tree").click();
  assert.equal(await count("[data-operator]"), 1);
  await btn("执行分析").click();
  await btn("定位算子").click();
  await wait(".tree .active");
  assert.match(await text(".tree .active"), /SCAN/);
  await btn("表格", ".plan-view").click();
  await wait(".plan-view tbody");
  assert.match(await text(".plan-view tbody"), /已选中/);
  await btn("文本", ".plan-view").click();
  assert.match(await text(".plan-view .tools .active"), /SCAN/);
  await btn("图形", ".plan-view").click();
  await btn("适配 / 展开").click();
  await click('.plan-view button[title="全屏"]');
  await wait(".plan-view.fullscreen");
  await esc();
  assert.equal(await count(".plan-view.fullscreen"), 0);
  assert.equal(await count(".dialog"), 1);
  const sels = el(".dialog select"),
    first = await sels.first().inputValue();
  await btn("交换").click();
  assert.equal(await sels.last().inputValue(), first);
  await btn("比较").click();
  await btn("查看 A 计划").click();
  assert.equal(await count(".plan-view"), 1);
  await btn("返回对比").click();
  assert.equal(await count(".plan-view"), 2);
  await btn("返回详情").click();
  assert.equal(await sels.last().inputValue(), first);
  await sels.first().selectOption(first);
  assert(await btn("比较").isDisabled());
  console.log(
    "PASS T48 T49 T50 T51 raw hidden, timestamp, folded ancestors expanded, graph/table/text, fit, fullscreen Esc, swap, compare, tree/back and same-id disabled",
  );
};
cases.inspection = async () => {
  await call("/clusters/1/inspections", {});
  await nav("健康巡检");
  await wait(".workspace .actions button");
  assert.match(await text(".workspace"), /上次人工巡检.*20/);
  await click(".workspace .actions button");
  await wait(".dialog tbody");
  await btn("查看节点", ".dialog").click();
  await wait(".dialog canvas");
  console.log("PASS T56 manual time and report drill to node");
};
cases.user = async () => {
  const tmp = await call("/users", {
    username: "draft" + Date.now(),
    displayName: "草稿",
    role: "USER",
    enabled: true,
  });
  try {
    await nav("用户与权限");
    await el("tr")
      .filter({ hasText: tmp.username })
      .getByRole("button", { name: "权限设置" })
      .click();
    await btn("只读监控").click();
    await btn("SQL 排障").click();
    assert((await count(".dialog input:checked")) >= 7);
    await btn("清空").click();
    assert.equal(await count(".dialog input:checked"), 0);
    await btn("SQL 排障").click();
    await esc();
    await wait(".el-message-box");
    await btn("取消", ".el-message-box").click();
    assert.equal(await count(".dialog"), 1);
    assert.equal(
      (await call("/clusters/1/users/" + tmp.id + "/grant")).version,
      0,
    );
    await btn("只读监控").click();
    await btn("预览变更").click();
    await btn("确认保存").click();
    await el(".dialog").waitFor({ state: "hidden" });
    assert.equal(
      (await call("/clusters/1/users/" + tmp.id + "/grant")).version,
      1,
    );
    console.log(
      "PASS T59 read, SQL preset, clear, unsaved prompt, preview and confirm",
    );
  } finally {
    await call("/users/" + tmp.id, null, "DELETE");
  }
};
try {
  for (const name of process.argv.length > 3
    ? process.argv.slice(3)
    : Object.keys(cases)) {
    page = await browser.newPage({ viewport: { width: 1440, height: 950 } });
    page.setDefaultTimeout(4900);
    const errors = [];
    page.on("pageerror", (e) => {
      if (!e.message.includes("abort")) errors.push(e.message);
    });
    try {
      await login();
      await cases[name]();
      assert.deepEqual(errors, []);
    } catch (e) {
      console.error(
        name,
        e.message.slice(0, 250),
        e.stack
          .split("\n")
          .filter((l) => l.includes("journeys"))
          .slice(0, 2),
      );
      process.exitCode = 1;
    } finally {
      await page.close();
    }
  }
} finally {
  await browser.close();
}
