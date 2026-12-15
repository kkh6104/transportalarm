# 실시간 운행 정보 프록시 (Cloudflare Worker)

앱에 공공데이터 API 키를 넣지 않기 위해, 앱이 쓰는 실시간 API 두 개만 대신 호출합니다.

| 경로 | 원본 API |
| --- | --- |
| `GET /bus/positions?routeId=100100118` | 서울시 버스위치정보조회 `getBusPosByRtid` |
| `GET /subway/positions?line=2호선` | 서울시 지하철 실시간 열차 위치정보 `realtimePosition` |
| `GET /health` | 상태 확인 |

- 키는 Cloudflare Secrets 에만 저장합니다(`DATA_GO_KR_KEY`, `SEOUL_DATA_KEY`).
- 정해진 경로와 입력값만 받습니다. 그 밖의 요청은 400/404 로 거절합니다.
- 접속 IP 당 60초에 30회로 제한합니다(Workers Rate Limiting 바인딩).
- 같은 노선·호선 응답은 15초 동안 캐시해, 사용자가 늘어도 원본 API 일일 한도를 덜 씁니다.

## 배포

Node.js 18 이상이 필요합니다.

```
cd worker
npm install
npx wrangler login                       # 브라우저에서 Cloudflare 로그인
npx wrangler secret put DATA_GO_KR_KEY   # 공공데이터포털 인증키 입력
npx wrangler secret put SEOUL_DATA_KEY   # 열린데이터광장 인증키 입력
npx wrangler deploy                      # https://transportalarm-proxy.<계정>.workers.dev
```

배포 주소를 프로젝트 루트 `local.properties` 에 넣고 앱을 다시 빌드합니다.

```
REALTIME_PROXY_URL=https://transportalarm-proxy.<계정>.workers.dev
```

## 테스트

```
npm test
```
