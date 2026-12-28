import { call, pass, origin } from "./api.mjs";
import assert from "node:assert/strict";
assert.equal(origin, "http://127.0.0.1:18184");
assert.equal((await fetch(origin + "/health")).status, 503);
console.log("health 503");
await call("/auth/csrf");
await call(
  "/auth/login",
  {
    username: "admin",
    password: process.env.STAROPS_TEST_PASSWORD ?? "123456",
  },
  "POST",
  503,
);
console.log("management outage login rejected");
