# 레슨 8a · ⑤-b2 거래 내역에 거래번호 싣기

- 범위: 거래 내역 항목에 거래번호를 싣는다. 계정계 `TransactionPage.Item.transactionNumber`, 채널 API 응답 `transactionId`. 취소 HTTP는 ⑤-c
- 상태: 커밋 전
- 사용자 결정: API에는 `"transactionId": "3f1c…"`(⑤ 시작 때 미리보기로 고름)
- 파일: 운영 3개(`TransactionPage`, `TransactionHistoryQuery`, `AccountController`), 테스트 2개

---

## 무엇이 바뀌나

```
GET /api/accounts/100-0000000001/transactions?size=3
→ { "items": [ { "transactionId": "3f1c…", "type": "TRANSFER_IN", "amount": 100, "postedAt": "…Z" }, … ],
    "nextCursor": "AQ3k…" }
```

- 고객은 이 번호를 골라 취소한다(⑤-c에서 `POST …/transactions/{transactionId}/cancel`).
- 이체는 전표 하나라 **두 계좌에 같은 번호**가 보인다. 받은 쪽이 그 번호로 취소하면 `TRANSACTION_NOT_CANCELABLE`인데, 받은 이체라는 건 이미 `TRANSFER_IN`으로 알고 있어 새로 새는 정보가 없다. 남의 거래번호로는 `TRANSACTION_NOT_FOUND`라 번호를 추측해도 남의 거래 존재를 알 수 없다.
- **취소 줄의 번호:** 역분개 전표 자신의 번호다. 원거래와 다르고, 그 번호로는 취소할 수 없다. null로 두면 클라이언트가 null을 따로 다뤄야 하고 문의·대사에 쓸 번호가 사라진다.
- **이름:** 계정계는 `transactionNumber`(서비스 `cancel(계좌번호, transactionNumber)`와 맞춤, 계정계 안에는 내부 id가 있어 "번호"로 구분), 채널 API는 사용자가 고른 `transactionId`. 커서(`nextCursor`)는 쪽을 넘기는 임시 값이고 거래번호는 거래마다 고정된 값이다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java b/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
index ea97ee8..60db6a3 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
@@ -3,6 +3,7 @@ package com.pocketbank.account;
 import java.math.BigDecimal;
 import java.time.Instant;
 import java.util.List;
+import java.util.UUID;
 
 // 계좌 거래 내역 한 쪽. 계정계가 다른 모듈에 돌려주는 값이라 원장 엔티티를 싣지 않는다
 // nextCursor 는 원장 줄 id(내부 id)다. 은행 전체 거래량을 짐작할 수 있어 외부에 내보낼 모양은 채널계에서 정한다(레슨 7 ③)
@@ -16,7 +17,9 @@ public record TransactionPage(List<Item> items, Long nextCursor) {
     }
 
     // 금액은 항상 양수이고 방향은 종류로 나타낸다(원장과 같은 규칙)
-    public record Item(Type type, BigDecimal amount, Instant postedAt) {}
+    // transactionNumber 는 전표의 거래번호(public_id)다. 취소할 때 이 번호로 거래를 가리킨다. 이체는 두 계좌에 같은 번호로 보인다
+    // 취소 줄(*_CANCELED)은 역분개 전표 자신의 번호라 원거래와 다르고, 그 번호로는 취소할 수 없다(TRANSACTION_NOT_CANCELABLE)
+    public record Item(UUID transactionNumber, Type type, BigDecimal amount, Instant postedAt) {}
 
     // 취소된 거래는 원래 줄을 그대로 두고 취소 줄(*_CANCELED)이 따로 나온다(레슨 8a 사용자 결정)
     public enum Type {
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
index 89258a0..0b8cba0 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
@@ -48,7 +48,14 @@ public class TransactionHistoryQuery {
                 .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND))
                 .getId();
         List<Tuple> rows = queryFactory
-                .select(line.id, entry.entryType, original.entryType, line.side, line.amount, entry.postedAt)
+                .select(
+                        line.id,
+                        entry.publicId,
+                        entry.entryType,
+                        original.entryType,
+                        line.side,
+                        line.amount,
+                        entry.postedAt)
                 .from(line)
                 .join(line.journalEntry, entry)
                 // 취소 줄만 원거래가 있다. 내부 조인이면 원거래·입출금 줄이 모두 빠진다
@@ -67,6 +74,7 @@ public class TransactionHistoryQuery {
         Long nextCursor = hasNext ? page.getLast().get(line.id) : null;
         List<TransactionPage.Item> items = page.stream()
                 .map(row -> new TransactionPage.Item(
+                        row.get(entry.publicId),
                         typeOf(row.get(entry.entryType), row.get(original.entryType), row.get(line.side)),
                         row.get(line.amount),
                         row.get(entry.postedAt)))
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index fa8df69..66acb7e 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -15,6 +15,7 @@ import jakarta.validation.constraints.Size;
 import java.math.BigDecimal;
 import java.time.Instant;
 import java.util.List;
+import java.util.UUID;
 import org.springframework.http.HttpStatus;
 import org.springframework.web.bind.annotation.GetMapping;
 import org.springframework.web.bind.annotation.PathVariable;
@@ -145,12 +146,14 @@ class AccountController {
         static TransactionsResponse from(TransactionPage page, String nextCursor) {
             return new TransactionsResponse(
                     page.items().stream()
-                            .map(item -> new Item(Type.from(item.type()), item.amount(), item.postedAt()))
+                            .map(item -> new Item(
+                                    item.transactionNumber(), Type.from(item.type()), item.amount(), item.postedAt()))
                             .toList(),
                     nextCursor);
         }
 
-        record Item(Type type, BigDecimal amount, Instant postedAt) {}
+        // 거래번호는 transactionId 로 내보낸다(레슨 8a ⑤ 사용자 결정, 취소 API 의 경로 변수). 커서(nextCursor)와 달리 거래마다 고정된 값이다
+        record Item(UUID transactionId, Type type, BigDecimal amount, Instant postedAt) {}
 
         enum Type {
             DEPOSIT,
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TransactionHistoryQueryTest` | 내역의 거래번호로 그 거래를 취소할 수 있다(이체는 두 계좌에 같은 번호, 번호는 모두 있고 서로 다름, 취소 줄은 다른 번호이고 그 번호로는 `TRANSACTION_NOT_CANCELABLE`) |
| `AccountControllerTest` | 응답의 `transactionId`가 UUID이고 서로 다르며, 이체는 상대 계좌 내역에도 같은 번호 |

## 검증

- **재현 → 수정:** 테스트를 먼저 써 컴파일 실패(`transactionNumber` 없음) → 구현 → 통과
- **변이:** 내역에 전표 번호 대신 무작위 UUID를 실으면 2개 실패(이체 양쪽 번호 불일치) → 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 338개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 취소 줄의 번호가 원거래와 다르고 취소할 수 없다는 게 코드·테스트 어디에도 없다(⑤-c에서 취소 버튼을 어느 줄에 둘지 근거) | `TransactionPage` 주석 한 줄, 내역 테스트에 단언 추가 |
| ALTERNATIVE | 이체 보낸 쪽·받은 쪽에 서로 다른 거래번호 | 실무에 있지만 지금은 전표 하나에 번호 하나로 충분 |
| ALTERNATIVE | 이름이 계정계 `transactionNumber` / API `transactionId`로 갈린다 | 위 "이름" 참고. ⑤-c 컨트롤러에서 바뀐다 |
| KEEP | 이체 양쪽 같은 번호, 취소 줄에도 자기 번호, 내부 id 미노출, 채널·계정계 enum 분리 | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/TransactionPage.java
 M src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/account/domain/TransactionHistoryQueryTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
 M ROADMAP.md
 M docs/changes/08a-reversal.md
?? docs/changes/08a-reversal-10.md
```

## 남은 작업

⑤-c 취소 HTTP API: `POST /api/accounts/{계좌번호}/transactions/{transactionId}/cancel`, 계정계 정문 `AccountApi.cancel`, 잘못된 UUID 형식은 400
