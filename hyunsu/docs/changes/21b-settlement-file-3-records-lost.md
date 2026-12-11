# 레슨 21b · 정산 파일 대사 3단계 — 가짜 은행 재시작으로 잃은 날 가르기

- 상태: 푸시
- 범위: fake-bank 한 모듈(+ ROADMAP, 2단계 보고서 표기 하나)

## 문제

가짜 상대 은행은 처리 결과를 메모리에만 둔다. 다시 띄우면 그 전 송금이 지워지는데, 그날 정산 파일은 `H,날짜 / T,0,0`이라는 정상 빈 파일로 나갔다. 꼬리 검사도 통과하므로 대외계 대사는 그날 우리 SUCCEEDED 전부를 "상대에 없음"으로 기록했다. 거래가 정말 없던 날과 기록을 잃은 날이 구분되지 않았다.

- 재현: 12-07 12:00(한국)에 다시 띄운 은행에 12-07·12-06 파일을 물으면 200 빈 파일 → 새 테스트 실패. 고친 뒤 410

## 결정 (사용자 지시)

- 3단계 범위: 가짜 은행 재시작 막기와 마무리(선택지 1)
- 데이터가 유실된 날짜에는 정상 빈 정산 파일을 주지 않는다
- 재시작한 당일의 그 전 거래도 잃었을 수 있으므로 날짜 경계를 검증한다
- 거래가 없는 날과 기록을 잃은 날을 구분한다
- 가능하면 테스트 전용 Clock·스케줄 설정을 쓴 시스템 테스트를 검토한다
- 시스템 테스트를 위해 인증 없는 운영 API를 추가하지 않는다. 수동 대사 실행 API는 인증·인가·운영 기능 때 추가한다

이번 단계에서 정한 규칙:

| 경우 | 응답 | 이유 |
|---|---|---|
| 은행이 그 정산일 0시(한국)보다 늦게 떴다 | 410 `RECORDS_LOST` | 0시부터 뜬 시각까지 받은 송금이 지워졌을 수 있다. 재시작한 당일도 포함 |
| 그날이 끝나고 처리 마감(10분)이 안 지났다 | 404 | 아직 처리될 송금이 있다 |
| 정상, 거래 없음 | 200 `H,날짜 / T,0,0` | 거래가 없는 날 |

- 정확히 0시에 뜬 은행은 그날을 처음부터 기록했으므로 온전한 날이다
- 410을 404보다 먼저 본다. 잃은 날은 기다려도 파일이 생기지 않는다

## 운영 코드 (git diff 그대로, 테스트 코드 제외)

### `fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java`

**왜:** 뜬 시각(`startedAt`)을 기억하고, 그 정산일 0시(한국)보다 늦게 떴으면 410을 준다. 빈 파일과 구분된다.

```diff
diff --git a/hyunsu/fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java b/hyunsu/fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java
index dde399c..4269421 100644
--- a/hyunsu/fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java
+++ b/hyunsu/fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java
@@ -34,10 +34,12 @@ class FakeBankController {
     private final Map<String, Processed> processed = new ConcurrentHashMap<>();
     private final FakeBankProperties properties;
     private final Clock clock;
+    private final Instant startedAt;
 
     FakeBankController(FakeBankProperties properties, Clock clock) {
         this.properties = properties;
         this.clock = clock;
+        this.startedAt = Instant.now(clock);
     }
 
     @PostMapping("/transfers")
@@ -63,9 +65,14 @@ class FakeBankController {
 
     // 머리(H, 정산일) · 완료한 송금(D, 요청 번호, 금액) · 꼬리(T, 건수, 합계). 받는 쪽은 꼬리로 파일이 잘리지 않았는지 본다
     // 함정: 그날 마지막 요청도 처리 마감까지는 처리될 수 있어, 그 전에 주면 빠진 파일이 된다
+    // 함정: 그날 0시보다 늦게 떴으면 그 전에 받은 송금이 지워졌다. 빈 파일을 주면 거래가 없는 날로 보여 410 으로 가른다
     @GetMapping("/settlements/{date}")
     ResponseEntity<String> settlement(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
+        Instant dayStart = date.atStartOfDay(SETTLEMENT_ZONE).toInstant();
         Instant dayEnd = date.plusDays(1).atStartOfDay(SETTLEMENT_ZONE).toInstant();
+        if (startedAt.isAfter(dayStart)) {
+            return ResponseEntity.status(HttpStatus.GONE).contentType(MediaType.TEXT_PLAIN).body("RECORDS_LOST");
+        }
         if (Instant.now(clock).isBefore(dayEnd.plus(properties.processingCutoff()))) {
             return ResponseEntity.notFound().build();
         }
```

### `ROADMAP.md`

**왜:** 진행 순서 8번 완료 표시와 21b 레슨 항목. 대외계가 410을 따로 다루지 않는다는 점을 통과 기준에 그대로 적었다.

```diff
diff --git a/hyunsu/ROADMAP.md b/hyunsu/ROADMAP.md
index 5f93210..e3a4bda 100644
--- a/hyunsu/ROADMAP.md
+++ b/hyunsu/ROADMAP.md
@@ -20,7 +20,7 @@
 5. Resilience4j와 서비스 간 장애 대응(17) ✅
 6. Transactional Outbox와 Kafka 이벤트 처리(20·21) ✅ (아웃박스 테이블 대신 커밋 뒤 발행 + 원장 기반 누락 대사, 사용자 결정)
 7. Redisson 분산락 ✅ (21a, 한 계좌에 몰린 거래를 커넥션 밖에서 줄 세움)
-8. Spring Batch 외부 은행 정산 파일 대사
+8. Spring Batch 외부 은행 정산 파일 대사 ✅ (21b, 상대 은행 하루치 파일과 송금 건을 맞춰 불일치를 기록·알림)
 9. FEP·금융 공동망 전문 통신(3.5부·3.6부). MSA·Kafka 뒤로 미룬다
 
 기술은 그 기술이 푸는 실제 문제를 재현하면서 들인다. 문제가 없는데 쓰려고 억지로 넣지 않는다. 11d 캐시·12 감사 로그·18·19·6부는 이 순서 뒤에 다시 고른다.
@@ -592,6 +592,11 @@ HTTP 타행 송금(13~15)에서 "결과 모름 · 재시도 · 보상"을 먼저
 - 재현: 한 계좌 행 락을 쥔 동안 그 계좌 입금 12건 → 다른 계좌 입금이 1초 안에 끝나지 않음
 - 통과 기준: 같은 상황에서 다른 계좌 입금이 1초 안에 끝나고, 몰린 계좌는 DB 락에서 한 건만 기다린다
 
+### 21b. 정산 파일 대사 — Spring Batch ✅ (`21b-settlement-file-1-fake-bank.md` · `-2-interbank.md` · `-3-records-lost.md`)
+- 개념: 건별 조회로는 하루치를 묶어 봐야 보이는 차이(우리는 실패인데 상대는 완료, 금액 차이, 한쪽에만 있음)를 못 잡는다. 상대 은행의 하루치 정산 파일을 받아 검사하고(머리·꼬리 건수·합계) 청크로 실은 뒤 SQL로 맞대어 불일치를 기록·알린다. 돈은 움직이지 않는다(사용자 결정). 정산일마다 작업 인스턴스 하나라 같은 날은 한 번만 끝나고, 실패한 날은 실패한 단계·청크부터 잇는다
+- 재현: 네 종류 불일치(5건)가 섞인 날을 대사 → 작업이 없으면 어디에도 남지 않음
+- 통과 기준: 종류별로 기록되고 건수 알림 한 번. 깨진 파일은 한 줄도 싣지 않음. 중간 청크에서 실패해도 다음 회차가 이어서 끝냄. 상대 은행이 기록을 잃은 날은 빈 파일이 아니라 410 이라 대외계가 대사 실패로 알림(410 을 따로 다루지는 않음)
+
 ---
 
 ## 6부 — 보안·운영
```

## 테스트

| 테스트 | 확인하는 것 |
|---|---|
| `FakeBankSettlementTest` 다시_띄운_날과_그_전_날짜는_기록을_잃었다고_답하고_빈_파일을_주지_않는다 (새로) | 12-07 12:00(한국)에 다시 뜸 → 12-07·12-06은 410 `RECORDS_LOST`, 12-08은 거래가 없어도 200 빈 파일 |
| 〃 한국_새벽에_다시_뜬_날도_기록을_잃은_날이다 (새로) | 12-07 05:00(한국, UTC로는 12-06) 재시작 → 12-07은 410. 경계를 UTC로 계산하면 잡힌다 |
| 〃 정산일_0시에_뜬_은행은_그날을_온전히_기록했다 (새로) | 0시 정각에 뜨면 그날은 200, 전날은 410 |
| 〃 기존 3개 (수정) | 은행이 정산일 0시에 뜬 것으로 시작하도록 고쳤다. 전날 송금도 뜬 직후 보낸다 |

## 검증

- 재현: 기록을 잃은 날 테스트 2개 실패(200 빈 파일) → 고친 뒤 통과
- 돌연변이 12개 모두 잡힘:
  - 잃은 날 판정: 판정 제거, 0시 정각도 잃은 날로, 재시작 당일 제외, 매 요청 시각으로 판정, 410 대신 404, 경계를 UTC로
  - 기존: 준비 시각, 처리 마감 대기, 거절 건 포함, 정산일 UTC, 정산일 하한, 정렬
- `./gradlew check`: 종료 코드 0. fake-bank 테스트 10개

## 시스템 테스트 검토

처음에는 "운영 코드에 고리(시계 조정 설정, 수동 실행 API)를 달지 않으면 실제 프로세스끼리 대사를 돌릴 수 없다"고 판단했다. 비판 에이전트가 이를 반박했고, 확인해 보니 맞다. 지금 설정만으로 된다.

- 실행 주기: `RunningServices`가 이미 다른 예약 작업 cron을 환경 변수로 바꾼다(`POCKETBANK_INTERBANKRECOVERY_CRON`). 같은 방식으로 `POCKETBANK_SETTLEMENTRECONCILIATION_CRON`을 매초로 바꾼다
- 날짜: 대사는 한국 날짜로 어제부터 7일 전까지만 돈다. API로는 `requested_at`을 정할 수 없다. 그러나 테스트가 대외계 DB 소유자 접속을 이미 갖고 있어 어제 날짜 송금 건을 직접 넣을 수 있다
- 상대 은행: 시스템 테스트는 fake-bank jar 대신 WireMock을 쓴다. 어제 정산 파일을 원하는 내용으로 줄 수 있다
- 안 되는 것: fake-bank jar로는 200 정산 파일을 끝까지 볼 수 없다. 새로 뜬 은행에는 지난 날짜가 모두 410이고, 오늘 파일은 다음 날 00:10 뒤에 나온다. `-Duser.timezone`은 효과가 없다(`Clock.systemUTC()`와 고정된 한국 시간대를 쓴다)
- 한국 0시를 넘기며 돌면 "어제"가 바뀌어 흔들릴 수 있다. 0시 근처에서는 날짜를 실행 전후로 두 번 계산해 다르면 다시 하는 식으로 막는다

→ 운영 API·시계 설정 없이 system-test 모듈 단계로 만들 수 있다. 다음 단계로 둔다.

## 검토 결과

반례만 찾는 비판 에이전트 2개.

- **MUST FIX (고침)**
  - ROADMAP "다섯 종류 불일치": 종류는 넷이고 5는 건수다. 2단계 보고서의 같은 표기도 고쳤다
  - ROADMAP 통과 기준이 대외계가 410을 구분하는 것처럼 읽혔다. 대외계는 410을 404·5xx와 같은 실패로 다룬다 → 그대로 적었다
  - ROADMAP이 가리키는 이 보고서가 없었다 → 작성
- **SHOULD IMPROVE (고침)**
  - 경계를 UTC로 계산해도 테스트가 통과했다(재시작 시각이 모두 한국 09시 이후) → 한국 새벽 재시작 테스트를 더했다
  - 같은 설명이 클래스·메서드 주석에 두 번, 응답 코드 목록 주석은 코드를 다시 적은 것 → 정리
- **SHOULD IMPROVE (다음 단계로)**
  - 대외계는 410을 일시 장애처럼 다룬다. 다시 받아도 결과가 안 바뀌는데 7일 동안 매시 실패 알림이 나가고(재시작 첫날 최대 약 23회 × 7일), 404·5xx와 같은 fingerprint라 운영자가 기록 손실을 가려내지 못한다. 7일이 지나면 그 날짜는 기록 없이 대사 대상에서 빠진다. 바뀌기 전에는 불일치 알림 한 번으로 끝났으니 알림 소음은 오히려 늘었다 → interbank-service에서 410을 "대사 불가"로 한 번 기록·알리는 단계가 필요하다
- **DEFER**
  - 은행 앱 시계가 가짜 은행보다 앞서고, 하필 0시 정각에 다시 뜨면 0시 직후 요청 시각의 송금이 빠진 채 200이 나갈 수 있다. 같은 호스트 시계(로컬 compose)에서는 생기지 않는다. 실제 시계 차는 확인 안 함
- **KEEP**
  - 0시 정각에 뜬 날은 온전한 날(`isAfter`), 410을 404보다 먼저 보는 순서, 요청 시각이 뜬 시각보다 앞선 송금이 재시작 뒤 들어오는 경우(그 날짜는 410에 포함)

## 바뀐 파일

- `fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java`
- `fake-bank/src/test/java/com/pocketbank/fakebank/FakeBankSettlementTest.java`
- `ROADMAP.md`
- `docs/changes/21b-settlement-file-2-interbank.md` (불일치 종류 수 표기)
- `docs/changes/21b-settlement-file-3-records-lost.md` (새로)

## 남은 작업

- interbank-service: 410(`RECORDS_LOST`)을 "대사 불가"로 한 번 기록·알리고 매시 다시 받지 않기
- system-test: cron 환경 변수 + DB 직접 입력 + WireMock 정산 파일로 실제 프로세스끼리 대사 확인(운영 API 없이)
- 수동 대사 실행 API: 인증·인가·운영 기능 레슨에서
