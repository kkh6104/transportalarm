# 내리기 전에 — 정거장 기준 하차 알람 (Android)

서울 버스·지하철을 탔을 때 GPS 위치를 노선의 정류장 순서와 대조해, 내릴 곳 몇 정거장 전에 알람을 울리는 안드로이드 앱입니다.

- Kotlin, Jetpack Compose, Room, FusedLocationProvider, 포그라운드 서비스(location)
- minSdk 26, targetSdk 36, compileSdk 37.2, AGP 9.5.3, Gradle 9.9.4, JDK 17 이상
- 서버 없음. 노선 데이터는 앱 안의 SQLite(`assets/databases/transit.db`)에 들어갑니다.

## 처음 실행하는 순서

1. **인증키 받기**
   - [공공데이터포털](https://www.data.go.kr/data/15000193/openapi.do) `서울특별시_노선정보조회 서비스` 활용신청(자동승인)
   - 같은 곳에서 `서울특별시_버스위치정보조회 서비스`(실시간 보완용)도 신청
   - [서울 열린데이터광장](https://data.seoul.go.kr) 인증키(지하철 역 목록·좌표, 지하철 실시간 위치)
2. **`local.properties` 설정** (프로젝트 루트, git 에 올리지 않음)
   ```
   # 데이터 스크립트(tools/build_transit_db.py)만 씀. 앱에는 들어가지 않음
   DATA_GO_KR_KEY=공공데이터포털 일반 인증키(Decoding 값)
   SEOUL_DATA_KEY=열린데이터광장 인증키
   # 앱이 실시간 운행 정보를 받을 프록시 주소 (worker/README.md 참고)
   REALTIME_PROXY_URL=https://transportalarm-proxy.<계정>.workers.dev
   ```
   Android Studio 가 `sdk.dir=...` 줄을 자동으로 넣어 줍니다.
3. **노선 데이터 만들기** (Python 3.9 이상, 추가 패키지 없음)
   ```
   python tools/build_transit_db.py
   ```
   `app/src/main/assets/databases/transit.db` 가 생깁니다(앱에 넣는 예비 데이터, 없어도 앱이 처음 실행할 때 내려받음). 개발계정 일일 한도(1,000건)에 걸려 멈추면
   다음 날 같은 명령을 다시 실행하면 캐시(`tools/.cache`)를 이용해 이어서 받습니다.
4. **Android Studio 로 열고 실기기에서 실행**

## 노선 데이터 자동 갱신

노선도가 바뀌어도 앱을 다시 배포하지 않도록, 데이터는 GitHub Releases 로 따로 내보냅니다.

1. `.github/workflows/update-transit-data.yml` 이 매월 2~4일 03:00(KST)에 실행됩니다.
   버스 API 개발계정 한도(하루 1,000건) 때문에 하루에 다 못 받으면 Actions 캐시에 이어 쌓고 다음 날 마저 받습니다.
2. 다 받으면 `transit.db` 와 버전 정보 `transit-data.json` 을 `transit-data` 릴리스에 올립니다. 내용이 지난번과 같으면 올리지 않습니다.
   다음 경우에는 올리지 않고 실패로 끝납니다.
   - 버스·지하철 중 하나라도 최소 규모(`MIN_COUNTS`: 지하철 노선 20개·경로 정류장 1,500개, 버스 노선 500개·경로 정류장 20,000개)에 못 미칠 때
   - 노선·방향·정류장 수가 전체로든 교통수단별로든 지난번보다 10% 넘게 줄었을 때(`tools/compare_manifest.py`)
   - 이미 배포한 릴리스가 있는데 지난 버전 정보를 받지 못해 비교할 수 없을 때

   줄어든 원인을 확인했다면 수동 실행에서 `allow_shrink` 를 켜서 올릴 수 있습니다. 검사 테스트: `python -m unittest discover -s tools/tests`
3. 앱은 하루 한 번 `transit-data.json` 을 확인해, 더 새 버전이면 DB 를 내려받아 크기·SHA-256·표 구조를 검사합니다.
   검사를 통과한 파일은 다음에 앱 프로세스가 시작될 때 적용됩니다. 앱에 넣어 둔 DB 가 없으면 바로 내려받아 씁니다.

필요한 저장소 Secrets: `DATA_GO_KR_KEY`, `SEOUL_DATA_KEY`.
Actions 탭에서 `Update transit data` 를 수동 실행할 때 `smoke_only` 를 켜면 API 접속만 확인합니다.

## 화면

| 화면 | 내용 |
| --- | --- |
| 탑승 시작 | 현재 위치 300m 안 정류장을 지나는 노선·방면 후보. 이동 중이면 진행 방향이 맞는 노선을 위로. "직접 찾기"로 노선 번호 검색 |
| 하차 알람 설정 | 내릴 정류장, 몇 정거장 전(1~5), 소리/진동/둘 다, 울리는 시간(1·2·3·5분), 5초 미리 듣기, 권한 점검 |
| 탑승 중 | 남은 정거장, 다음 정류장, 위치 수신 상태, 마지막 확인 지점, 정류장 목록 |
| 하차 알림 | 잠금 화면 위 전체 화면 알림. 알람 끄기 / 탑승 종료 |

## 동작 방식

- **추적**: 탑승 중에만 포그라운드 서비스가 5초 간격으로 위치를 받습니다. 현재 위치를 정류장 사이 선분에 투영해 마지막으로 지난 정류장을 정하고, 진행은 앞으로만 움직입니다(`tracking/ProgressTracker.kt`).
- **GPS 약함**: 45초 넘게 노선 위 위치를 못 받으면 실시간 운행 정보로 보완합니다.
  앱에는 API 키가 없고, Cloudflare Worker 프록시(`worker/`)가 키를 가지고 대신 호출합니다.
  - 버스: `getBusPosByRtid` 로 탑승 버스(차량 ID)를 골라 그 위치를 따라갑니다.
  - 지하철: `realtimePosition` 으로 내 열차를 찾습니다. 방향은 종착역이 진행 방향 앞에 있는 열차들의 상하행 값으로 정합니다(2호선은 외선·내선 이름으로).
    GPS 가 잡히는 동안에는 내 위치와 같은 역에 있는 열차를 미리 찾아 둡니다. GPS 가 끊긴 뒤에는 지난 시간만큼 갈 수 있는 범위 안에서 후보가 하나뿐이고 앞으로 두 번 이상 움직였을 때만 확정합니다.
    후보가 둘 이상이면 잘못 고르지 않도록 확정하지 않고 "위치 확인 불가"로 둡니다.
  - 프록시 주소가 없거나 응답이 없으면 "위치 확인 불가 · 마지막 확인 지점"을 표시합니다.
- **알람**: 남은 정거장이 설정값 이하가 되는 첫 순간 한 번만 울리고, 지정 시간이 지나면 자동으로 멈춥니다. 알림의 "알람 끄기"로 즉시 끌 수 있습니다.
  진행 위치, 확정한 차량, 알람 시작 시각을 저장합니다. 시스템이 서비스를 다시 시작해도 처음부터 세지 않고,
  알람이 울리던 중(또는 울리기 직전)이었다면 남은 시간만큼 이어서 울립니다. 이미 껐거나 끝난 알람은 다시 울리지 않습니다.

## 알려진 한계

- 지하철은 서울교통공사 노선(1~8호선, 9호선 2·3단계)만 들어갑니다. 코레일·민자 노선(9호선 1단계, 신분당선, 공항철도, 경의중앙선 등)은 아직 없습니다.
- 지하 구간은 GPS 가 거의 잡히지 않으므로 지하철 추적은 실시간 프록시(`REALTIME_PROXY_URL`)가 있어야 제대로 동작합니다.
- 2호선 외선/내선 방향 이름, 6호선 응암순환 구간, 지선 연결 방식은 역 코드 순서로 추정한 것이라 실제 데이터로 확인이 필요합니다.
- 실시간 위치 API(`ws.bus.go.kr`, `swopenapi.seoul.go.kr`)는 HTTPS 를 지원하지 않습니다(2026-12 확인, 443 포트 응답 없음).
  앱 ↔ Cloudflare 구간은 HTTPS 이지만, Cloudflare ↔ API 서버 구간은 HTTP 평문입니다. 오가는 내용은 공개 운행 정보와 서버에 보관된 API 키뿐이고, 앱 사용자 정보는 지나가지 않습니다.
- 노선 데이터 생성 스크립트도 `ws.bus.go.kr`, `openapi.seoul.go.kr:8088` 을 HTTP 로 부릅니다. GitHub Actions 에서 돌 때 API 키가 평문으로 전송되므로,
  키가 새면 공공데이터포털·열린데이터광장에서 재발급하세요(호출 한도 소진 외에 큰 피해는 없는 조회용 키입니다).
- 역사마스터 API 의 필드명(BLDN_NM, ROUTE, LAT, LOT)은 추정입니다. 맞지 않으면 `--subway-coords 역좌표.csv`(열: 역명,호선,위도,경도)로 대신 넣을 수 있습니다.

## 출처

- 서울특별시_노선정보조회 서비스: https://www.data.go.kr/data/15000193/openapi.do
- 서울특별시_버스위치정보조회 서비스: https://www.data.go.kr/catalog/15000332/openapi.json
- 서울교통공사 노선별 지하철역 정보: https://data.seoul.go.kr/dataList/OA-15442/S/1/datasetView.do
- 서울시 지하철 실시간 열차 위치정보: https://data.seoul.go.kr/dataList/OA-12601/S/1/datasetView.do
