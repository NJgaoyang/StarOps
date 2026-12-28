import assert from "node:assert/strict";
import { chromium } from "playwright";
import { origin } from "../../tests/api.mjs";
import { preview } from "./preview.mjs";
import { navigate } from "./navigate.mjs";

// 仅拦截浏览器的趋势响应，不向集群写入测试数据。
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const points = (values, start) =>
  values.map((item, i) => ({
    at: new Date(start + i * 15000).toISOString(),
    ...(typeof item === "number"
      ? { value: item, quality: "OK" }
      : { quality: "GAP", ...item }),
  }));
const t = Date.parse("2026-01-01T15:59:45Z");
const gap = { reason: "采样时间跨过时段边界" };
try {
  const p = await browser.newPage({
    viewport: { width: 1280, height: 900 },
    timezoneId: "America/Los_Angeles",
  });
  p.setDefaultTimeout(10000);
  const errors = [];
  p.on("pageerror", (e) => errors.push(e.message));
  await preview(p);
  await p.route("**/clusters/*/metrics?*", async (route) => {
    const response = await route.fetch();
    const rows = await response.json();
    for (const s of rows) {
      s.stepSec = 15;
      s.points = points([0, 0, 0, 1, 1, 0], t);

      s.summary = { current: 0, min: 0, max: 1, average: 0.5, coverage: 1 };
      if (s.metric === "read_qps") {
        s.points = points(
          [0, gap, gap, 0, { quality: "RESET", reason: "计数器重置" }, 1],
          t,
        );
      } else if (s.metric === "read_Bps") {
        s.points = points([1, gap, 2, 0, 0, 0], t - 90000);
      } else if (s.metric === "connections") {
        s.points = points(
          [{ interrupted: true, reason: "采集请求超时" }, 1, 2, 3, 4, 5],
          t,
        );
      }
    }
    await route.fulfill({ response, json: rows });
  });
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill(
    "[autocomplete=current-password]",
    process.env.LAB_PASS || "123456",
  );
  await p.click("button.primary");
  await navigate(p, "性能监控");
  const card = (k) => p.locator('[data-indicator="' + k + '"]');
  const popup = p.locator(".sampling-detail:visible");
  const check = async (key, expect) => {
    const trigger = card(key).locator(".gap-key");
    await trigger.hover();
    await popup.waitFor();
    const text = await popup.innerText();
    for (const value of expect) assert(text.includes(value), text);
    await p.mouse.move(10, 10);
    await popup.waitFor({ state: "hidden" });
  };
  await check("read_qps", [
    "缺失 2 次 · 3 个时段",
    "2026-01-02 00:00:00 – 00:00:30",
    "采样时间跨过时段边界",
    "计数器重置",
  ]);
  await check("read_Bps", ["当前", "2026-01-01 23:58:30", "缺失 1 次"]);
  assert.equal(
    (await card("read_Bps").locator(".gap-key").textContent()).trim(),
    "",
  );
  assert.equal(
    await card("read_Bps").locator(".gap-key").getAttribute("aria-label"),
    "查看采样缺失明细",
  );
  await check("connections", [
    "采集请求超时",
    "2026-01-01 23:59:45 – 2026-01-02 00:00:00",
  ]);
  assert((await card("connections").innerText()).includes("采集中断"));
  await card("stream_load_received_Bps").locator("canvas").waitFor();
  assert.equal(
    await card("stream_load_received_Bps").locator(".gap-key").count(),
    0,
  );
  assert.deepEqual(errors, []);
  console.log("通过 连续缺失计次、零值、跨日、重置、采集超时");
} finally {
  await browser.close();
}
