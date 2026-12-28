// 隔离的三 FE 测试夹具。仅操作本轮创建的两个同号客户端，连接禁止重连。
import { chromium } from "playwright";
import assert from "node:assert/strict";
import { readFileSync, writeFileSync } from "node:fs";
import { setTimeout as delay } from "node:timers/promises";
import { navigate } from "./navigate.mjs";
import { client, origin } from "../../tests/api.mjs";
assert.equal(origin, "http://127.0.0.1:18181");
const dir = process.env.R + "/";
const read = (f) => readFileSync(dir + f, "utf8").trim();
const send = (n, q) => writeFileSync(dir + "pipe" + n, q + ";\n");
const api = client();
await api.login(process.env.LAB_PASS);
const gateway = read("gateway") + ":19031";
const key = "proxy31";
const cl =
  (await api("/clusters")).items.find((c) => c.clusterKey === key) ||
  (await api("/clusters", {
    name: "三节点验证",
    clusterKey: key,
    environment: "TEST",
    deployment: "LINUX",
    timezone: "Asia/Shanghai",
    seedAddresses: [gateway],
    connection: { username: "root", password: read("secret"), tls: false },
    policy: { opsEnabled: false, minHealthyReplicas: 2 },
  }));
assert.equal(cl.id, "1");
const base = "/clusters/1/desk/sessions";
const waitFor = async (fn, timeout = 18000) => {
  const end = Date.now() + timeout;
  do {
    const val = await fn();
    if (val) return val;
    await delay(400);
  } while (Date.now() < end);
  throw Error("等待超时");
};
const [one, two, three] = [1, 2, 3].map((n) => read("ip" + n));
const snap = async () => api(base);
let data;
const partial = process.argv.includes("partial");
await waitFor(async () => {
  data = await snap();
  return data.scope === (partial ? "2 / 3 FE" : "3 / 3 FE");
}).catch((e) => {
  console.log(data?.nodes, data?.warnings, data?.scope);
  throw e;
});
console.log(data.scope, data.nodes, data.warnings);
assert.deepEqual(
  data.nodes.map((n) => n.host).sort(),
  [one, two, three].sort(),
);
assert.equal(data.partial, partial);
assert(
  data.items.some((r) => r.host === one && r.connectionId === read("out1")),
);
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const p = await browser.newPage({ viewport: { width: 1440, height: 900 } });
  const errors = [];
  p.on("pageerror", (e) => errors.push(e.message));
  p.setDefaultTimeout(8000);
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", process.env.LAB_PASS);
  await p.click("button.primary");
  await p
    .locator('nav button[title="会话管理"]')
    .waitFor({ state: "attached" });
  const shot = async (name) => {
    await delay(400);
    await p.screenshot({ path: dir + "qa/" + name + ".png" });
  };
  if (partial) {
    const live = await api("/clusters/1/queries/live?limit=200");
    const offline = data.nodes.find((n) => n.host === three);
    assert(!live.items.some((q) => q.feNodeId === offline.id));
    await navigate(p, "会话管理");
    await p.getByText("2 / 3 FE", { exact: false }).waitFor();
    assert(data.warnings.some((w) => w.includes(three)));
    await shot("部分可用");
    console.log("通过 单台不可达仍有会话");
  } else {
    const id = read("out2").split("\n")[0];
    assert.equal(read("out3").split("\n")[0], id);
    const pair = (s) =>
      s.items.filter(
        (r) => r.connectionId === id && [two, three].includes(r.host),
      );
    const idle = pair(data);
    assert.equal(idle.length, 2);
    assert(idle.every((r) => r.command === "Sleep" && r.sessionKey));
    const fe = (ip) => data.nodes.find((n) => n.host === ip).id;
    assert.notEqual(fe(two), fe(three));
    await api(
      base + "/disconnect",
      {
        fe: fe(three),
        connectionId: id,
        sessionKey: idle.find((r) => r.host === two).sessionKey,
        confirmed: true,
      },
      "POST",
      409,
    );
    const priorError = read("err2");
    for (const n of [2, 3]) send(n, "select sleep(18)");
    await waitFor(
      async () => pair(await snap()).filter((r) => r.activeQuery).length === 2,
    );
    await waitFor(
      async () =>
        new Set(
          (await api("/clusters/1/queries/live?limit=200")).items
            .filter((r) => r.connectionId === id)
            .map((r) => r.feNodeId),
        ).size === 2,
      11000,
    );
    await navigate(p, "会话管理");
    const pick = p.getByLabel("筛选 FE");
    await pick.waitFor();
    const table = p.locator("table").first();
    const row = table
      .locator("tbody tr")
      .filter({ hasText: two })
      .filter({ has: p.getByText(id, { exact: true }) });
    await row.waitFor();
    await shot("三台会话");
    await pick.selectOption({ label: two });
    assert.equal(await table.getByText(three, { exact: true }).count(), 0);
    await p
      .locator("table")
      .nth(1)
      .getByText(two, { exact: true })
      .first()
      .waitFor();
    assert.equal(
      await p.locator("table").nth(1).getByText(three, { exact: true }).count(),
      0,
    );
    const act = async (label, url) => {
      await row.getByRole("button", { name: label, exact: true }).click();
      const dialog = p.locator(".el-message-box");
      assert((await dialog.innerText()).includes(two));
      await shot("定向" + label);
      const request = p.waitForResponse(
        (r) =>
          r.url().endsWith(base + "/" + url) && r.request().method() === "POST",
      );
      await dialog.getByRole("button", { name: label, exact: true }).click();
      const res = await request;
      assert(res.ok(), await res.text());
    };
    await act("停止查询", "stop-query");
    await waitFor(
      () =>
        /killed manually|cancelled|killed by kill statement/i.test(
          read("err2").slice(priorError.length),
        ),
      50000,
    );
    assert(!read("err3"));
    const before = (n) => read("out" + n).split("\n").length;
    const len = before(2);
    send(2, "select connection_id()");
    await waitFor(() => before(2) > len);
    assert.equal(read("out2").split("\n").at(-1), id);
    await waitFor(
      async () =>
        pair(await snap()).filter((r) => r.command === "Sleep").length === 2,
      50000,
    );
    await p.getByRole("button", { name: "刷新", exact: true }).click();
    await row.getByText("空闲", { exact: true }).waitFor();
    await act("断开连接", "disconnect");
    await waitFor(async () => pair(await snap()).length === 1);
    assert.equal(pair(await snap())[0].host, three);
    const old = before(3);
    send(3, "select connection_id()");
    await waitFor(() => before(3) > old);
    assert.equal(read("out3").split("\n").at(-1), id);
    assert(!read("err3"));
    console.log(
      "通过 代理三台会话、同号连接",
      id,
      "、跨节点错配拒绝、查询筛选、停止保留连接、断开不影响同号客户端",
    );
  }
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
