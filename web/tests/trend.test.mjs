import test from "node:test";
import assert from "node:assert/strict";
import {
  gapBands,
  gapLabel,
  hasTrend,
  lineData,
  validPeriods,
  symbolSize,
  intervalLabel,
} from "../src/trend.mjs";
test("测试环境 8 个不相邻的 P95 数据点均可见，保留空值", () => {
  const points = Array.from({ length: 240 }, () => ({ quality: "GAP" }));
  for (const [index, value] of [
    [35, 2],
    [38, 1],
    [43, 9],
    [47, 2],
    [49, 2],
    [193, 1],
    [216, 1],
    [236, 9],
  ])
    points[index] = { value };
  const { links, values } = lineData(points, 15);
  assert.equal(links.length, 2);
  assert.deepEqual(links[0], [{ coord: [35, 2] }, { coord: [38, 1] }]);
  assert.equal(values.filter((v) => v === null).length, 232);
  assert.equal(validPeriods({ points }), 8);
  values.forEach((v, i) => {
    if (v !== null) assert.equal(symbolSize(values, i), 7);
  });
});
test("重置、断采和长空档不跨越，真实零值保留", () => {
  const series = [{ value: 0 }, {}, { value: 3000000 }];
  assert.deepEqual(lineData(series, 60, 1e6).values, [0, null, 3]);
  assert.equal(lineData(series, 300).links.length, 0);
  for (const gap of [{ quality: "RESET" }, { interrupted: true }]) {
    assert.equal(lineData([series[0], gap, series[2]], 15).links.length, 0);
  }
  assert.equal(
    lineData([series[0], {}, {}, {}, series[2]], 15).links.length,
    0,
  );
  assert.equal(validPeriods({ points: [] }), 0);
  assert.equal(symbolSize([0], 0, true), 4);
  assert.equal(symbolSize([0, 1], 0), 5);
});
test("四档粒度和相邻连续采样", () => {
  assert.deepEqual([15, 60, 300].map(intervalLabel), [
    "15 秒",
    "1 分钟",
    "5 分钟",
  ]);
  assert.equal(lineData([{ value: 0 }, { value: 1 }], 15).links.length, 0);
});
import { scale, unit, format } from "../src/trend.mjs";
test("吞吐量单位、零值与非零小流量", () => {
  for (const [peak, div, label] of [
    [0.05, 1, "B/s"],
    [4200, 1e3, "KB/s"],
    [20e6, 1e6, "MB/s"],
  ]) {
    const s = { unit: "B/s", summary: { max: peak } };
    assert.equal(scale(s), div);
    assert.equal(unit(s), label);
    assert.equal(format(s, 0), "0");
    assert.notEqual(format(s, 0.05), "0");
    assert.equal(format(s, null), "—");
  }
});

import { missingPeriods } from "../src/trend.mjs";
test("连续缺失按一次计算，零值、部分有效值会分隔空档", () => {
  const rows = [
    { reason: "采集请求超时", interrupted: true },
    { reason: "采集请求超时", interrupted: true },
    { value: 0 },
    { quality: "RESET" },
    { reason: "基线不足" },
    { value: 2, quality: "PARTIAL", interrupted: true },
    { reason: "未到下一次采集", until: 95000 },
  ].map((p, i) => ({ ...p, at: i * 15000 }));
  const { count, spans } = missingPeriods(rows, 15);
  assert.equal(count, 5);
  assert.deepEqual(spans, [
    { start: 0, end: 30000, count: 2, reasons: ["采集请求超时"] },
    { start: 45000, end: 75000, count: 2, reasons: ["计数器重置", "基线不足"] },
    { start: 90000, end: 95000, count: 1, reasons: ["未到下一次采集"] },
  ]);
});
test("零值与缺失分开计算，跨日与多档粒度", () => {
  for (const step of [15, 60, 300]) {
    const at = "2026-12-25T23:59:59+08:00";
    const current = missingPeriods([{ at, value: 0 }], step);
    const gap = missingPeriods([{ at, reason: "暂无业务查询样本" }], step);
    assert.equal(current.count, 0);
    assert.equal(gap.spans[0].end, Date.parse(at) + step * 1000);
    assert.equal(gap.spans[0].reasons[0], "暂无业务查询样本");
  }
});

test("多节点重叠时中断优先，补齐后背景消失，零值有效", () => {
  const a = {
    points: [
      { value: 0 },
      { recoveredGap: true },
      { recoveredGap: true, value: 2 },
    ],
  };
  const b = { points: [{}, { interrupted: true }, {}] };
  for (const lines of [
    [a, b],
    [b, a],
  ])
    assert.deepEqual(gapBands(lines, 3), [null, "active", "recovered"]);
  assert.equal(gapLabel(a.points[2]), "采集已恢复，历史数据不完整");
  assert.equal(gapLabel(a.points[1]), "采集已恢复，历史数据缺失");
  assert.equal(gapLabel(b.points[1]), "采集中断");
  assert.ok(hasTrend(b));
  assert.ok(hasTrend({ points: [{ recoveredGap: true }] }));
  assert.ok(!hasTrend({ points: [{ quality: "GAP" }] }));
  assert.deepEqual(gapBands([{ points: [{ value: 0 }] }], 1), [null]);
});
test("历史缺失保留原始原因，不能跨越故障绘制虚线", () => {
  const points = [
    { value: 1 },
    { at: 15000, recoveredGap: true, reason: "采集请求超时" },
    { value: 0 },
  ];
  assert.deepEqual(lineData(points, 15).links, []);
  assert.deepEqual(missingPeriods(points, 15).spans[0].reasons, [
    "采集已恢复，历史数据缺失 · 采集请求超时",
  ]);
});
