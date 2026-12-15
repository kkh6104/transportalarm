import { test } from "node:test";
import assert from "node:assert/strict";
import worker, { upstreamFor } from "../src/index.js";

const env = { DATA_GO_KR_KEY: "abc+def/=", SEOUL_DATA_KEY: "seoulkey123" };
const ctx = { waitUntil() {} };

test("버스 위치 요청은 키를 붙여 원본 주소로 바꿉니다", () => {
  const t = upstreamFor(new URL("https://w.dev/bus/positions?routeId=100100118"), env);
  assert.match(t.url, /getBusPosByRtid\?serviceKey=abc%2Bdef%2F%3D&busRouteId=100100118&resultType=json$/);
});

test("지하철 호선은 허용 목록만 받습니다", () => {
  assert.ok(upstreamFor(new URL("https://w.dev/subway/positions?line=2호선"), env).url.includes("%ED%98%B8%EC%84%A0"));
  assert.ok(upstreamFor(new URL("https://w.dev/subway/positions?line=../x"), env).error);
});

test("잘못된 입력과 없는 경로는 거절합니다", async () => {
  for (const path of ["/bus/positions?routeId=abc", "/bus/positions", "/other", "/subway/positions?line=3"]) {
    const res = await worker.fetch(new Request("https://w.dev" + path), env, ctx);
    assert.ok(res.status === 400 || res.status === 404, path);
  }
  const post = await worker.fetch(new Request("https://w.dev/bus/positions?routeId=1", { method: "POST" }), env, ctx);
  assert.equal(post.status, 405);
});

test("호출 제한에 걸리면 429", async () => {
  const limited = { ...env, RATE_LIMITER: { limit: async () => ({ success: false }) } };
  const res = await worker.fetch(new Request("https://w.dev/bus/positions?routeId=100100118"), limited, ctx);
  assert.equal(res.status, 429);
});

test("원본 응답을 그대로 넘기되 키는 가립니다", async () => {
  const realFetch = globalThis.fetch;
  globalThis.fetch = async (u) => new Response(JSON.stringify({ echo: String(u), msgBody: { itemList: [] } }));
  try {
    const res = await worker.fetch(new Request("https://w.dev/subway/positions?line=2호선"), env, ctx);
    assert.equal(res.status, 200);
    const text = await res.text();
    assert.ok(!text.includes("seoulkey123"));
    assert.equal(res.headers.get("cache-control"), "public, max-age=15");
  } finally {
    globalThis.fetch = realFetch;
  }
});
