# 레슨 3 · 테스트 정리 DELETE가 커밋되지 않던 문제

- 범위: 테스트 코드 2개만 바꿨다. 운영 코드·설정 변경은 없다
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 70개 통과
- 상태: 커밋 전

---

## 문제

`application.yml`의 `spring.datasource.hikari.auto-commit: false` 때문에, 트랜잭션 밖에서 `JdbcClient`로 실행한 SQL은 커밋되지 않는다. 커넥션을 풀에 돌려줄 때 롤백된다. ③-b에서 이 동작을 발견했고(`03-deposit-3b.md`), 같은 방식으로 정리하던 기존 테스트 두 곳도 실제로는 아무것도 지우지 못하고 있었다. 테스트가 커밋한 계좌가 공유 컨테이너에 남아 다음 테스트 클래스로 넘어갔다.

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountApiTest.java` | 정리 DELETE를 `TransactionTemplate` 안에서 실행하고, 지운 뒤 그 계좌가 0건인지 확인 | 트랜잭션 밖 DELETE는 커밋되지 않는다. 0건 확인이 같은 버그의 재발을 잡는다 |
| `AccountControllerTest.java` | `@AfterEach` 정리 DELETE를 `TransactionTemplate` 안에서 실행하고, `100-%` 계좌가 0건인지 확인 | 같은 이유 |

이유 설명은 `AccountServiceTest.deleteCommitted` 주석 한 곳에 두고, 두 파일은 그 위치만 가리킨다.

## 재현 → 통과

- 정리 뒤 "남은 계좌 0건" 단언을 먼저 넣음: 6개 테스트 모두 `expected: 0L but was: 1L`로 실패
- DELETE를 `TransactionTemplate`으로 감쌈: 6개 통과

## 서브 에이전트 검증

`JpaTransactionManager`가 연 트랜잭션의 커넥션을 `JdbcClient`가 함께 써서 커밋된다는 점, 0건 확인이 트랜잭션 밖의 다른 커넥션에서 커밋된 데이터만 보므로 실제로 커밋을 증명한다는 점, 같은 버그가 다른 테스트에는 없다는 점이 확인됐다. must-fix는 없었다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | should-fix(나중): `AccountControllerTest`는 `100-%` 계좌를 모두 지운다. HTTP 입금 API(④)가 생겨 컨트롤러 테스트가 원장을 커밋하면 `fk_journal_lines_account` 위반으로 실패한다 | 지금은 원장을 커밋하는 테스트가 스스로 지워서 문제없다. ④에서 응답으로 받은 계좌만, 줄 → 전표 → 계좌 순서로 지우게 바꾼다. ROADMAP ④에 적음 |
| 2 | 병렬 테스트를 켜면 다른 클래스의 계좌를 지울 수 있다 | 지금은 병렬 실행 설정이 없다. 위 1번을 고치면 함께 해결된다 |
| 3 | nit: 정리 주석이 두 줄로 나뉨 | 변경 없음 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03-deposit.md
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/03-review-fixes.md
```

## 남은 작업

- ④ 계정계 정문(`AccountApi.deposit`)과 채널계 HTTP 입금 API. 컨트롤러 테스트 정리는 자기가 만든 계좌만, 줄 → 전표 → 계좌 순서로
