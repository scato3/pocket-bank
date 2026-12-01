# 레슨 8a · ⑤-c 거래 취소 HTTP API

- 범위: `POST /api/accounts/{계좌번호}/transactions/{transactionId}/cancel`, 계정계 정문 `AccountApi.cancel`. 레슨 8a 마지막 묶음
- 상태: 커밋 전
- 파일: 운영 2개(`AccountApi`, `AccountController`), 테스트 1개(`AccountControllerTest`)

---

## 실제 요청

```
GET  /api/accounts/100-0000000001/transactions?size=1
→ 200 {"data":{"items":[{"transactionId":"3f1c…","type":"DEPOSIT","amount":1000,…}],…}}

POST /api/accounts/100-0000000001/transactions/3f1c…/cancel
→ 200 {"code":"SUCCESS","data":{"accountNumber":"100-0000000001","balance":0,…}}

GET  /api/accounts/100-0000000001/transactions
→ 200 … "items":[{"type":"DEPOSIT_CANCELED",…},{"type":"DEPOSIT",…}]

POST …/transactions/3f1c…/cancel   (다시)      → 422 TRANSACTION_ALREADY_CANCELED
POST …/transactions/not-a-uuid/cancel          → 400 INVALID_REQUEST
POST 다른 계좌/transactions/3f1c…/cancel        → 404 TRANSACTION_NOT_FOUND
```

## 설계 선택

- **경로:** 동작 경로 `/cancel`. 상태 변경(`/suspend`, `/close`)과 같은 이유다. `DELETE /transactions/{id}`는 원장 행을 지우는 것으로 읽혀 append-only와 맞지 않는다.
- **거래번호를 `UUID`로 받는다:** 형식이 틀리면 Spring의 타입 변환 오류가 400 `INVALID_REQUEST`가 된다. 전역 처리기가 Spring 기본 본문(ProblemDetail, 요청 경로가 실림)을 버려 계좌번호가 응답에 나가지 않는다. null은 경로 변수라 들어오지 않는다(⑤-b1에서 미룬 것).
- **응답:** 요청한 계좌의 결과(`AccountResponse`)다. 이체 취소에서 받은 계좌의 번호·잔액은 보여 주지 않는다(테스트로 확인).
- **다시 보내면:** 두 번째는 `TRANSACTION_ALREADY_CANCELED`(422)라 돈은 두 번 움직이지 않는다(원전표 잠금 + `reversal_of` UNIQUE). 다만 응답을 못 받고 다시 보낸 클라이언트는 성공을 실패로 오해할 수 있다. 같은 응답을 다시 돌려주는 진짜 멱등은 레슨 9 멱등키로 한다(ROADMAP 9에 재현 사례로 추가).

| 다른 방식 | 판단 |
|---|---|
| `POST /transactions/{id}/cancellations`(취소를 자원으로, 201 + 취소 거래번호) | REST 자원 모델에 더 가깝고 취소 전표 번호를 바로 준다. 지금은 기존 동작 경로와 맞추고, 취소 줄 번호는 내역으로 얻는다 |
| 응답에 취소 전표의 `transactionId`도 싣기 | 클라이언트가 취소 줄을 바로 가리킬 수 있다. 필요해지면 응답 모양을 따로 둔다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
index 5e66a29..abec60b 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
@@ -3,6 +3,7 @@ package com.pocketbank.account;
 import com.pocketbank.account.domain.AccountService;
 import com.pocketbank.account.domain.TransactionHistoryQuery;
 import java.math.BigDecimal;
+import java.util.UUID;
 import org.springframework.stereotype.Component;
 
 // 계정계의 정문
@@ -47,6 +48,10 @@ public class AccountApi {
         return accountService.close(accountNumber);
     }
 
+    public AccountResult cancel(String accountNumber, UUID transactionNumber) {
+        return accountService.cancel(accountNumber, transactionNumber);
+    }
+
     public TransactionPage transactions(String accountNumber, Long cursor, int size) {
         return transactionHistoryQuery.findPage(accountNumber, cursor, size);
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 66acb7e..17252cc 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -85,6 +85,15 @@ class AccountController {
         return ApiResponse.success(AccountResponse.from(accountApi.close(accountNumber)));
     }
 
+    // 거래 취소. 거래번호는 내역 응답의 transactionId 다. UUID 로 받아 형식이 틀리면 400 INVALID_REQUEST 가 된다
+    // 응답은 요청한 계좌의 결과다(이체 취소에서 상대 계좌의 잔액은 보여 주지 않는다)
+    // 같은 요청을 다시 보내면 두 번째는 TRANSACTION_ALREADY_CANCELED 라 돈이 두 번 움직이지 않는다. 다만 응답을 못 받고 다시 보낸
+    // 클라이언트는 성공을 실패로 오해할 수 있다(레슨 9). 인증이 없어 계좌번호와 거래번호만 알면 누구나 취소한다(레슨 22)
+    @PostMapping("/{accountNumber}/transactions/{transactionId}/cancel")
+    ApiResponse<AccountResponse> cancel(@PathVariable String accountNumber, @PathVariable UUID transactionId) {
+        return ApiResponse.success(AccountResponse.from(accountApi.cancel(accountNumber, transactionId)));
+    }
+
     // 커서가 없으면 최근 거래부터. 다음 쪽은 응답의 nextCursor 를 그대로 보낸다
     // size 를 여기서 거르지 않으면 계정계 검사(IllegalArgumentException)가 500 으로 나간다(재현 기록: 07-transaction-history-3b.md)
     // 인증이 없어 계좌번호만 알면 누구나 내역을 본다(레슨 22)
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 내역의 거래번호로 입금 취소(잔액 0, 내역에 `DEPOSIT_CANCELED`·`DEPOSIT`) / 이체 취소(보낸 계좌 결과만, 받은 계좌 번호 없음, 두 잔액 복원) / 다시 취소 422 / 받은 계좌가 취소 422 / 남의 거래·없는 거래 404 / 형식이 틀린 거래번호 400 |

## 검증

- **재현 → 수정:** 새 HTTP 테스트 6개가 모두 404 `NOT_FOUND`(경로 없음) → 엔드포인트 추가 → 통과
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 345개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 다시 보낼 때 422라 응답을 못 받은 클라이언트가 실패로 오해할 수 있는데 주석이 장점만 적었다 | 주석에 "(레슨 9)" 추가, ROADMAP 9에 재현 사례 |
| SHOULD IMPROVE | 이체 취소 성공(보낸 계좌 결과만)을 HTTP에서 확인하는 테스트 없음 | 추가 |
| ALTERNATIVE | `/cancellations` 자원 경로, 응답에 취소 전표 번호 | 위 표 |
| DEFER | `CANCEL_PERIOD_EXPIRED`·`TRANSFER_CANCEL_REJECTED_BY_RECEIVER`의 HTTP 422는 서비스 테스트로만 확인(전역 처리기가 `errorCode().status()`를 그대로 쓴다) / 인증 없음(레슨 22) | — |
| KEEP | 동작 경로, `UUID` 경로 변수, `AccountResponse` 응답, 남의 거래도 404 | — |

## 레슨 8a 통과 기준

| 기준 | 확인한 테스트 |
|---|---|
| 원래 전표는 그대로 남는다 | `AccountCancelTest`(원전표 REVERSED + 역분개 줄), V10 트리거·권한 테스트 |
| 동시 취소 2건 중 1건만 성공 | `AccountConcurrencyTest`(입금·출금 각 8건 중 1건) |
| 잔액이 모자라면 취소가 거부된다 | `AccountCancelTest`(입금된 돈을 쓴 뒤 취소 → `INSUFFICIENT_BALANCE`, 원전표 POSTED) |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
 M ROADMAP.md
 M docs/changes/08a-reversal.md
?? docs/changes/08a-reversal-11.md
```

## 남은 작업

레슨 8a 완료. 다음은 레슨 9 멱등키(취소 재시도도 재현 사례에 포함)
