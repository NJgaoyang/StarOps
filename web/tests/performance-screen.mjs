import { chromium } from "playwright";
import assert from "node:assert/strict";
import { origin } from "../../tests/api.mjs";
import { preview } from "./preview.mjs";
import { navigate } from "./navigate.mjs";
const browser = await chromium.launch({
  executablePath: process.env.CHROME_BIN,
  args: ["--no-sandbox"],
});
const p = await browser.newPage({ viewport: { width: 1920, height: 911 } });
p.setDefaultTimeout(11000);
const errors = [];
p.on("request", (req) => {
  const u = new URL(req.url());
  if (u.pathname.endsWith("/metrics") && u.searchParams.has("compare"))
    errors.push("仍然请求上周期");
});
p.on("response", async (r) => {
  if (
    process.env.PREVIEW ||
    !r.ok() ||
    !/(metrics|overview)$/.test(new URL(r.url()).pathname)
  )
    return;
  try {
    if (/"(previous|comparisonPct|comparisonReason)":/.test(await r.text()))
      errors.push("返回旧数据");
  } catch {}
});
p.on("pageerror", (e) => errors.push(e.message));
const click = (name) =>
  p.getByRole("button", { name, exact: true }).first().click();
const snap = async (name) => {
  if (process.env.SHOTS)
    await p.screenshot({ path: process.env.SHOTS + "/" + name + ".png" });
};
const card = (key) => p.locator('[data-indicator="' + key + '"]');
async function inspect() {
  await p.waitForTimeout(260);
  const sizes = await p
    .locator("[data-indicator]:visible")
    .evaluateAll((items) =>
      items.map((el) => {
        const box = el.getBoundingClientRect(),
          chart = el.querySelector(".chart"),
          canvas = el.querySelector("canvas");
        return {
          key: el.dataset.indicator,
          height: box.height,
          overflow: el.scrollHeight - el.clientHeight,
          widthOverflow: el.scrollWidth - el.clientWidth,
          plot: chart?.clientHeight,
          cut: chart
            ? Math.ceil(chart.getBoundingClientRect().bottom - box.bottom)
            : 0,
          sizeError: canvas
            ? Math.abs(canvas.getBoundingClientRect().width - chart.clientWidth)
            : 0,
        };
      }),
    );
  console.log(
    p.viewportSize(),
    sizes.length,
    "张图，最小绘图区高度",
    Math.min(...sizes.map((s) => s.plot)),
  );
  for (const s of sizes)
    assert(
      s.overflow <= 1 &&
        s.widthOverflow <= 1 &&
        s.cut <= 0 &&
        s.sizeError < 2 &&
        s.plot >= 174,
      JSON.stringify(s),
    );
  return sizes.map((s) => s.key);
}
try {
  await preview(p);
  await p.addInitScript(() => {
    const paint = CanvasRenderingContext2D.prototype.fillText;
    window.drawn = [];
    CanvasRenderingContext2D.prototype.fillText = function (
      text,
      x,
      y,
      ...rest
    ) {
      if (/当前|上周期|年.*月/.test(text)) window.drawn.push({ text, y });
      return paint.call(this, text, x, y, ...rest);
    };
  });
  await p.goto(origin);
  await p.fill("[autocomplete=username]", "admin");
  await p.fill("[autocomplete=current-password]", "123456");
  await p.click("button.primary");
  await navigate(p, "性能监控");
  await card("read_qps").locator("canvas").waitFor();
  await click("全部全屏");
  await p.waitForTimeout(350);
  await snap("性能全屏");
  const metrics = await inspect();
  assert.equal(metrics.length, 11);
  assert.deepEqual(metrics.slice(0, 6), [
    "read_qps",
    "latency_p95_ms",
    "connections",
    "cpu_pct",
    "mem_pct",
    "online_pct",
  ]);
  assert.doesNotMatch(
    await p.locator(".metric-board").innerText(),
    /上周期|上一时段|环比|粒度/,
  );
  const first = card("read_qps");
  const rectangle = await first.locator("canvas").boundingBox();
  let labels = [];
  for (const ratio of [0.5, 0.25, 0.75, 0.6, 0.3, 0.9, 0.15]) {
    await p.evaluate(() => (window.drawn = []));
    await p.mouse.move(
      rectangle.x + rectangle.width * ratio,
      rectangle.y + rectangle.height / 2,
    );
    await p.waitForFunction(() =>
      window.drawn.some((d) => d.text.includes("当前")),
    );
    labels = await p.evaluate(() => window.drawn.map((d) => d.text));
    assert(
      labels.every((s) => s.startsWith("当前") && !/年|上周期|\d+:\d+/.test(s)),
      JSON.stringify(labels),
    );
    if (labels.some((s) => /当前\s+[\d.,]+\s+次\/秒/.test(s))) break;
  }
  assert(
    labels.some((s) => /当前\s+[\d.,]+\s+次\/秒/.test(s)),
    JSON.stringify(labels),
  );
  await snap("当前数值");
  console.log("通过 悬浮框仅当前数值", labels.at(-1));
  const board = p.locator(".metric-board");
  const zoom = async (key) => {
    const el = card(key);
    await el.locator('[title^="全屏 ·"]').click();
    await p.locator(".metric-card.fullscreen").waitFor();
    await p.waitForTimeout(240);
    const box = await el.boundingBox();
    assert.equal(box.x, 0);
    assert.equal(box.y, 0);
    assert.equal(box.height, p.viewportSize().height);
    assert(
      await el.evaluate((e) => e.scrollHeight <= e.clientHeight + 1),
      key + " 单图溢出",
    );
  };
  await zoom("latency_p95_ms");
  for (const n of [99, 50, 90, 95]) {
    await click("P" + n);
    await card("latency_p" + n + "_ms")
      .locator('[title^="退出全屏"]')
      .waitFor();
  }
  await p.keyboard.press("Escape");
  await p.locator(".metric-card.fullscreen").waitFor({ state: "hidden" });
  await board.locator(".board-heading").waitFor();
  await board.evaluate((e) => (e.scrollTop = e.scrollHeight));
  await p.waitForTimeout(180);
  assert((await card("successful_batches").boundingBox()).y < 911);
  assert.equal((await board.locator(".board-heading").boundingBox()).y, 0);
  await zoom("successful_batches");
  await p.keyboard.press("Escape");
  for (const [group, count] of [
    ["查询与连接", 4],
    ["主机与节点", 4],
    ["数据写入", 3],
    ["全部指标", 11],
  ]) {
    await click(group);
    assert.equal((await inspect()).length, count);
    assert.equal(await board.evaluate((e) => e.scrollTop), 0);
  }
  for (const [width, height] of [
    [1440, 900],
    [1366, 768],
    [1024, 768],
    [768, 1024],
    [390, 844],
    [320, 640],
  ]) {
    await p.setViewportSize({ width, height });
    assert.deepEqual(await inspect(), metrics);
    assert(
      await board.evaluate((e) => e.scrollWidth <= e.clientWidth + 1),
      "全屏横向溢出 " + width,
    );
    if (width === 390 || width === 1366) await snap("全屏" + width);
  }
  await click("退出全屏");
  await p.setViewportSize({ width: 1440, height: 900 });
  await inspect();
  await p.getByLabel("写入尝试").check();
  await p.getByLabel("成功载荷").check();
  await click("全部全屏");
  await click("数据写入");
  assert.deepEqual(await inspect(), [
    "write_qps",
    "write_Bps",
    "successful_batches",
  ]);
  await p.keyboard.press("Escape");
  await p.locator(".metric-board.fullscreen").waitFor({ state: "hidden" });
  for (const name of ["前端节点 FE", "后端节点 BE"]) {
    await click(name);
    await p.locator(".engine-chart").first().waitFor();
    await p.getByLabel("切换全屏").first().click();
    await p.locator(".engine-chart.fullscreen").waitFor();
    await p.waitForTimeout(250);
    assert(
      await p
        .locator(".engine-chart.fullscreen")
        .evaluate((el) => el.scrollHeight <= el.clientHeight + 1),
    );
    assert.doesNotMatch(
      await p.locator(".workspace").innerText(),
      /上周期|环比|粒度 \d/,
    );
    await p.keyboard.press("Escape");
    await p.locator(".engine-chart.fullscreen").waitFor({ state: "hidden" });
  }
  assert.deepEqual(errors, []);
  console.log(
    "通过 11 张图、7 种尺寸、指标分组、单图切换、FE / BE、写入切换、退出与滚动",
  );
} finally {
  await browser.close();
}
