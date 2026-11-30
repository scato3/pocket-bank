# 레슨 8a · ③-a 역분개 도메인 (전표 상태·원전표 매핑, reverse)

- 범위: `JournalEntryEntity`에 V10 컬럼(`status`, `reversal_of`)을 매핑하고, 원전표를 취소됨으로 바꾸며 차대를 뒤집은 역분개 전표를 만드는 `reverse()`를 더한다. 취소 가능 기간(당일)·잔액 확인·잠금은 ④ 취소 서비스, 거래 내역 표시는 ③-b
- 상태: 커밋 전
- 사용자 결정: 원전표는 ID(`Long reversalOf`)로만 가리킨다 / 내역은 원거래 그대로 + 취소 줄을 원거래 종류별(`DEPOSIT_CANCELED` 등)로 따로 보인다(③-b)
- 파일: 운영 4개(`JournalEntryEntity`, `JournalLineEntity`의 `Side.opposite()`, `ErrorCode`, `TransactionHistoryQuery` 한 줄), 테스트 2개. `TransactionHistoryQuery`는 전표 종류가 늘면 컴파일 오류가 나게 해 둔 곳이라 임시 분기 한 줄이 필요했다

---

## 설계 선택

1. **문제:** 입금 1,000원(전표 #10)을 취소하려면 #10은 고치지 않고 상태만 REVERSED로 바꾸고, 차대를 뒤집은 #11(`reversal_of = 10`)을 새로 써야 한다(①의 V10 규칙). 이 둘을 한 메서드에서 함께 해야 "상태만 바뀌고 역분개가 없는" 반쪽 취소가 생기지 않는다.
2. **추천(구현):** `original.reverse(postedAt)` 하나가 검사 → 역분개 생성 → 원전표 상태 변경을 한다. 검사·생성이 모두 통과한 뒤에 상태를 바꿔, 실패해도 원전표는 그대로다.
3. **다른 방식**

| 방식 | 판단 |
|---|---|
| `JournalEntryEntity.reversalOf(original, postedAt)` 정적 팩토리 + `original.markReversed()` 따로 | 다른 팩토리와 모양은 같지만 두 호출 중 하나를 빠뜨릴 수 있다 |
| `@OneToOne(LAZY) JournalEntryEntity reversalOf` | 객체로 바로 탐색되지만 프록시·지연 로딩이 생긴다. 사용자는 ID만 두는 쪽을 골랐다 |
| `@DynamicUpdate`로 바뀐 컬럼만 UPDATE | `updatable = false`를 빠뜨려도 권한 오류가 안 나지만, "이 컬럼은 안 바뀐다"는 의도가 코드에서 사라진다 |

**함정(재현):** `reversal_of`에 `updatable = false`가 없으면 원전표를 취소할 때 Hibernate가 `update journal_entries set reversal_of=?, status=? …`를 보낸다(기본은 갱신 가능한 컬럼 전부). 앱 계정은 `status`만 UPDATE할 수 있어(V11) `permission denied for table journal_entries`로 실패한다. 계정을 나눈 ②-b 덕분에 테스트에서 바로 드러났다.

**예외 종류**

| 상황 | 예외 | 이유 |
|---|---|---|
| 이미 취소된 거래 | `BusinessException(TRANSACTION_ALREADY_CANCELED)` 422 | 고객 요청 때문. 다시 보내도 같다 |
| 역분개 전표를 취소 | `BusinessException(TRANSACTION_NOT_CANCELABLE)` 422 | 역분개는 다시 취소하지 않는다(V10). 잘못 취소했으면 원거래를 새로 한다 |
| 저장 전 전표를 역분개 | `IllegalStateException` | 원전표 번호가 없다. 서버 코드 순서 오류 |
| `of(REVERSAL, …)` 직접 호출 | `IllegalArgumentException` | 원전표 번호 없이 만들면 V10 제약에 걸린다 |

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index abd5942..4dc8d02 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -2,6 +2,8 @@ package com.pocketbank.account.domain;
 
 import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
 import com.pocketbank.account.domain.JournalLineEntity.Side;
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
 import jakarta.persistence.CascadeType;
 import jakarta.persistence.Column;
 import jakarta.persistence.Entity;
@@ -19,7 +21,7 @@ import java.time.temporal.ChronoUnit;
 import java.util.ArrayList;
 import java.util.List;
 
-// 원장은 추가만 한다: 만든 뒤 바꾸는 메서드를 두지 않는다. 취소도 반대 방향의 새 전표로 남긴다
+// 원장은 추가만 한다. 만든 뒤 바꾸는 것은 취소 표시(status) 하나뿐이고, 취소는 차대를 뒤집은 새 전표(역분개)로 남긴다
 @Entity
 @Table(name = "journal_entries")
 class JournalEntryEntity {
@@ -35,6 +37,16 @@ class JournalEntryEntity {
     @Column(name = "posted_at", nullable = false, updatable = false)
     private Instant postedAt;
 
+    @Enumerated(EnumType.STRING)
+    @Column(name = "status", nullable = false, length = 20)
+    private Status status;
+
+    // 역분개 전표가 뒤집은 원전표 번호. 연관관계 없이 ID 만 둔다(줄의 accountId 와 같은 이유)
+    // updatable = false 를 빼면 원전표를 취소할 때 Hibernate UPDATE 에 이 컬럼이 섞여, status 만 UPDATE 할 수 있는
+    // 앱 계정(V11)으로는 권한 오류가 난다(확인: JournalEntryRepositoryTest)
+    @Column(name = "reversal_of", updatable = false)
+    private Long reversalOf;
+
     // PERSIST 만 건다. ALL 에 들어 있는 REMOVE 는 전표를 지울 때 줄까지 지운다(원장은 지우지 않는다)
     // 순서를 정하지 않으면 DB 는 디스크에 놓인 순서로 돌려준다(id 와 다를 수 있다. JournalEntryRepositoryTest 가 확인)
     @OneToMany(mappedBy = "journalEntry", cascade = CascadeType.PERSIST)
@@ -78,7 +90,15 @@ class JournalEntryEntity {
     }
 
     // 전표 종류마다 이름 있는 팩토리(deposit 등)가 이 메서드로 줄을 조합한다
+    // 역분개는 reverse() 로만 만든다. 여기서 만들면 원전표 번호가 없어 V10 제약(ck_journal_entries_reversal_of)에 걸린다
     static JournalEntryEntity of(EntryType entryType, Instant postedAt, List<Line> lines) {
+        if (entryType == EntryType.REVERSAL) {
+            throw new IllegalArgumentException("reversal entries are created by reverse()");
+        }
+        return create(entryType, postedAt, lines);
+    }
+
+    private static JournalEntryEntity create(EntryType entryType, Instant postedAt, List<Line> lines) {
         if (entryType == null) {
             throw new IllegalArgumentException("entryType must not be null");
         }
@@ -89,6 +109,7 @@ class JournalEntryEntity {
         JournalEntryEntity entry = new JournalEntryEntity();
         entry.entryType = entryType;
         entry.postedAt = postedAt.truncatedTo(ChronoUnit.MICROS); // 이유는 AccountEntity.open 과 같다
+        entry.status = Status.POSTED;
         for (Line line : lines) {
             entry.lines.add(
                     new JournalLineEntity(entry, line.ledgerAccount(), line.accountId(), line.side(), line.amount()));
@@ -119,6 +140,32 @@ class JournalEntryEntity {
         }
     }
 
+    // 이 전표를 취소됨으로 바꾸고 차대를 뒤집은 역분개 전표를 돌려준다. 금액·계좌는 원전표 그대로다(전액 취소만, 사용자 결정)
+    // 동시 취소는 호출하는 쪽이 원전표를 잠그고 부른다. 놓쳐도 reversal_of UNIQUE(V10)가 두 번째 역분개를 막는다
+    // 취소 가능 기간(당일)과 잔액 확인은 계좌·시계를 아는 서비스가 한다
+    JournalEntryEntity reverse(Instant postedAt) {
+        if (id == null) {
+            throw new IllegalStateException("entry must be saved before reversal");
+        }
+        if (entryType == EntryType.REVERSAL) {
+            throw new BusinessException(ErrorCode.TRANSACTION_NOT_CANCELABLE);
+        }
+        if (status == Status.REVERSED) {
+            throw new BusinessException(ErrorCode.TRANSACTION_ALREADY_CANCELED);
+        }
+        List<Line> reversed = lines.stream()
+                .map(line -> new Line(
+                        line.getLedgerAccount(),
+                        line.getAccountId(),
+                        line.getSide().opposite(),
+                        line.getAmount()))
+                .toList();
+        JournalEntryEntity reversal = create(EntryType.REVERSAL, postedAt, reversed);
+        reversal.reversalOf = id;
+        status = Status.REVERSED;
+        return reversal;
+    }
+
     Long getId() {
         return id;
     }
@@ -131,15 +178,30 @@ class JournalEntryEntity {
         return postedAt;
     }
 
+    Status getStatus() {
+        return status;
+    }
+
+    Long getReversalOf() {
+        return reversalOf;
+    }
+
     List<JournalLineEntity> getLines() {
         return List.copyOf(lines);
     }
 
-    // 값을 추가하면 ck_journal_entries_entry_type(마지막 정의는 V7)도 새 마이그레이션으로 함께 바꾼다. 안 바꾸면 저장할 때 DB 가 거부한다
+    // 값을 추가하면 ck_journal_entries_entry_type(마지막 정의는 V10)도 새 마이그레이션으로 함께 바꾼다. 안 바꾸면 저장할 때 DB 가 거부한다
     enum EntryType {
         DEPOSIT,
         WITHDRAWAL,
-        TRANSFER
+        TRANSFER,
+        REVERSAL
+    }
+
+    // ck_journal_entries_status(V10)와 같은 값. 원장에서 허용하는 UPDATE 는 POSTED → REVERSED 하나다(V10 트리거)
+    enum Status {
+        POSTED,
+        REVERSED
     }
 
     // 저장 전의 분개 줄 한 칸. V3 의 줄 단위 CHECK 와 같은 규칙을 만들 때 확인해 flush 때 DB 예외가 되기 전에 막는다
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalLineEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
index 6ee062f..1bd2009 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
@@ -84,6 +84,13 @@ class JournalLineEntity {
 
     enum Side {
         DEBIT,
-        CREDIT
+        CREDIT;
+
+        Side opposite() {
+            return switch (this) {
+                case DEBIT -> CREDIT;
+                case CREDIT -> DEBIT;
+            };
+        }
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
index 2b5a48c..117af39 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
@@ -78,6 +78,8 @@ public class TransactionHistoryQuery {
                 side == JournalLineEntity.Side.DEBIT
                         ? TransactionPage.Type.TRANSFER_OUT
                         : TransactionPage.Type.TRANSFER_IN;
+            // 임시: 취소 전표를 만드는 경로가 아직 없어 닿지 않는다. 취소 서비스보다 먼저 표시를 넣는다(ROADMAP 8a ③-b)
+            case REVERSAL -> throw new IllegalStateException("reversal entries are not shown yet");
         };
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index 8e7bda2..ecb836d 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -24,6 +24,9 @@ public enum ErrorCode {
     TRANSFER_RECEIVER_CLOSED(HttpStatus.UNPROCESSABLE_CONTENT, "받는 계좌가 해지되어 이체할 수 없습니다"),
     // 한도 금액은 설정값이라 문구에 숫자를 넣지 않는다
     DAILY_TRANSFER_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "하루 이체 한도를 넘어 이체할 수 없습니다"),
+    // 거래 취소. 422 인 이유는 INVALID_STATUS_TRANSITION 과 같다
+    TRANSACTION_ALREADY_CANCELED(HttpStatus.UNPROCESSABLE_CONTENT, "이미 취소된 거래입니다"),
+    TRANSACTION_NOT_CANCELABLE(HttpStatus.UNPROCESSABLE_CONTENT, "취소할 수 없는 거래입니다"),
     // 같은 계좌의 다른 거래와 겹쳐 처리하지 못했다. 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다
     // 여러 트랜잭션으로 나뉘는 흐름(지급 보류 → 송금 등)에서는 앞 단계가 커밋됐을 수 있어 이 코드로 재시도를 안내하지 않는다
     CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JournalEntryEntityTest` | 새 전표는 POSTED·원전표 없음 / 입금 역분개(차대 뒤집힘, 원전표 가리킴, 원전표 REVERSED, 원전표 줄 그대로) / 이체 역분개 / 이미 취소 → `TRANSACTION_ALREADY_CANCELED` / 역분개 재취소 → `TRANSACTION_NOT_CANCELABLE` / 저장 전 → `IllegalStateException` / `of(REVERSAL)` 거부 / `Side.opposite()` |
| `JournalEntryRepositoryTest` | 원전표 취소 상태와 역분개를 앱 계정으로 저장하고 다시 읽기(권한·V10 트리거·매핑을 함께 확인) / "코드의 전표 종류는 모두 DB가 허용한다"에서 REVERSAL은 원전표를 가리키게 / 새 테스트: 코드의 전표 상태는 모두 DB가 허용한다 |

## 검증

- **재현 → 수정:** 테스트를 먼저 써 컴파일 실패(`getStatus`, `reverse`, `Status` 없음) → 구현 → 통과. 기존 "전표 종류 DB 허용" 테스트가 REVERSAL에서 `ck_journal_entries_reversal_of` 위반으로 실패해, REVERSAL만 원전표를 가리키게 고쳤다
- **변이:** `reversal_of`의 `updatable = false`를 빼자 저장소 테스트가 `permission denied for table journal_entries`로 실패 → 되돌림
- **`./gradlew check`:** 종료 코드 0, 테스트 313개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 새 테스트가 기존 헬퍼 주석과 헬퍼 사이에 끼었다 | 주석을 헬퍼 위로 |
| SHOULD IMPROVE | `typeOf`의 REVERSAL 임시 `throw`가 "500을 막는다"는 바로 위 주석과 어긋난다. ③-b가 ④보다 먼저여야 한다 | 임시임을 주석에 적고 ROADMAP 순서에 명시 |
| SHOULD IMPROVE | ErrorCode 422 이유가 `INVALID_STATUS_TRANSITION` 주석과 중복 | 그쪽을 가리키게 |
| ALTERNATIVE → 반영 | 줄 뒤집기를 삼항 연산자 대신 `Side.opposite()`(default 없는 switch 식)로 | 사용자 결정. 역분개가 "차대를 뒤집는다"는 설명대로 읽히고, null은 조용히 DEBIT이 되지 않고 바로 실패한다 |
| ALTERNATIVE | `@DynamicUpdate` | 위 표 |
| DEFER | 일일 한도가 취소된 이체 원전표도 합산한다. `status = POSTED` 조건 필요(사용자 결정: 취소하면 한도를 돌려준다) | ④ |
| DEFER | 잠금 없이 동시 취소하면 두 번째가 UNIQUE·트리거 위반으로 500 | ④ 원전표 잠금 |
| DEFER | 원전표 `lines`는 LAZY라 트랜잭션 밖에서 `reverse()`를 부르면 `LazyInitializationException` | ④ 서비스가 트랜잭션 안에서 부른다 |
| KEEP | 검사 순서(저장 안 됨 → 역분개 → 이미 취소)와, 검증 통과 뒤에만 상태를 바꾸는 순서 | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
 M src/main/java/com/pocketbank/account/domain/JournalLineEntity.java
 M src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
 M src/main/java/com/pocketbank/shared/ErrorCode.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryEntityTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
 M ROADMAP.md
 M docs/changes/08a-reversal.md
?? docs/changes/08a-reversal-4.md
```

## 남은 작업

③-b 거래 내역의 취소 줄 표시(④보다 먼저) → ④ 취소 서비스(원전표 잠금, 당일 검사, 잔액 확인, 동시 취소, 한도 복원) → ⑤ 취소 HTTP API
