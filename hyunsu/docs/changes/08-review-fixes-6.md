# 레슨 8 · 전수 검토 개선 R6a — auto-commit에 기대 우연히 통과하던 커밋 경로 테스트

- 범위: 커밋 경로 테스트(`@Transactional(propagation = NOT_SUPPORTED)`) 2개를 `@BeforeEach`로 데이터를 넣는 클래스에서 빼서 새 클래스 `JournalCommitTest`로 옮겼다. 테스트 본문은 그대로
- 상태: 커밋 전
- 파일: 테스트만 3개(새 클래스 1, 테스트를 뺀 2). 운영 코드 변화 없음
- R6을 네 묶음으로 나눴다: R6a(이번) → R6b 호출 횟수 검사 → DB 결과 → R6c 헬퍼·정리 방식 통합 → R6d 파라미터화

---

## 문제

`JournalTableConstraintTest`와 `JournalEntryRepositoryTest`는 `@BeforeEach`에서 SQL로 고정 데이터를 넣는다.

| 클래스 | `@BeforeEach`가 넣는 것 |
|---|---|
| `JournalTableConstraintTest` | 계좌 `T-0000000101` + **줄이 없는 전표 헤더** |
| `JournalEntryRepositoryTest` | 계좌 `T-0000000201` |

같은 클래스 안의 커밋 경로 테스트(`NOT_SUPPORTED`)에서는 이 `@BeforeEach`가 **트랜잭션 밖**에서 돈다. 지금은 `application.yml`의 `auto-commit: false` 때문에 그 INSERT가 커밋되지 않고 커넥션을 돌려줄 때 버려진다. 즉 테스트가 설정에 기대 **우연히** 통과하고 있었다.

## 재현 (임시로 auto-commit을 켜서 확인, 확인 뒤 되돌림)

두 클래스에만 `@TestPropertySource(auto-commit=true, provider_disables_autocommit=false)`를 임시로 붙였다.

| 클래스 | 결과 |
|---|---|
| `JournalTableConstraintTest` | `@BeforeEach`의 줄 없는 전표 헤더가 바로 커밋되며 V4 차대 트리거에 걸린다: `ERROR: ck_journal_…`. 테스트가 준비 단계에서 실패 |
| `JournalEntryRepositoryTest` | 커밋 경로 테스트 자체는 통과하지만 `@BeforeEach`의 계좌가 **실제로 커밋**돼, 같은 클래스의 나머지 테스트 6개가 `ERROR: duplicate key value violates unique constraint "uq_accounts_account_number"`로 실패 |

- 처음 실행에서는 두 테스트가 "통과"로 보였는데, 한글 테스트 이름 필터가 맞지 않아 아무것도 실행되지 않고 **이전 실행의 결과 파일**을 읽은 것이었다. 임시 확인 테스트로 설정이 적용된 것을 보고, 결과 파일을 지운 뒤 다시 돌려 위 결과를 얻었다.

## 수정과 선택

- 커밋 경로 테스트 2개를 `@BeforeEach`가 없는 새 클래스 `JournalCommitTest`로 옮겼다. 클래스 전체가 `NOT_SUPPORTED`이고, 계정계 공용 구성(R5)을 써서 **새 컨텍스트가 생기지 않는다**(컨텍스트 6개 그대로).
- 순수 JDBC 테스트의 줄 넣기 도우미는 현금 줄만 쓰도록 `insertCashLine`으로 줄였다. `account_id`를 빼면 NULL이 들어가 전과 같다(V3에 기본값 없음, 서브 에이전트 확인).
- **달라진 점:** 순수 JDBC 커밋 테스트가 `@JdbcTest`(`DataSourceTransactionManager`)에서 `@DataJpaTest`(JPA 트랜잭션 관리자)로 옮겨 왔다. 운영 앱이 쓰는 트랜잭션 관리자와 같은 쪽이라 "운영처럼 커밋 시점에 검사되는지"라는 의도에는 더 가깝다. 대신 두 테스트가 같은 관리자로 돌아 겹치는 범위가 넓어졌다.

| 다른 방식 | 판단 |
|---|---|
| `@Nested` 클래스로 옮기기 | 바깥 클래스의 `@BeforeEach`가 `@Nested` 테스트에도 돈다. 문제가 그대로다 |
| `@BeforeEach`를 지우고 각 테스트가 준비 메서드를 직접 부르기 | 두 클래스의 테스트 25개를 모두 고쳐야 한다. 커밋 경로 테스트 2개만 옮기는 편이 작다 |
| `@BeforeEach` 안에서 트랜잭션 여부를 보고 건너뛰기 | 준비가 테스트마다 다르게 도는 숨은 분기가 생긴다 |

## 전체 확인 (임시로 auto-commit을 전역으로 켜서, 확인 뒤 되돌림)

- 고친 뒤 세 클래스(29개)에 같은 임시 설정을 붙여 모두 통과했다.
- 다른 테스트에도 같은 문제가 있는지 보려고 `application.yml`의 `auto-commit: true`, `provider_disables_autocommit: false`로 **전체 테스트를 임시로** 돌렸다. **223개 모두 통과**해 auto-commit에 기대는 테스트가 더 없는 것을 확인했다. `application.yml`은 원래대로 되돌렸다(diff 없음).

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `JournalCommitTest`(새 파일) | `차대가_어긋난_전표는_커밋할_때_거부되고_아무것도_남지_않는다`, `JPA_트랜잭션에서_DB_차대_검사에_걸리면_커밋할_때_예외가_난다`(본문 그대로) |
| `JournalTableConstraintTest` | 위 첫 테스트와 쓰지 않게 된 `transactionManager` 필드 삭제 |
| `JournalEntryRepositoryTest` | 위 둘째 테스트와 쓰지 않게 된 `transactionManager` 필드 삭제 |

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 223개 통과, 컨텍스트 6개

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 주석이 가리키는 이 보고서(`08-review-fixes-6.md`)가 아직 없다 | 이 문서 |
| SHOULD IMPROVE | JDBC 커밋 테스트의 트랜잭션 관리자가 바뀌었다 | 위 "달라진 점"에 적음 |
| ALTERNATIVE | 주석이 길다. 재현 과정은 문서로 | 주석을 "왜 `@BeforeEach`가 없나"로 줄임 |
| KEEP | 남은 테스트는 모두 테스트 트랜잭션 안에서 돈다. 다른 클래스에는 `@BeforeEach` + 커밋 경로 조합이 없다(`AccountRepositoryTest`의 `NOT_SUPPORTED`는 `nextval`만 부른다). JPA 테스트 본문은 글자 단위로 같다 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/test/java/com/pocketbank/account/JournalTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
?? docs/changes/08-review-fixes-6.md
?? src/test/java/com/pocketbank/account/domain/JournalCommitTest.java
```

## 남은 작업

R6b 호출 횟수 검사 → DB 결과 → R6c 헬퍼·정리 방식 통합 → R6d 파라미터화
