# 레슨 8 · 전수 검토 개선 R6c-2 — DB 조회 도우미를 `TestAccounts` 하나로

- 범위: 테스트용 SQL 도구 `CommittedAccounts`를 `TestAccounts`로 이름을 바꾸고 잔액·원장 줄 수 조회를 더해, 클래스마다 따로 있던 조회 도우미와 직접 쓴 SQL을 없앴다
- 상태: 커밋 전
- 파일: 테스트만 7개(이름을 바꾼 1 + 쓰는 곳 6). 운영 코드 변화 없음
- 커밋 데이터 정리 방식 통일은 각 테스트의 구조를 바꾸는 일이라 R6c-3으로 나눴다

---

## 문제

같은 조회가 이름과 기준만 달리 네 군데에 있었다.

| 위치 | 모양 |
|---|---|
| `AccountServiceTest` | 계좌 id 기준: `long accountId = accountIdOf(no)` → `balanceOf(accountId)`, `journalLineCountOf(accountId)` |
| `AccountConcurrencyTest`, `AccountControllerTest` | 계좌번호 기준 `private balanceOf(String)` (내용 같음) |
| `AccountApiTest` | 같은 SQL을 테스트 본문에 직접 씀 |

`CommittedAccounts`(커밋 데이터 삭제·개수)가 이미 테스트용 SQL 도구였다.

## 선택

| 방식 | 판단 |
|---|---|
| `CommittedAccounts`를 `TestAccounts`로 넓혀 정적 메서드로 (선택) | 테스트용 계좌 SQL이 한 클래스에 모인다. 이름이 "커밋된 계좌 지우기"에서 "테스트용 계좌 도구"로 용도와 맞아진다 |
| Spring 빈으로 등록해 `@Autowired TestAccounts accounts` | 호출에서 `jdbcClient` 인자가 빠지지만, 테스트 구성에 빈을 더해야 하고 구성이 다른 슬라이스마다 챙겨야 한다 |
| 새 클래스를 하나 더 만들고 `CommittedAccounts`는 그대로 | 같은 일을 하는 테스트 도구가 둘로 갈린다 |

- 기준을 **계좌번호**로 맞췄다. 테스트는 계좌번호로 계좌를 다루고, id 기준은 `AccountServiceTest` 한 곳뿐이었다.

```java
// 전 (AccountServiceTest)
long accountId = accountIdOf(accountNumber);
assertThat(balanceOf(accountId)).isEqualTo("1000");
assertThat(journalLineCountOf(accountId)).isEqualTo(1L);
// 후
assertThat(balanceOf(jdbcClient, accountNumber)).isEqualTo("1000");
assertThat(ledgerLineCount(jdbcClient, accountNumber)).isEqualTo(1L);
```

## 검토에서 잡은 약화 (고침)

처음 만든 `ledgerLineCount`는 `SELECT COUNT(*) FROM journal_lines WHERE account_id = (SELECT id FROM accounts WHERE account_number = :no)`였다. **계좌가 없으면 서브쿼리가 NULL이 되어 0을 돌려준다.** 전에는 `accountIdOf`의 `single()`이 예외를 냈다. 그래서 "원장이 없다(`isZero()`)" 확인이 계좌가 없어도 통과할 수 있었다(서브 에이전트 지적. 같은 계좌의 잔액 확인이 없는 테스트 2곳이 해당).

계좌 행에서 시작하도록 바꿨다: `SELECT (SELECT COUNT(*) FROM journal_lines l WHERE l.account_id = a.id) FROM accounts a WHERE a.account_number = :no` + `single()`. 없는 계좌로 부르면 `EmptyResultDataAccessException`이 나는 것을 임시 테스트로 확인했다(확인 뒤 삭제).

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 223개 통과(수 변화 없음)
- `src/test`에 `CommittedAccounts`·`accountIdOf`·`journalLineCountOf`가 남지 않았다(과거 보고서에는 당시 이름 그대로 둔다)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 바꾼 호출은 모두 같은 계좌·같은 쿼리다. 계좌번호는 UNIQUE라 서브쿼리가 두 행을 돌려줄 일이 없다 | — |
| SHOULD IMPROVE | `ledgerLineCount`가 없는 계좌에 0을 돌려줘 "원장 없음" 확인이 약해졌다 | 계좌 행에서 시작하는 쿼리 + `single()` |
| SHOULD IMPROVE | `balanceOf` 주석의 이유(BigDecimal equals의 scale)가 맞지 않다. 컬럼이 `NUMERIC(19,0)`이라 1000.0이 나올 수 없다 | "저장된 표기(scale 0)까지 고정한다. compareTo 비교는 scale 변화를 놓친다"로 |
| SHOULD IMPROVE | "고객예금 줄만 계좌를 가리킨다"가 두 곳에 있다 | `TestAccounts` 한 곳만 |
| KEEP | `balanceOf(` 일괄 치환에 사고 없음(`balance()` 위임도 정상), `journalLinesOf`의 서브쿼리 전환은 동작이 같다 | — |

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TestAccounts`(전 `CommittedAccounts`) | 이름 변경, `balanceOf(jdbc, 계좌번호)`, `ledgerLineCount(jdbc, 계좌번호)` 추가 |
| `AccountServiceTest` | `accountIdOf`·`balanceOf(long)`·`journalLineCountOf(long)` 삭제, 계좌번호 기준으로. `journalLinesOf`도 계좌번호를 받는다 |
| `AccountConcurrencyTest`, `AccountControllerTest` | 자체 `balanceOf` 삭제 |
| `AccountApiTest` | 직접 쓴 SQL 3개를 도우미로 |
| `JournalTableConstraintTest`, `JournalCommitTest` | 이름 변경 반영 |

## 바뀐 파일

```
 M ROADMAP.md
RM src/test/java/com/pocketbank/CommittedAccounts.java -> src/test/java/com/pocketbank/TestAccounts.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/JournalTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/JournalCommitTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/08-review-fixes-9.md
```

## 남은 작업

R6c-3 커밋 데이터 정리 방식 통일 → R6d 파라미터화
