/**
 * 내리기 전에 — 실시간 운행 정보 프록시
 *
 * 앱에 API 키를 넣지 않기 위해, 앱이 쓰는 두 가지 실시간 API 만 대신 호출합니다.
 *   GET /bus/positions?routeId=100100118   서울시 버스위치정보조회 getBusPosByRtid
 *   GET /subway/positions?line=2호선        서울시 지하철 실시간 열차 위치정보 realtimePosition
 *
 * Secrets (wrangler secret put): DATA_GO_KR_KEY, SEOUL_DATA_KEY
 * 보호 장치: 경로·입력값 화이트리스트, 접속 IP 별 호출 제한, 같은 요청 15초 캐시
 */

const CACHE_SECONDS = 15;

// 실시간 위치 API 가 받는 호선 이름(서울교통공사·코레일·민자 노선)
export const SUBWAY_LINES = new Set([
  "1호선", "2호선", "3호선", "4호선", "5호선", "6호선", "7호선", "8호선", "9호선",
  "경의중앙선", "공항철도", "경춘선", "수인분당선", "신분당선", "우이신설선", "서해선",
  "경강선", "GTX-A", "신림선",
]);

function json(status, body, extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", ...extraHeaders },
  });
}

/** 공공데이터포털 키는 인코딩된 값/안 된 값 두 가지가 있어 % 가 있으면 그대로 씁니다. */
function encodeKey(key) {
  return key.includes("%") ? key : encodeURIComponent(key);
}

/** 요청을 원본 API 주소로 바꿉니다. 허용하지 않는 요청이면 오류 응답을 돌려줍니다. */
export function upstreamFor(url, env) {
  if (url.pathname === "/bus/positions") {
    const routeId = url.searchParams.get("routeId") ?? "";
    if (!/^\d{6,12}$/.test(routeId)) return { error: json(400, { error: "routeId 는 숫자여야 합니다" }) };
    if (!env.DATA_GO_KR_KEY) return { error: json(503, { error: "버스 API 키가 설정되지 않았습니다" }) };
    return {
      cacheKey: `bus:${routeId}`,
      url: `http://ws.bus.go.kr/api/rest/buspos/getBusPosByRtid?serviceKey=${encodeKey(env.DATA_GO_KR_KEY)}` +
        `&busRouteId=${routeId}&resultType=json`,
    };
  }
  if (url.pathname === "/subway/positions") {
    const line = url.searchParams.get("line") ?? "";
    if (!SUBWAY_LINES.has(line)) return { error: json(400, { error: "지원하지 않는 호선입니다" }) };
    if (!env.SEOUL_DATA_KEY) return { error: json(503, { error: "지하철 API 키가 설정되지 않았습니다" }) };
    return {
      cacheKey: `subway:${line}`,
      url: `http://swopenapi.seoul.go.kr/api/subway/${encodeURIComponent(env.SEOUL_DATA_KEY)}` +
        `/json/realtimePosition/0/100/${encodeURIComponent(line)}`,
    };
  }
  return { error: json(404, { error: "없는 경로입니다" }) };
}

export default {
  async fetch(request, env, ctx) {
    if (request.method !== "GET") return json(405, { error: "GET 만 허용합니다" });
    const url = new URL(request.url);
    if (url.pathname === "/health") return json(200, { ok: true });

    const target = upstreamFor(url, env);
    if (target.error) return target.error;

    // 접속 IP 별 호출 제한
    if (env.RATE_LIMITER) {
      const ip = request.headers.get("cf-connecting-ip") ?? "unknown";
      const { success } = await env.RATE_LIMITER.limit({ key: ip });
      if (!success) return json(429, { error: "요청이 너무 많습니다. 잠시 후 다시 시도해 주세요" }, { "retry-after": "60" });
    }

    // 같은 노선/호선 응답은 15초 동안 공유합니다(원본 API 일일 한도 절약).
    const cache = globalThis.caches?.default;
    const cacheRequest = new Request(`https://cache.internal/${encodeURIComponent(target.cacheKey)}`);
    if (cache) {
      const hit = await cache.match(cacheRequest);
      if (hit) return hit;
    }

    let upstream;
    try {
      upstream = await fetch(target.url, { headers: { accept: "application/json" } });
    } catch {
      return json(502, { error: "원본 API 에 연결하지 못했습니다" });
    }
    const body = await upstream.text();
    // 원본 응답이 키를 되돌려 주는 경우에 대비해 지웁니다.
    const safe = [env.DATA_GO_KR_KEY, env.SEOUL_DATA_KEY]
      .filter(Boolean)
      .reduce((text, key) => text.split(key).join("***").split(encodeKey(key)).join("***"), body);
    if (!upstream.ok) return json(502, { error: `원본 API 오류 ${upstream.status}` });

    const response = new Response(safe, {
      status: 200,
      headers: {
        "content-type": "application/json; charset=utf-8",
        "cache-control": `public, max-age=${CACHE_SECONDS}`,
      },
    });
    if (cache) ctx.waitUntil(cache.put(cacheRequest, response.clone()));
    return response;
  },
};
