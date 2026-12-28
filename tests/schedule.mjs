import { call, origin } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18184");
await call.login("123456");
const page = "/clusters/1/desk/check";
let s = await call(page);
const act = (action, fields = {}, status = 0) =>
  call(page, { revision: s.revision, action, ...fields }, "POST", status);
const spec = { key: "cpuPct", threshold: 85 };
assert.equal((await act("preview", spec)).items.length, 2);
s = await act("submit", spec);
assert.equal(s.status, "待审批");
await act("approve", {}, 409);
s = await act("disable");
s = await act("schedule", { enabled: true, minutes: 1 });
console.log("schedule", s.nextAt);
try {
  for (let i = 0; i < 18; i++) {
    await new Promise((r) => setTimeout(r, 5000));
    s = await call(page);
    if (
      s.message?.startsWith("成功") &&
      s.items[0]?.source === "定时" &&
      +new Date(s.items[0].lastAttemptAt) > Date.now() - 30000
    )
      break;
  }
  console.log(s.message, s.items[0]);
  assert(s.message.startsWith("成功"));
  assert.equal(s.items[0].source, "定时");
} finally {
  await act("schedule", { enabled: false, minutes: 60 });
}
