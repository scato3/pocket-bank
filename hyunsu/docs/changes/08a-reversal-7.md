# 레슨 8a · ④-b 동시 취소와 한도 복원

- 범위: 이체를 취소하면 그날 한도에서 빠지게 한다(`DailyTransferLimit`에 `status = POSTED`). ④-a의 잠금이 실제로 무엇을 막는지 동시성 테스트와 변이로 확인한다
- 상태: 커밋 전
- 사용자 결정: 이체를 취소하면 그날 한도를 돌려준다(레슨 8a 시작 때 결정)
- 파일: 운영 1개(`DailyTransferLimit`), 테스트 2개(`AccountConcurrencyTest`, `AccountCancelTest`)

---

## 무엇을 확인했나

④-a를 설계할 때 나눈 질문("UNIQUE가 있는데 원전표 잠금이 왜 필요한가", "계좌번호만 읽는 조회가 왜 필요한가")을 테스트로 남겼다. 잠금을 하나씩 빼는 변이로 각각 무엇이 깨지는지 봤다.

| 테스트 | 정상 | 원전표 잠금을 빼면(`findById`) | 계좌 엔티티를 락 없이 읽으면(`findById(…).map(getAccountNumber)`) |
|---|---|---|---|
| 1만 원 입금을 동시에 8번 취소 | 1건 성공, 7건 `TRANSACTION_ALREADY_CANCELED` | 뒤 요청이 옛 POSTED를 읽고 진행해 **`INSUFFICIENT_BALANCE`(잔액이 부족합니다)** | — |
| 3천 원 출금을 동시에 8번 취소 | 1건 성공, 7건 `TRANSACTION_ALREADY_CANCELED`, 잔액 1만 원 | 돈이 들어오는 쪽이라 잔액 검사가 막지 못하고 **`uq_journal_entries_reversal_of` 위반 → `DataIntegrityViolationException`(500)**. 돈은 UNIQUE가 지킨다 | — |
| 이체 취소 + 받은 계좌 1천 원 입금 동시(20쌍) | 보낸 계좌 1,000, 받은 계좌 1,000 | — | 첫 쌍에서 **받은 계좌 0원**: 취소가 입금 전 잔액(200)의 엔티티로 계산해 덮어써 입금 1,000원이 사라졌다 |

- **정리:** "한 거래는 한 번만 역분개"는 DB(UNIQUE)가 마지막에 지킨다. 원전표 잠금은 그걸 올바른 업무 오류(422)로 바꾼다. 제약 위반을 변환하는 방식은 첫 줄처럼 UNIQUE까지 가기 전에 다른 오류로 끝나는 경우를 고치지 못한다. "잔액 = 원장 합계"는 어떤 제약도 잡지 못해(셋째 줄의 결과는 잔액 ≥ 0, 차대, UNIQUE를 모두 통과한다) "잠그기 전에 계좌 엔티티를 읽지 않는다"로만 막는다.

## 한도 복원

- **재현:** 하루 한도 500만 원을 다 쓴 이체를 취소한 뒤 다시 500만 원을 보내면 `DAILY_TRANSFER_LIMIT_EXCEEDED`. 취소된 원전표도 TRANSFER라 합계에 들어갔다.
- **수정:** 한도 집계에 `entry.status.eq(Status.POSTED)`. 역분개 전표는 종류가 REVERSAL이라 원래 빠진다.
- **동시성:** 이체는 보낸 계좌를 잠그고 한도를 세고, 취소는 보낸 계좌를 잠그고 상태를 바꾼다. 같은 계좌 락 안이라 엇갈리지 않는다(READ COMMITTED라 락을 기다린 집계는 커밋된 REVERSED를 본다).
- 취소는 당일만 되고 한도도 원전표 시각의 한국 날짜로 세서, 다른 날 한도에는 영향이 없다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
index 728759a..7317a80 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
@@ -1,6 +1,7 @@
 package com.pocketbank.account.domain;
 
 import com.pocketbank.account.domain.JournalEntryEntity.EntryType;
+import com.pocketbank.account.domain.JournalEntryEntity.Status;
 import com.pocketbank.account.domain.JournalLineEntity.LedgerAccount;
 import com.pocketbank.account.domain.JournalLineEntity.Side;
 import com.pocketbank.shared.BusinessException;
@@ -49,6 +50,9 @@ class DailyTransferLimit {
                         line.ledgerAccount.eq(LedgerAccount.CUSTOMER_DEPOSIT),
                         line.side.eq(Side.DEBIT),
                         entry.entryType.eq(EntryType.TRANSFER),
+                        // 취소한 이체는 빼서 그날 한도를 돌려준다(레슨 8a 사용자 결정). 취소는 보낸 계좌를 잠그고 상태를 바꿔
+                        // 이 집계(같은 계좌 락 안)와 엇갈리지 않는다
+                        entry.status.eq(Status.POSTED),
                         entry.postedAt.goe(todayStart.toInstant()),
                         entry.postedAt.lt(todayStart.plusDays(1).toInstant()))
                 .fetchOne();
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountConcurrencyTest` | 같은 입금을 동시에 8번 취소 / 같은 출금을 동시에 8번 취소 / 이체 취소와 받은 계좌 입금을 동시에 20쌍. 원전표 id를 읽는 도우미 |
| `AccountCancelTest` | 취소한 이체는 그날 한도에서 빠진다(두 번째 500만 원 이체 성공, 두 계좌 잔액) |

## 검증

- **재현 → 수정:** 한도 테스트 `DAILY_TRANSFER_LIMIT_EXCEEDED` → 통과. 테스트가 SQL로 잔액을 읽기 전에 flush 하지 않아 한 번 틀린 값(1000만)을 읽었다 → flush 추가(JdbcClient는 Hibernate 자동 flush를 부르지 않는다)
- **변이:** 한도의 status 조건 제거 → 실패 / 위 표의 잠금 변이 두 가지 → 각각 실패 → 모두 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 335개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | 동시 취소 테스트가 입금 취소뿐이라, 잔액 검사가 도와주지 않는 쪽(출금 취소)에서 "잠금 1차, UNIQUE 2차"가 고정되지 않는다 | 출금 동시 취소 테스트 추가, 변이로 UNIQUE 500 확인 |
| SHOULD IMPROVE | 한도 테스트가 보낸 계좌만 본다 | 받은 계좌 잔액도 확인 |
| ALTERNATIVE | 계좌·일자별 "오늘 보낸 금액" 카운터 행 | 조회는 빠르지만 원장과 어긋날 위험. 지금 규모에서는 원장 집계 유지 |
| DEFER | 한도 가까운 계좌에서 취소와 새 이체 동시 | 결과가 순서에 따라 갈리고 불변식(오늘 합계 ≤ 한도)은 기존 동시 이체 테스트가 본다 |
| KEEP | 한도 집계와 취소의 같은 계좌 락, 인덱스(`ix_journal_lines_account_id_id` + 전표 PK), 반복 테스트의 결정성(정상 코드는 흔들리지 않고 변이 검출만 확률적) | — |

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
 M src/test/java/com/pocketbank/account/domain/AccountCancelTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M ROADMAP.md
 M docs/changes/08a-reversal.md
?? docs/changes/08a-reversal-7.md
```

## 남은 작업

⑤ 취소 HTTP API: 원거래번호를 밖에 어떻게 보일지(거래 내역에 싣는 식별자, 내부 id 노출 여부), `POST …/transactions/{id}/cancel` 같은 경로, 오류 응답
