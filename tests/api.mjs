import { readFileSync } from "node:fs";
import assert from "node:assert/strict";
// 仅在显式指定的隔离测试主机上运行真实数据库用例。
export function labHost() {
  const host = process.env.STAROPS_TEST_HOST;
  assert(host, "请设置 STAROPS_TEST_HOST 为隔离测试主机地址");
  return host;
}
const base =
  process.env.STAROPS_BASE ||
  "http://127.0.0.1:" + (process.argv[2] == "mock" ? 18181 : 18180);
export const origin = process.env.STAROPS_BASE || base;
export const pass = (n) =>
  readFileSync(new URL("../build/pass" + n, import.meta.url), "utf8").trim();
export function client() {
  let cookies = {},
    csrf = "";
  async function call(
    path,
    body,
    method = body ? "POST" : "GET",
    status = 0,
    key = crypto.randomUUID(),
  ) {
    const url = base + "/api/v1" + path;
    const res = await fetch(url, {
      method,
      headers: {
        "content-type": "application/json",
        origin: base,
        "Idempotency-Key": key,
        "X-CSRF-Token": csrf,
        cookie: Object.entries(cookies)
          .map(([k, v]) => k + "=" + v)
          .join("; "),
      },
      body: body ? JSON.stringify(body) : undefined,
    });
    for (const pair of res.headers.getSetCookie()) {
      let [k, v] = pair.split(";")[0].split("=");
      cookies[k] = v;
    }
    const data = res.headers.get("content-type")?.includes("json")
      ? await res.json()
      : await res.text();
    if (!res.ok || status)
      console.log(path.split("?")[0], res.status, data?.message);
    assert(
      status ? res.status == status : res.ok,
      path + " " + res.status + " " + data?.requestId,
    );
    if (data.csrfToken) csrf = data.csrfToken;
    return data;
  }
  call.stream = (path, after) =>
    fetch(base + "/api/v1" + path, {
      headers: {
        accept: "text/event-stream",
        "Last-Event-ID": String(after),
        cookie: Object.entries(cookies)
          .map(([k, v]) => k + "=" + v)
          .join("; "),
      },
      signal: AbortSignal.timeout(8000),
    });
  call.login = async (password, user = "admin") => {
    await call("/auth/csrf");
    return await call("/auth/login", { username: user, password });
  };
  return call;
}
export const call = client();
export const range =
  "from=" +
  new Date(Date.now() - 3600000).toISOString() +
  "&to=" +
  new Date(Date.now() + 1000).toISOString();
