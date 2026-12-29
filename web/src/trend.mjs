import { parseTime } from "./time.mjs";

export function intervalLabel(seconds) {
  return seconds % 60 ? seconds + " 秒" : seconds / 60 + " 分钟";
}

export function hasTrend(s) {
  return s.points?.some(
    (p) => p.value != null || p.interrupted || p.recoveredGap,
  );
}

export function gapBands(lines, count) {
  return Array.from({ length: count }, (_, i) => {
    if (lines.some((l) => l.points[i]?.interrupted)) return "active";
    return lines.some((l) => l.points[i]?.recoveredGap) ? "recovered" : null;
  });
}

export function gapLabel(p) {
  if (p?.interrupted) return "采集中断";
  if (p?.recoveredGap)
    return p.value == null
      ? "采集已恢复，历史数据缺失"
      : "采集已恢复，历史数据不完整";
  return "";
}

export function validPeriods(s) {
  return s.points.filter((p) => p.value != null).length;
}

export function scale(s) {
  if (s.unit !== "B/s") return 1;
  const peak = s.summary?.max;
  return peak >= 1e6 ? 1e6 : peak >= 1e3 ? 1e3 : 1;
}

export function unit(s) {
  if (s.unit === "B/s")
    return { 1: "B/s", 1000: "KB/s", 1000000: "MB/s" }[scale(s)];
  return (
    {
      "query/s": "次/秒",
      "batch/s": "批/秒",
      "request/s": "次/秒",
      count: "",
      ms: "毫秒",
    }[s.unit] ?? s.unit
  );
}

export function format(s, v) {
  if (v == null) return "—";
  const value = v / scale(s);
  if (value > 0 && value < 0.0001) return "<0.0001";
  return value.toLocaleString("zh-CN", {
    maximumFractionDigits: s.unit === "B/s" || Math.abs(value) < 0.01 ? 4 : 2,
  });
}

// The dashed links are visual guides only. No synthetic points enter the data or tooltip.
export function lineData(points, step, scale = 1) {
  const values = points.map((p) => (p.value == null ? null : p.value / scale));
  const links = [];
  let prev = -1;
  for (let i = 0; i < points.length; i++) {
    const p = points[i];
    if (p.interrupted || p.recoveredGap || p.quality === "RESET") {
      prev = -1;
      continue;
    }
    if (values[i] == null) continue;
    const missing = i - prev - 1;
    if (prev >= 0 && missing > 0 && missing <= 2 && missing * step <= 120)
      links.push([{ coord: [prev, values[prev]] }, { coord: [i, values[i]] }]);
    prev = i;
  }
  return { values, links };
}

export function symbolSize(values, index, small = false) {
  const isolated = values[index - 1] == null && values[index + 1] == null;
  if (small) return isolated ? 4 : 1.5;
  return isolated ? 7 : values.length > 120 ? 3 : 5;
}

// 按序列统计连续空档，不能用覆盖率反推缺失次数。
export function missingPeriods(points, step) {
  const spans = [];
  let span;
  let count = 0;
  for (const p of points) {
    if (p.value != null) {
      span = undefined;
      continue;
    }
    if (!span) {
      span = { start: p.at, end: p.at, count: 0, reasons: [] };
      spans.push(span);
    }
    const reason =
      p.reason ||
      (p.interrupted
        ? "采集中断"
        : p.quality === "RESET"
          ? "计数器重置"
          : "未记录具体原因");
    const detail = p.recoveredGap ? gapLabel(p) + " · " + reason : reason;
    if (!span.reasons.includes(detail)) span.reasons.push(detail);
    span.end = p.until ?? parseTime(p.at) + step * 1000;
    span.count++;
    count++;
  }
  return { spans, count };
}
