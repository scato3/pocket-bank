# 레슨 21b · 정산 파일 대사 1단계 — 가짜 상대 은행의 정산 파일

- 상태: 푸시
- 범위: fake-bank 한 모듈. 대사 작업(interbank-service, Spring Batch)은 2단계, compose·시스템 테스트 연결은 3단계

## 왜 필요한가

대외계는 송금 건마다 상대 은행에 조회해서 결과를 확정한다. 조회만으로는 하루치를 묶어 봐야 보이는 불일치를 잡지 못한다.

- 우리는 FAILED로 닫았는데 상대 은행은 입금했다. 상대 은행이 재시작해 조회가 NOT_FOUND를 준 경우가 그렇다
- 조회 응답에 금액이 없어 금액 차이를 못 본다
- 우리 기록에 없는 송금이 상대 은행에 있다

실무에서는 상대 은행이나 공동망이 하루가 끝난 뒤 "그날 처리한 거래 전체"를 정산 파일로 보내고, 은행은 배치로 자기 기록과 맞춘다. 이번 단계는 그 파일을 주는 쪽(가짜 상대 은행)을 만든다.

## 결정 (사용자 선택)

- 불일치 처리: **기록·알림만**. 돈은 움직이지 않고 사람이 확인한다(2단계)
- 구현 방식: **Spring Batch**(2단계). 파일을 임시 표에 읽어 넣고 SQL로 양쪽을 비교한다

이번 단계에서 직접 정한 규격:

| 항목 | 정한 것 | 이유 |
|---|---|---|
| 형식 | `H,정산일` / `D,요청 번호,금액` / `T,건수,합계` 한 줄씩(CSV) | 실무 정산 파일의 머리·내용·꼬리 구성. 꼬리로 받는 쪽이 잘린 파일을 알아본다 |
| 싣는 것 | 완료(COMPLETED)한 송금만, 요청 번호 순 | 정산은 실제로 돈이 오간 건만 다룬다. 순서를 고정해 같은 날 파일이 늘 같다 |
| 정산일 | 요청의 `requestedAt`을 한국 날짜(Asia/Seoul)로 자른 날 | 은행 앱이 보낸 시각이라 양쪽이 같은 기준으로 하루를 나눈다. 상대 은행 처리 시각으로 나누면 자정 근처 송금이 양쪽에서 다른 날로 간다 |
| 언제 주나 | 그날이 끝나고 처리 마감(10분)이 지난 뒤. 그 전에는 404 | 23:59에 받은 요청도 00:09까지 처리될 수 있다. 일찍 주면 빠진 파일이 된다 |
| 계좌번호 | 싣지 않음 | 대사는 요청 번호와 금액으로 충분하다. 파일·로그에 계좌번호가 퍼지지 않는다 |
| 전달 방식 | HTTP 내려받기 | 지금 상대 은행과 HTTP로 통신한다. 실무의 SFTP·공동망 파일 전송은 ALTERNATIVE |

## 운영 코드 (git diff 그대로, 테스트 코드 제외)

### `fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java`

**왜:** 처리 결과를 상태 문자열 대신 `Processed`(요청 번호·상태·금액·요청 시각)로 저장해 정산 파일을 만들 수 있게 했다. `GET /settlements/{date}`가 그날 완료한 송금을 머리·내용·꼬리로 돌려준다. 송금·조회 응답은 그대로다.

```diff
diff --git a/hyunsu/fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java b/hyunsu/fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java
index 519907d..dde399c 100644
--- a/hyunsu/fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java
+++ b/hyunsu/fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java
@@ -3,11 +3,17 @@ package com.pocketbank.fakebank;
 import java.math.BigDecimal;
 import java.time.Clock;
 import java.time.Instant;
+import java.time.LocalDate;
+import java.time.ZoneId;
+import java.util.Comparator;
+import java.util.List;
 import java.util.Map;
 import java.util.concurrent.ConcurrentHashMap;
 import org.slf4j.Logger;
 import org.slf4j.LoggerFactory;
+import org.springframework.format.annotation.DateTimeFormat;
 import org.springframework.http.HttpStatus;
+import org.springframework.http.MediaType;
 import org.springframework.http.ResponseEntity;
 import org.springframework.web.bind.annotation.GetMapping;
 import org.springframework.web.bind.annotation.PathVariable;
@@ -15,14 +21,17 @@ import org.springframework.web.bind.annotation.PostMapping;
 import org.springframework.web.bind.annotation.RequestBody;
 import org.springframework.web.bind.annotation.RestController;
 
-// 상대 은행 규격: 송금(같은 요청 번호는 한 번만 처리하고 같은 결과), 조회(없으면 404 NOT_FOUND), 처리 마감
+// 상대 은행 규격: 송금(같은 요청 번호는 한 번만 처리하고 같은 결과), 조회(없으면 404 NOT_FOUND), 처리 마감, 정산 파일
 // 처리 결과는 메모리에만 둔다. 다시 띄우면 지워져 그 전 송금은 조회에서 NOT_FOUND 가 된다
 @RestController
 class FakeBankController {
 
     private static final Logger log = LoggerFactory.getLogger(FakeBankController.class);
+    // 함정: 정산일은 요청의 requestedAt 을 한국 날짜로 자른 날이다. 은행 앱도 같은 기준으로 자기 송금을 모아야 맞는다
+    private static final ZoneId SETTLEMENT_ZONE = ZoneId.of("Asia/Seoul");
+    private static final MediaType TEXT_CSV = new MediaType("text", "csv");
 
-    private final Map<String, String> processed = new ConcurrentHashMap<>();
+    private final Map<String, Processed> processed = new ConcurrentHashMap<>();
     private final FakeBankProperties properties;
     private final Clock clock;
 
@@ -33,7 +42,11 @@ class FakeBankController {
 
     @PostMapping("/transfers")
     BankResponse transfer(@RequestBody BankRequest request) throws InterruptedException {
-        String status = processed.computeIfAbsent(request.requestId(), id -> decide(request));
+        String status = processed
+                .computeIfAbsent(
+                        request.requestId(),
+                        id -> new Processed(id, decide(request), request.amount(), request.requestedAt()))
+                .status();
         log.info("transfer requestId={} status={}", request.requestId(), status);
         Thread.sleep(properties.responseDelay());
         return new BankResponse(status);
@@ -41,11 +54,35 @@ class FakeBankController {
 
     @GetMapping("/transfers/{requestId}")
     ResponseEntity<BankResponse> inquire(@PathVariable String requestId) {
-        String status = processed.get(requestId);
-        if (status == null) {
+        Processed transfer = processed.get(requestId);
+        if (transfer == null) {
             return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new BankResponse("NOT_FOUND"));
         }
-        return ResponseEntity.ok(new BankResponse(status));
+        return ResponseEntity.ok(new BankResponse(transfer.status()));
+    }
+
+    // 머리(H, 정산일) · 완료한 송금(D, 요청 번호, 금액) · 꼬리(T, 건수, 합계). 받는 쪽은 꼬리로 파일이 잘리지 않았는지 본다
+    // 함정: 그날 마지막 요청도 처리 마감까지는 처리될 수 있어, 그 전에 주면 빠진 파일이 된다
+    @GetMapping("/settlements/{date}")
+    ResponseEntity<String> settlement(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
+        Instant dayEnd = date.plusDays(1).atStartOfDay(SETTLEMENT_ZONE).toInstant();
+        if (Instant.now(clock).isBefore(dayEnd.plus(properties.processingCutoff()))) {
+            return ResponseEntity.notFound().build();
+        }
+        List<Processed> completed = processed.values().stream()
+                .filter(transfer -> transfer.status().equals("COMPLETED"))
+                .filter(transfer -> LocalDate.ofInstant(transfer.requestedAt(), SETTLEMENT_ZONE).equals(date))
+                .sorted(Comparator.comparing(Processed::requestId))
+                .toList();
+        StringBuilder file = new StringBuilder("H,").append(date).append('\n');
+        BigDecimal total = BigDecimal.ZERO;
+        for (Processed transfer : completed) {
+            file.append("D,").append(transfer.requestId()).append(',').append(transfer.amount().toPlainString())
+                    .append('\n');
+            total = total.add(transfer.amount());
+        }
+        file.append("T,").append(completed.size()).append(',').append(total.toPlainString()).append('\n');
+        return ResponseEntity.ok().contentType(TEXT_CSV).body(file.toString());
     }
 
     private String decide(BankRequest request) {
@@ -62,4 +99,6 @@ class FakeBankController {
             String requestId, String bankCode, String accountNumber, BigDecimal amount, Instant requestedAt) {}
 
     record BankResponse(String status) {}
+
+    private record Processed(String requestId, String status, BigDecimal amount, Instant requestedAt) {}
 }
```

## 테스트

| 테스트 | 확인하는 것 |
|---|---|
| `FakeBankSettlementTest` 그날_완료한_송금만_요청_번호_순으로_싣고_끝에_건수와_합계를_붙인다 (새로) | 거절 건 제외, 한국 날짜 경계(23:59:59 포함, 다음 날 00:00·전날 완료 건 제외), 요청 번호 순, 꼬리 건수·합계 |
| `FakeBankSettlementTest` 완료한_송금이_없는_날도_머리와_꼬리는_준다 (새로) | 빈 날은 `T,0,0`. 받는 쪽이 "파일 없음"과 "거래 없음"을 구분한다 |
| `FakeBankSettlementTest` 그날이_끝나고_처리_마감이_지나기_전에는_파일이_없다 (새로) | 자정 직전과 마감 1초 전에는 404 |

## 검증

- 재현: 새 테스트 3개 중 파일 내용을 보는 2개가 엔드포인트가 없어 실패 → 구현 뒤 통과. 404 테스트는 처음부터 통과(엔드포인트가 없어도 404)라 아래 돌연변이로 확인했다
- 돌연변이 6개 모두 잡힘: 준비 시각 검사 제거, 처리 마감 대기 제거, 거절 건 포함, 정산일을 UTC로 자름, 정렬 제거, 정산일 하한 제거(`requestedAt < 다음 날 0시`만 봄)
- `./gradlew check`: 종료 코드 0. fake-bank 테스트 7개(기존 4, 새로 3)

## 검토 결과

반례만 찾는 비판 에이전트 2개.

- **MUST FIX**: 없음
- **SHOULD IMPROVE (고침)**: 전날 송금이 날짜 필터가 아니라 처리 마감 거절로 빠져, 정산일 하한이 검증되지 않았다. 전날 시각에 보내 완료로 만들도록 테스트를 고치고, 하한 제거 돌연변이가 잡히는 것을 확인했다
- **DEFER**
  - 가짜 은행을 다시 띄우면 메모리가 지워져 전날 파일이 `T,0,0`으로 정상처럼 나간다. 대사 쪽에선 우리 SUCCEEDED 전부가 "상대에 없음"이 된다. 3단계(compose·시스템 테스트)에서 재시작 시나리오를 다룰 때 "기동 전 날짜는 파일 없음"으로 막는다
  - "아직 준비 안 됨"과 잘못된 경로가 둘 다 본문 없는 404다. 2단계에서 받는 쪽 재시도 규칙을 정하며 본문 규격을 맞춘다
  - 입력 검증 없음: 금액이 빠진 완료 건은 그날 파일을 500으로 만들고, 요청 번호에 `,`·줄바꿈이 있으면 줄이 깨진다. 은행 앱은 UUID와 원 단위 금액만 보내 지금 경로에선 생기지 않는다
  - 파일을 만드는 순간과 처리 마감 직전 송금이 겹치면(`computeIfAbsent` 계산 중) 그 건이 빠질 수 있다. 마이크로초 창이고 가짜 은행이라 두었다
- **ALTERNATIVE**
  - 금액은 받은 표기 그대로 싣는다(`700.00`이면 `700.00`). 대사 쪽은 문자열이 아니라 `compareTo`로 비교한다(2단계)
  - 실무 파일 전달은 SFTP·공동망 파일 전송이고 파일을 한 번 만들어 고정한다. 여기선 요청마다 다시 만든다
- **KEEP**: 송금 멱등성·조회 응답·은행 앱의 결과 분류(UNKNOWN/REJECTED)는 바뀌지 않았다. 처리 마감 경계와 파일 준비 시각이 맞물려, 파일을 준 뒤 그날 송금이 새로 완료되지 않는다

## 바뀐 파일

- `fake-bank/src/main/java/com/pocketbank/fakebank/FakeBankController.java`
- `fake-bank/src/test/java/com/pocketbank/fakebank/FakeBankSettlementTest.java` (새로)
- `docs/changes/21b-settlement-file-1-fake-bank.md` (새로)

## 남은 작업

- 2단계 interbank-service: Spring Batch 대사 작업(파일 내려받기 → 임시 표 → 양쪽 비교 → 불일치 기록·알림), 날짜별 중복 실행 방지
- 3단계: compose·시스템 테스트로 끝에서 끝까지 연결
