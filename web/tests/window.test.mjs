import test from "node:test";
import assert from "node:assert/strict";
import { windowCN, parseTime, beijingIso, displayTime } from "../src/time.mjs";
test("北京时间日界", () => {
  const now = Date.parse("2026-12-21T17:02:00Z");
  assert.equal(windowCN("today", now).from, "2026-12-22T00:00:00.000+08:00");
  assert.equal(windowCN("yesterday", now).to, windowCN("today", now).from);
});
test("同一秒与反向范围", () => {
  let d = "2026-11-30T23:59:59";
  const span = windowCN("custom", 0, [d, d]);
  assert.equal(Date.parse(span.to) - Date.parse(span.from), 1000);
  assert.throws(() => windowCN("custom", 0, ["2026-12-01T00:00:01", d]));
});
test("自定义跨月包含结束整秒", () => {
  const w = windowCN("custom", 0, [
    "2026-11-30T23:59:59",
    "2026-12-01T00:00:00",
  ]);
  assert.equal(w.from, "2026-11-30T23:59:59.000+08:00");
  assert.equal(w.to, "2026-12-01T00:00:01.000+08:00");
});
test("数据库原值、旧版 UTC、北京时间与时间戳显示一致", () => {
  const stamp = "2027-01-01T00:00:00.123+08:00";
  for (const v of ["2027-01-01 00:00:00.123", stamp, "2026-12-31T16:00:00.123Z", Date.parse(stamp)]) {
    assert.equal(beijingIso(v), stamp);
    assert.equal(displayTime(v, true), "2027年01月01日 00:00:00.123");
  }
  assert.equal(displayTime(""), "—");
});
test("静默表单使用北京时间，与浏览器时区无关", () => {
  const time = parseTime("2026-12-25T10:30");
  assert.equal(time, Date.parse("2026-12-25T02:30:00Z"));
  assert.equal(beijingIso(time).slice(0, 16), "2026-12-25T10:30");
  assert.equal(displayTime(time), "2026年12月25日 10:30:00");
});
