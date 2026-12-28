// Only wall-clock inputs without an offset need a timezone. Epoch values are already instants.
const offsetMs = 8 * 3600_000;
const dayMs = 86400_000;
const wallClock = /^\d{4}-\d\d-\d\d[T ]\d\d:\d\d(?::\d\d(?:\.\d+)?)?$/;

export function parseTime(value) {
  if (typeof value === "number") return value;
  if (value instanceof Date) return value.getTime();
  return Date.parse(wallClock.test(value) ? value.replace(" ", "T") + "+08:00" : value);
}

export function beijingIso(value) {
  const instant = parseTime(value);
  if (!Number.isFinite(instant)) return "";
  return new Date(instant + offsetMs).toISOString().slice(0, -1) + "+08:00";
}

export function displayTime(value, precise = false) {
  const stamp = beijingIso(value);
  if (!stamp) return "—";
  return stamp.slice(0, 10).replace("-", "年").replace("-", "月") + "日 " +
    stamp.slice(11, precise ? 23 : 19);
}

export function windowCN(preset, now, custom) {
  let from = now - Number(preset) * 1000,
    to = now;
  if (preset === "today" || preset === "yesterday") {
    const midnight = Math.floor((now + offsetMs) / dayMs) * dayMs - offsetMs;
    from = midnight;
    if (preset === "yesterday") {
      from -= dayMs;
      to = midnight;
    }
  }
  if (preset === "custom") {
    if (custom?.length !== 2) throw Error("请选择时间范围");
    [from, to] = custom.map(parseTime);
    to += 1000;
  }
  if (!(from < to)) throw Error("结束时间不能早于开始时间");
  return { from: beijingIso(from), to: beijingIso(to) };
}
