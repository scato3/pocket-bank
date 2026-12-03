# 11a. 계정별 원장과 시산표 (완료)

- 커밋: `925d2b0`(①), ②는 커밋 전
- 검증: `./gradlew check` 종료 코드 0, 테스트 478개 통과
- 테스트 코드는 이 문서에 싣지 않는다. 묶음별 diff는 `11a-trial-balance-1.md`, `11a-trial-balance-2.md`
- 전표마다 차변 = 대변은 레슨 3a의 V4 지연 트리거가 이미 막는다. 이 레슨은 그 트리거를 거치지 않고 들어온 데이터를 **사후에 찾는** 점검이다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | `TrialBalance.compute()` 계정과목별 차변·대변·정상 방향 잔액 | 원장 전체의 차변 합계 = 대변 합계인지 보고, 계정별 잔액을 11c 마감에서 다시 쓴다 |
| ① | `TrialBalance.findUnbalancedEntryIds()` 전표별 차대 검사 | 전체 합계로는 어느 전표가 틀렸는지 모르고, 상쇄된 오류는 아예 못 본다 |
| ② | `ReconciliationJob`이 시산표 → 계좌 대사 순으로 | 별도 스케줄러 없이 기존 03:00 작업과 공통 오류 처리기를 재사용한다 |
| ② | `ErrorReporter.reportUnbalancedJournalEntries` | Sentry에는 건수만, 전표 id는 로그에 |

흐름:

```
03:00 KST  ReconciliationJob.run
  → checkTrialBalance
      TrialBalance.compute()                 (SQL 한 문장: 계정과목별 차변·대변·정상 방향 잔액)
      TrialBalance.findUnbalancedEntryIds()  (SQL 한 문장: 줄 0개 또는 차변 ≠ 대변인 전표)
      둘 다 맞으면 INFO "trial balance ok total=…"
      아니면 ERROR "trial balance mismatch totalDebit=… totalCredit=… unbalancedEntryCount=N entryIds=[…]"
             + Sentry "journal entries unbalanced"(unbalancedCount=N)
  → reconcileAccounts (레슨 11 계좌 대사)
  (예외 → SchedulingConfig 처리기 → ERROR 로그 + Sentry, 그날 남은 단계는 건너뜀)
```

---

## 2. 실제 거래 예시

고객이 1,000원을 입금했다. 원장에는 전표 하나에 두 줄이 생긴다.

| 계정 | 차변 | 대변 |
|---|---|---|
| 현금(자산, 정상 방향 차변) | 1,000 | |
| 고객예금(부채, 정상 방향 대변) | | 1,000 |

시산표: 현금 잔액 = 차변 − 대변 = 1,000, 고객예금 잔액 = 대변 − 차변 = 1,000, 전체 차변 1,000 = 대변 1,000.

장애 대응 중 운영자가 superuser로 트리거를 끄고(`session_replication_role = replica`) 현금 줄 하나를 잘못 넣었다.

- **시산표가 없으면:** 계좌 대사는 고객예금 줄만 보므로 현금 줄 하나는 못 본다. 월말 결산에서 현금이 안 맞을 때에야 드러난다
- **있으면:** 다음 날 03:00에 차변이 100 많다는 알림이 오고, 로그의 `entryIds=[…]`로 그 전표를 바로 찾는다
- 같은 날 차변만 100인 전표와 대변만 100인 전표가 함께 들어오면 전체 합계는 맞는다. 전표별 검사를 합계와 상관없이 돌리는 이유다

---

## 3. 파일별 변경

### 3-1. `TrialBalance.compute()` — 계정과목별 시산표

```java
SELECT la.code AS ledger_account, t.debit, t.credit,
       CASE la.normal_side WHEN 'DEBIT' THEN t.debit - t.credit
                           ELSE t.credit - t.debit END AS balance
  FROM ledger_accounts la
  CROSS JOIN LATERAL (
        SELECT COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0) AS debit,
               COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0) AS credit
          FROM journal_lines l
         WHERE l.ledger_account = la.code
  ) t
```

- 계정과목표에서 시작해 줄이 없는 계정도 0으로 나온다
- 부호는 계정 종류가 아니라 `normal_side`로 정한다(V5). 자산인데 대변이 정상인 차감 계정이 있다
- `Sheet.balanced()`는 `compareTo`로 비교한다. `equals`는 scale까지 본다
- 안 하면: 원장 전체가 맞는지 볼 방법이 없고, 계좌를 가리키지 않는 줄(현금 등)은 계좌 대사에도 안 걸린다

### 3-2. `TrialBalance.findUnbalancedEntryIds()` — 전표별 차대 검사

```java
SELECT e.id FROM journal_entries e
  LEFT JOIN journal_lines l ON l.journal_entry_id = e.id
 GROUP BY e.id
HAVING COUNT(l.id) = 0
    OR COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'DEBIT'), 0)
       <> COALESCE(SUM(l.amount) FILTER (WHERE l.side = 'CREDIT'), 0)
```

- V4 트리거와 같은 판정이다. 줄이 없는 전표는 차변·대변이 둘 다 0이라 줄 수도 본다
- 전체 합계가 맞아도 돌린다(사용자 결정). 상쇄된 오류를 찾는다

### 3-3. `ReconciliationJob` — 매일 시산표도 본다

```java
void run() {
    checkTrialBalance();
    reconcileAccounts();
}
```

- 알림 조건은 `!sheet.balanced() || !entryIds.isEmpty()`. 트리거 우회는 외래 키 검사도 꺼서, 없는 전표를 가리키는 줄이 생기면 전체 합계만 어긋나고 전표별 검사에는 안 걸린다
- 시산표를 먼저 둔 이유: 계좌 대사보다 범위가 넓은 점검이라 로그에서 먼저 보인다. 시산표 결과로 계좌 대사를 막지는 않는다(불일치여도 이어서 돈다)
- 시산표 쿼리가 예외면 그날 계좌 대사는 건너뛴다. 예외는 공통 오류 처리기가 Sentry로 보낸다

### 3-4. `ErrorReporter.reportUnbalancedJournalEntries`

```java
scopes.captureMessage("journal entries unbalanced", SentryLevel.ERROR, scope -> {
    scope.setTag("unbalancedCount", String.valueOf(count));
    scope.setFingerprint(List.of("journal-entry-unbalanced"));
});
```

- 계좌 불일치와 모양은 같고 fingerprint만 다르다. 원인(트리거 우회·이관 vs 잔액만 바뀜)과 대응이 달라 다른 이슈로 쌓는다

---

## 4. 재현 → 수정 기록

| 재현 | 수정 전 | 수정 후 |
|---|---|---|
| 소유자 세션에서 트리거를 끄고 차변만 있는 전표 → 시산표 | `TrialBalance` 없음(컴파일 실패) | 전체 불일치(차액 100), 그 전표 id |
| 상쇄되는 두 전표 | 〃 | 전체는 맞고 두 전표 id |
| 줄 없는 전표 | 〃 | 그 전표 id |
| 작업이 불균형 시산표를 받음 | 생성자·메서드 없음(컴파일 실패) | 건수 알림, 로그에 전표 id, 계좌 대사도 이어서 |
| 변이: 줄 수 검사 제거 / 정상 방향 무시 / 조건을 합계만으로 | — | 각각 테스트 1개가 실패 |

재현용 전표는 커밋되므로 테스트마다 지우고, 불균형 전표가 남지 않았는지 단언한다.

---

## 5. 미뤄 둔 것

- 트리거 우회 테스트 헬퍼가 `TestAccounts.delete`와 겹친다 → 테스트 정리 때 합친다
- 원장 전체 스캔 → 11c 마감 잔액 기반 증분 점검
- 로그의 id 목록 상한 → 계좌 대사와 함께 "앞 N건 + 총건수"
- 작업이 아예 안 돈 날 → Sentry Crons

---

## 6. 면접 예상 질문

**Q. 시산표(trial balance)란 무엇이고 무엇을 확인하나요?**
모든 계정과목의 차변 합계와 대변 합계를 한 표로 모은 것입니다. 복식부기는 모든 거래를 같은 금액의 차변과 대변으로 적으므로, 원장 전체의 차변 합계는 대변 합계와 같아야 합니다. 다르면 어딘가에 한쪽만 적힌 분개가 있다는 뜻입니다. 계정별 잔액은 정상 방향 기준으로 냅니다. 자산은 차변 − 대변, 부채는 대변 − 차변입니다.

**Q. 시산표가 맞으면 장부가 맞다고 할 수 있나요?**
아닙니다. 합계만 보기 때문에 계정을 잘못 고른 분개(현금 대신 다른 자산 계정에 적음)나 양쪽을 같은 금액으로 틀리게 적은 분개는 잡지 못합니다. 서로 다른 전표의 오류가 상쇄되는 경우도 있습니다. 그래서 전표별 차대 검사를 합계와 상관없이 함께 돌리고, 고객 계좌 쪽은 계좌 잔액 대사로 따로 맞춥니다.

**Q. DB 트리거가 이미 전표마다 차대를 막는데 시산표가 왜 필요한가요?**
트리거는 막는 장치(예방 통제)이고 시산표는 찾는 장치(탐지 통제)입니다. 트리거는 superuser의 replica 모드, 소유자의 `DISABLE TRIGGER`, 백업 복원·데이터 이관으로 우회될 수 있습니다. 은행은 두 가지를 함께 둡니다. 예방이 뚫렸을 때 다음 날 안에 알아차리는 게 탐지의 역할입니다.

**Q. 일부러 틀린 데이터를 어떻게 테스트에서 만들었나요?**
트리거 때문에 정상 경로로는 만들 수 없어서, 테스트 전용 소유자(superuser) 세션에서 `SET LOCAL session_replication_role = replica`로 그 트랜잭션에서만 트리거를 끄고 넣었습니다. 이 데이터는 커밋되어 다른 테스트에 보이므로, 테스트마다 지우고 남지 않았는지 확인합니다. 작업의 분기 테스트는 시산표 객체를 가짜로 바꿔 DB 없이 봅니다.

**Q. 시산표와 계좌 대사는 무엇이 다른가요?**
시산표는 원장 안에서 차변과 대변이 맞는지, 계좌 대사는 원장과 계좌 잔액(요약 테이블)이 맞는지 봅니다. 운영자가 잔액만 고치면 원장은 멀쩡해서 시산표는 맞고 계좌 대사가 잡습니다. 현금 줄만 잘못 들어가면 계좌와 상관없어 계좌 대사는 맞고 시산표가 잡습니다.
