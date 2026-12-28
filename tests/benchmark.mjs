import { client, origin } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18182");
const a = client();
await a.login("123456");
assert.equal((await a("/clusters/1/nav")).cluster.environment, "MOCK");
for (let i = 1; i < 20; i++)
  await a("/users", {
    username: "bench" + i,
    displayName: "测试" + i,
    enabled: true,
    role: "USER",
  });
const stats = { list: [], series: [] };
const base = "/clusters/1/";
const jobs = await Promise.all(
  Array.from({ length: 4 }, async () => {
    const call = client();
    await call.login("123456");
    return call;
  }),
);
const start = Date.now();
await Promise.all(
  jobs.map(async (call, j) => {
    let i = j;
    while (Date.now() - start < 300000) {
      const t = Date.now(),
        q =
          "?from=" +
          new Date(t - 9000000).toISOString() +
          "&to=" +
          new Date(t).toISOString();
      const m = i++ % 4 === 0;
      const r = await call(
        base +
          (m
            ? "metrics" +
              q +
              "&metrics=read_qps,read_Bps,connections,cpu_pct,mem_pct,stream_load_handled_qps,stream_load_received_Bps,latency_p95_ms"
            : i % 2
              ? "nodes"
              : "queries" + q),
      );
      assert(m ? r.length === 8 : r.items.length > 0);
      stats[m ? "series" : "list"].push(Date.now() - t);
      await new Promise((res) => setTimeout(res, 650));
    }
  }),
);
console.log(
  "MySQL8.4 Mock 2 clusters 13 nodes 20 registered accounts, four concurrent admin sessions, durationSec",
  (Date.now() - start) / 1000,
);
for (let [k, v] of Object.entries(stats)) {
  v.sort((a, b) => a - b);
  console.log(
    k,
    "requests",
    v.length,
    "P95 ms",
    v[Math.ceil(v.length * 0.95) - 1],
    "max ms",
    v.at(-1),
  );
}
