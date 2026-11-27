# 레슨 8 · 전수 검토 개선 R6c-3 — 커밋 데이터 정리 방식 하나로

- 범위: 테스트가 커밋한 계좌를 지우는 방식을 "만들자마자 목록에 등록 → `@AfterEach`에서 `TestAccounts.deleteAll`" 하나로 맞췄다
- 상태: 커밋 전
- 파일: 테스트만 6개(도우미 1 + 쓰는 곳 5). 운영 코드 변화 없음

---

## 문제

커밋 경로 테스트(테스트 트랜잭션 없이 실제로 커밋)는 공유 컨테이너에 데이터가 남지 않게 직접 지워야 한다. 지우는 방식이 세 가지로 섞여 있었다.

| 방식 | 위치 |
|---|---|
| `try { … } finally { delete(…) }` | `AccountServiceTest` 8곳(그중 1곳은 저장소로 계좌만 지움), `AccountApiTest` 3곳, `JournalCommitTest` 1곳 |
| 필드 2개 + null 확인 `@AfterEach` | `AccountConcurrencyTest` |
| 목록 + `@AfterEach` 반복문 | `AccountControllerTest` |

지운 뒤 정말 지워졌는지 확인하는 곳(2개 클래스)과 안 하는 곳도 섞여 있었다.

## 선택

| 방식 | 판단 |
|---|---|
| 목록 등록 + `@AfterEach` + `TestAccounts.deleteAll` (선택) | 테스트 본문은 `committedAccounts.add(no)` 한 줄. 테스트가 실패해도 `@AfterEach`는 돈다. try/finally 들여쓰기가 사라져 본문이 읽기 쉽다 |
| JUnit 5 확장(`@RegisterExtension`)으로 Spring 컨텍스트에서 빈을 꺼내 자동 정리 | 클래스마다 남는 `@AfterEach` 3줄까지 없앨 수 있지만, 정리가 어디서 도는지 테스트 클래스에서 안 보인다(학습용으로 숨은 장치) |
| 모두 try/finally | 테스트마다 들여쓰기가 한 단계 늘고 정리 코드가 반복된다 |

- JUnit 5는 테스트마다 클래스 인스턴스를 새로 만들어 목록이 매번 비어 시작한다.
- 테스트 트랜잭션 안에서 도는 테스트에서는 목록이 비어 `@AfterEach`가 아무것도 하지 않는다(등록되더라도 정리가 테스트 트랜잭션에 합류해 함께 롤백될 뿐이다. 서브 에이전트 확인).

```java
// 전
String from = accountService.open("홍길동").accountNumber();
String to = accountService.open("김철수").accountNumber();
try {
    …본문…
} finally {
    TestAccounts.delete(jdbcClient, transactionManager, from);
    TestAccounts.delete(jdbcClient, transactionManager, to);
}
// 후
String from = accountService.open("홍길동").accountNumber();
committedAccounts.add(from);
String to = accountService.open("김철수").accountNumber();
committedAccounts.add(to);
…본문…
```

```java
// TestAccounts: 모두 지운 다음에 한 번에 확인한다
public static void deleteAll(JdbcClient jdbcClient, PlatformTransactionManager transactionManager, List<String> accountNumbers) {
    accountNumbers.forEach(accountNumber -> delete(jdbcClient, transactionManager, accountNumber));
    assertThat(accountNumbers).as("지운 뒤에도 남은 계좌")
            .filteredOn(accountNumber -> count(jdbcClient, accountNumber) > 0)
            .isEmpty();
}
```

## 검토에서 고친 것

- **처음 `deleteAll`은 계좌마다 지우고 바로 확인했다.** 앞 계좌 확인이 실패하면 뒤 계좌가 지워지지 않고 다음 테스트로 남는다. 예전 try/finally는 확인 없이 둘 다 지웠으니 후퇴였다. 모두 지운 다음 한 번에 확인하도록 바꿨다.
- **등록 위치:** 계좌를 두 개 여는 테스트가 두 번째 `open` 뒤에 둘을 한꺼번에 등록했다. 두 번째 `open`이 실패하면 첫 계좌가 남는다(예전 try도 같은 위치라 회귀는 아니다). `open`마다 바로 등록하도록 옮겼다. 원장 저장 실패 주입(`doThrow`) 뒤에 등록하던 곳도 `open` 바로 뒤로 옮겼다.

## 검증

- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 223개 통과(수 변화 없음)
- 정리가 실패하면 `deleteAll`의 확인이 테스트를 실패시켜 조용히 남는 데이터가 없다

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 예전 finally에서 지우던 계좌는 모두 등록됐다 | — |
| SHOULD IMPROVE | `deleteAll`이 계좌마다 바로 확인해 앞에서 실패하면 뒤 계좌가 남는다 | 모두 지운 뒤 한 번에 확인 |
| SHOULD IMPROVE | 두 계좌를 다 연 뒤에 등록 / 실패 주입 뒤에 등록 | `open`마다 바로 등록 |
| KEEP | 없는 계좌(`JournalCommitTest`의 `T-0000000202`)를 지워도 0행이라 통과, 저장소 삭제를 `TestAccounts.delete`로 바꾼 개설 테스트는 원장이 없어 결과가 같고 확인이 더 엄격해졌다, `deleteAll` 안의 확인은 정리 실패를 숨기지 않으려는 것이라 적절하다 | — |

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `TestAccounts` | `deleteAll(jdbc, txm, 목록)` 추가(모두 지운 뒤 남은 계좌가 없는지 확인) |
| `AccountServiceTest` | try/finally 8곳 → 등록 + `@AfterEach` |
| `AccountApiTest` | try/finally 3곳과 `deleteCommitted` → 등록 + `@AfterEach` |
| `JournalCommitTest` | try/finally 1곳 → 등록 + `@AfterEach` |
| `AccountConcurrencyTest` | null 확인 `@AfterEach` → 등록 + `@AfterEach`(테스트·도우미가 쓰는 필드 둘은 유지) |
| `AccountControllerTest` | 반복문 → `deleteAll` |

## 바뀐 파일

```
 M ROADMAP.md
 M src/test/java/com/pocketbank/TestAccounts.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/JournalCommitTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/08-review-fixes-10.md
```

## 남은 작업

R6d 파라미터화(`@CsvSource`, 테스트 안 for 루프), 컨트롤러 테스트 도우미 정리
