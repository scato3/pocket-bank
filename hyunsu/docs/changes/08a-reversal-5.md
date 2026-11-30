# 레슨 8a · ③-b 거래 내역의 취소 줄 표시

- 범위: 거래 내역에서 원거래 줄은 그대로 두고, 취소(역분개) 줄을 원거래 종류별로 따로 보인다. ③-a가 남긴 임시 분기(역분개를 만나면 예외)를 없앤다
- 상태: 커밋 전
- 사용자 결정: 원거래 그대로 + 취소 줄 따로(`DEPOSIT_CANCELED`, `WITHDRAWAL_CANCELED`, `TRANSFER_OUT_CANCELED`, `TRANSFER_IN_CANCELED`)
- 파일: 운영 3개(`TransactionHistoryQuery`, `TransactionPage`, `AccountController`), 테스트 2개

---

## 설계 선택

1. **문제:** 10:00 입금 1,000원, 11:00 그 입금 취소. 취소 전표의 종류는 REVERSAL 하나라 그것만으로는 "입금취소"인지 "출금취소"인지 모른다. 원거래 종류는 `reversal_of`가 가리키는 원전표에 있다.
2. **추천(구현):** 내역 조회에서 원전표를 LEFT JOIN 해 원거래 종류를 함께 읽는다(`leftJoin(original).on(original.id.eq(entry.reversalOf))`). 원전표를 ID로만 매핑해(③-a 사용자 결정) 연관관계 대신 ON 조건으로 잇는다.
   - LEFT여야 한다: 취소 줄만 원전표가 있어 내부 조인이면 보통 거래가 모두 빠진다(변이로 확인: 4개 실패).
   - 원전표 PK로 붙는 to-one 조인이라 행 수가 늘지 않고, 커서 페이징(`ORDER BY line.id DESC LIMIT size+1`)도 그대로다.
3. **이체 취소 방향:** 취소 줄은 원거래와 차대가 반대다. 보낸 계좌는 원래 차변이라 취소 줄이 대변 → `TRANSFER_OUT_CANCELED`, 받은 계좌는 반대 → `TRANSFER_IN_CANCELED`(변이: 방향을 바꾸자 1개 실패).
4. **다른 방식**

| 방식 | 판단 |
|---|---|
| 원래 방향으로 되돌려 종류를 구한 뒤 `Type.canceled()`로 바꾸기(`typeOf(원거래, side.opposite()).canceled()`) | 차대와 IN/OUT을 잇는 규칙이 한 곳에만 남는다. 대신 enum에 switch가 하나 늘고 이미 취소인 값을 처리해야 한다. 지금 코드도 테스트가 지켜 선택 사항(서브 에이전트 ALTERNATIVE) |
| 역분개 전표에 원거래 종류를 따로 저장 | 조인이 없지만 마이그레이션이 필요하고 같은 정보를 두 번 둔다 |
| 원거래 줄에 `canceled` 표시나 원거래 참조를 싣기 | 클라이언트가 두 줄을 짝지을 수 있지만 "원거래 그대로"라는 결정 밖이다. 취소 API(⑤)에서 원거래번호를 어떻게 보일지 정할 때 다시 본다 |

- **API 계약:** 채널계 응답 enum에 값 4개가 늘었다(JSON 값 = 이름). `AccountResponseMappingTest`가 JSON 문자열과 전체 목록을 고정한다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java b/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
index 7e30486..ea97ee8 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
@@ -18,10 +18,15 @@ public record TransactionPage(List<Item> items, Long nextCursor) {
     // 금액은 항상 양수이고 방향은 종류로 나타낸다(원장과 같은 규칙)
     public record Item(Type type, BigDecimal amount, Instant postedAt) {}
 
+    // 취소된 거래는 원래 줄을 그대로 두고 취소 줄(*_CANCELED)이 따로 나온다(레슨 8a 사용자 결정)
     public enum Type {
         DEPOSIT,
         WITHDRAWAL,
         TRANSFER_IN,
-        TRANSFER_OUT
+        TRANSFER_OUT,
+        DEPOSIT_CANCELED,
+        WITHDRAWAL_CANCELED,
+        TRANSFER_IN_CANCELED,
+        TRANSFER_OUT_CANCELED
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
index 117af39..89258a0 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
@@ -24,6 +24,8 @@ public class TransactionHistoryQuery {
 
     private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
     private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
+    // 취소 줄의 원거래. 원전표를 ID(reversalOf)로만 가리켜 연관관계 대신 ON 조건으로 잇는다
+    private static final QJournalEntryEntity original = new QJournalEntryEntity("original");
 
     private final AccountRepository accountRepository;
     private final JPAQueryFactory queryFactory;
@@ -46,9 +48,12 @@ public class TransactionHistoryQuery {
                 .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND))
                 .getId();
         List<Tuple> rows = queryFactory
-                .select(line.id, entry.entryType, line.side, line.amount, entry.postedAt)
+                .select(line.id, entry.entryType, original.entryType, line.side, line.amount, entry.postedAt)
                 .from(line)
                 .join(line.journalEntry, entry)
+                // 취소 줄만 원거래가 있다. 내부 조인이면 원거래·입출금 줄이 모두 빠진다
+                .leftJoin(original)
+                .on(original.id.eq(entry.reversalOf))
                 // where 의 null 조건은 빠진다. 첫 쪽은 커서 조건 없이 나간다
                 .where(
                         line.accountId.eq(accountId),
@@ -62,7 +67,7 @@ public class TransactionHistoryQuery {
         Long nextCursor = hasNext ? page.getLast().get(line.id) : null;
         List<TransactionPage.Item> items = page.stream()
                 .map(row -> new TransactionPage.Item(
-                        typeOf(row.get(entry.entryType), row.get(line.side)),
+                        typeOf(row.get(entry.entryType), row.get(original.entryType), row.get(line.side)),
                         row.get(line.amount),
                         row.get(entry.postedAt)))
                 .toList();
@@ -70,7 +75,10 @@ public class TransactionHistoryQuery {
     }
 
     // default 를 두지 않는다. 전표 종류가 늘면 여기서 컴파일 오류가 나서 내역 조회만 500 이 되는 일을 막는다
-    private static TransactionPage.Type typeOf(JournalEntryEntity.EntryType entryType, JournalLineEntity.Side side) {
+    private static TransactionPage.Type typeOf(
+            JournalEntryEntity.EntryType entryType,
+            JournalEntryEntity.EntryType originalType,
+            JournalLineEntity.Side side) {
         return switch (entryType) {
             case DEPOSIT -> TransactionPage.Type.DEPOSIT;
             case WITHDRAWAL -> TransactionPage.Type.WITHDRAWAL;
@@ -78,8 +86,24 @@ public class TransactionHistoryQuery {
                 side == JournalLineEntity.Side.DEBIT
                         ? TransactionPage.Type.TRANSFER_OUT
                         : TransactionPage.Type.TRANSFER_IN;
-            // 임시: 취소 전표를 만드는 경로가 아직 없어 닿지 않는다. 취소 서비스보다 먼저 표시를 넣는다(ROADMAP 8a ③-b)
-            case REVERSAL -> throw new IllegalStateException("reversal entries are not shown yet");
+            case REVERSAL -> canceledTypeOf(originalType, side);
+        };
+    }
+
+    // 취소 줄은 원거래와 차대가 반대다. 보낸 계좌는 원래 차변이라 이체 취소 줄은 대변이다
+    private static TransactionPage.Type canceledTypeOf(
+            JournalEntryEntity.EntryType originalType, JournalLineEntity.Side side) {
+        return switch (originalType) {
+            case DEPOSIT -> TransactionPage.Type.DEPOSIT_CANCELED;
+            case WITHDRAWAL -> TransactionPage.Type.WITHDRAWAL_CANCELED;
+            case TRANSFER ->
+                side == JournalLineEntity.Side.CREDIT
+                        ? TransactionPage.Type.TRANSFER_OUT_CANCELED
+                        : TransactionPage.Type.TRANSFER_IN_CANCELED;
+            // 역분개는 다시 취소하지 않는다(JournalEntryEntity.reverse)
+            case REVERSAL -> throw new IllegalStateException("reversal must not point to a reversal");
+            // 원거래가 없으면 V10 제약(ck·fk_journal_entries_reversal_of)을 어긴 데이터다. REVERSAL 과 한 줄로 못 묶는다(javac 오류)
+            case null -> throw new IllegalStateException("reversal must point to its original entry");
         };
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 0158e26..fa8df69 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -156,7 +156,11 @@ class AccountController {
             DEPOSIT,
             WITHDRAWAL,
             TRANSFER_IN,
-            TRANSFER_OUT;
+            TRANSFER_OUT,
+            DEPOSIT_CANCELED,
+            WITHDRAWAL_CANCELED,
+            TRANSFER_IN_CANCELED,
+            TRANSFER_OUT_CANCELED;
 
             static Type from(TransactionPage.Type type) {
                 return switch (type) {
@@ -164,6 +168,10 @@ class AccountController {
                     case WITHDRAWAL -> WITHDRAWAL;
                     case TRANSFER_IN -> TRANSFER_IN;
                     case TRANSFER_OUT -> TRANSFER_OUT;
+                    case DEPOSIT_CANCELED -> DEPOSIT_CANCELED;
+                    case WITHDRAWAL_CANCELED -> WITHDRAWAL_CANCELED;
+                    case TRANSFER_IN_CANCELED -> TRANSFER_IN_CANCELED;
+                    case TRANSFER_OUT_CANCELED -> TRANSFER_OUT_CANCELED;
                 };
             }
         }
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TransactionHistoryQueryTest` | 새 테스트: 입금·출금·보낸 이체·받은 이체를 각각 취소하면 원거래 줄 + 취소 줄이 종류별로 보이고, 상대 계좌에는 반대 방향으로 보인다. 취소 서비스가 아직 없어 최근 전표를 `reverse()`로 직접 취소하는 도우미를 둔다 |
| `AccountResponseMappingTest` | 취소 종류 4개의 JSON 값과 API 값 목록 |

## 검증

- **재현 → 수정:** 역분개가 있는 계좌의 내역 조회가 `IllegalStateException: reversal entries are not shown yet`(HTTP로는 500) → 통과
- **변이:** LEFT JOIN → 내부 조인: 4개 실패 / 이체 취소 방향 반대: 1개 실패 → 둘 다 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 318개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | `case null` 주석이 ck 제약만 적었다(가리키는 전표가 없으면 fk 위반). javac 규칙 설명은 언어 설명에 가깝다 | "ck·fk", "REVERSAL과 한 줄로 못 묶는다(javac 오류)"로 줄임 |
| ALTERNATIVE | `Type.canceled()`로 방향 규칙을 한 곳에, 원거래 줄에 취소 표시 | 위 표 |
| DEFER | HTTP 수준에서 새 JSON 값 확인 | ④·⑤에서 취소 경로가 생기면 `AccountControllerTest`로 |
| DEFER | 취소 서비스도 계좌 행을 잠그고 원장 줄을 넣어야 "줄 id 순서 = 커밋 순서"(이 클래스 맨 위 주석)가 유지된다 | ④ |
| KEEP | 원전표 ID + ON 조인, default 없는 switch(값이 늘면 컴파일 오류) | — |
| KEEP (사용자 결정) | `TransactionPage.Type.canceled()`로 방향 규칙 합치기 | 하지 않는다. `TransactionPage`는 다른 모듈에 공개하는 타입이라 계정계 안에서 한 곳만 쓰는 변환이 public 이 되고, 이미 취소인 값 4개를 처리할 분기가 생긴다. 중복된 방향 규칙은 양쪽 계좌 테스트와 변이가 지킨다 |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/TransactionPage.java
 M src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/account/domain/TransactionHistoryQueryTest.java
 M src/test/java/com/pocketbank/channel/api/AccountResponseMappingTest.java
 M ROADMAP.md
 M docs/changes/08a-reversal.md
?? docs/changes/08a-reversal-5.md
```

## 남은 작업

④ 취소 서비스(원전표·계좌 잠금, 당일 검사, 잔액 확인, 동시 취소 2건 중 1건, 이체 취소 시 한도 복원) → ⑤ 취소 HTTP API
