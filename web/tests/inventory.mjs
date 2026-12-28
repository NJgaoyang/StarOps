import { preview } from "./preview.mjs";
import { navigate } from "./navigate.mjs";
import { chromium } from "playwright";
import { client, origin } from "../../tests/api.mjs";
import assert from "node:assert/strict";
const api = client();
await api.login("123456");
const { items } = await api("/clusters?limit=200");
const selected =
  items.find((c) => c.clusterKey === process.env.INVENTORY_CLUSTER) ??
  (!process.env.INVENTORY_CLUSTER && items.find((c) => c.status === "ONLINE"));
assert(selected);
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
try {
  const page = await browser.newPage({
    viewport: { width: 1440, height: 900 },
  });
  const errors = [];
  page.on("pageerror", (e) => errors.push(e.message));
  page.setDefaultTimeout(13000);
  await preview(page);
  await page.goto(origin);
  await page.fill("[autocomplete=username]", "admin");
  await page.fill("[autocomplete=current-password]", "123456");
  await page.click("button.primary");
  const panel = page.locator(".panel.inventory");
  const types = panel.locator("tbody td:first-child");
  const btn = (name) => panel.getByRole("button", { name, exact: true });
  const waitData = () =>
    page.waitForResponse((r) =>
      r.url().endsWith("/clusters/" + selected.id + "/desk/inventory"),
    );
  const validate = async (pending) => {
    const response = await pending;
    assert.equal(response.status(), 200);
    const inventory = await response.json();
    assert(!/approvalState|审批/.test(JSON.stringify(inventory)));
    await panel.getByRole("group", { name: "节点类型" }).waitFor();
    const all = inventory.items;
    assert.deepEqual(
      await types.allInnerTexts(),
      all.map((n) => n.kind),
    );
    assert(
      !/审批|前端节点|后端节点|登记地址|引擎身份|发现地址/.test(
        await panel.innerText(),
      ),
    );
    const rows = panel.locator("tbody tr");
    for (let i = 0; i < all.length; i++) {
      const node = all[i],
        row = rows.nth(i);
      if (!node.host || !["FE", "BE"].includes(node.kind)) continue;
      const ip = await row.locator(".node-address").innerText();
      assert.equal(ip, node.name);
      if (/^([0-9]+[.]){3}[0-9]+$/.test(node.host)) assert.equal(ip, node.host);
      if (node.kind === "FE") {
        assert.equal(
          await row.locator(".leader").count(),
          node.role === "LEADER" ? 1 : 0,
        );
        if (node.role === "LEADER")
          assert.equal(await row.locator(".leader").innerText(), "Leader");
        assert.equal(await row.locator("meter").count(), 0);
      } else {
        if (node.diskPct != null)
          assert.equal(
            Number(await row.locator("meter").getAttribute("value")),
            node.diskPct,
          );
        if (node.totalBytes > 0 && node.freeBytes != null)
          assert.match(await row.innerText(), /已用 .+ \/ .+可用 /s);
      }
    }
    console.log(
      "PASS IP、Leader、磁盘使用率及容量",
      await panel.locator(".leader").count(),
      await panel.locator(".disk meter").count(),
    );
    assert((await panel.locator("h2").innerText()).includes(selected.name));
    return all;
  };
  await navigate(page, "集群管理");
  const row = page
    .locator("tbody tr")
    .filter({ hasText: selected.clusterKey })
    .first();
  const pending = waitData();
  await row.getByRole("button", { name: "查看节点", exact: true }).click();
  const all = await validate(pending);
  if (process.env.SHOTS)
    await panel.screenshot({ path: process.env.SHOTS + "/inventory.png" });
  for (const kind of ["FE", "BE"]) {
    const matches = all.filter((n) => n.kind === kind && n.host);
    assert(matches.length > 0);
    await btn(kind + " " + matches.length).click();
    assert.deepEqual(
      await types.allInnerTexts(),
      matches.map((n) => n.kind),
    );
    console.log("PASS", kind, matches.length);
  }
  const refresh = waitData();
  await btn("刷新节点").click();
  assert.equal((await refresh).status(), 200);
  await panel.getByRole("group", { name: "节点类型" }).waitFor();
  assert.deepEqual(
    await types.allInnerTexts(),
    all.filter((n) => n.kind === "BE" && n.host).map((n) => n.kind),
  );
  await btn("全部 " + all.length).click();
  assert.equal(await types.count(), all.length);
  await page.getByRole("button", { name: "集群列表", exact: true }).click();
  const next = waitData();
  await row.getByRole("button", { name: "查看节点", exact: true }).click();
  await validate(next);
  assert.deepEqual(errors, []);
  console.log("PASS 集群管理、按需加载、分类计数、筛选刷新、无审批字段");
} finally {
  await browser.close();
}
