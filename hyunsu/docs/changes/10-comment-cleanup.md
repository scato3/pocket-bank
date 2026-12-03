# 레슨 10 · 주석 정리 (레슨 번호·이력·코드 반복 주석 제거)

- 범위: 운영·테스트·설정의 주석만 고친다. 동작 변화는 없다
- 상태: 커밋 전
- 사용자 지시: "레슨 XX 같은 주석은 다 제거하고, 코드만 봐도 설명되는 주석은 싹 삭제. 클래스·함수가 무엇인지 정도만 남긴다"
- 사용자 결정:
  - 남길 것: 클래스·함수 한 줄 설명과, 없으면 돈·동시성·정합성·보안이 깨지는 함정
  - 범위: 운영·테스트·설정 전부
- 제외: 이미 적용된 Flyway 마이그레이션(V1~V15). 주석만 바꿔도 체크섬이 달라져 기존 DB에서 앱이 시작되지 않는다
- 파일 수 제한의 예외다(주석만 고치는 정리)
- ROADMAP의 ④(이력 주석 정리)도 이 작업으로 끝났다

---

## 기준

| 남김 | 지움 |
|---|---|
| 클래스·record·enum이 무엇인지 한 줄, 이름으로 드러나지 않는 함수 한 줄 | "레슨 N", "사용자 결정", `docs/changes` 경로, 진행 이력("전에는 …") |
| 돈·동시성 함정: 잠금 순서, 락 없이 읽으면 입금 유실, 한도는 락 뒤에 계산, 멱등 선점과 처리가 한 트랜잭션, 같은 클래스 안에서 부른 `@Transactional`은 무시됨, checked 예외는 롤백 안 됨 | 코드나 이름을 말로 다시 적은 주석, 테스트 이름이나 단언을 다시 적은 주석 |
| 정합성 함정: NUMERIC(19,0) 반올림, TIMESTAMPTZ 마이크로초, OOM이 나지 않게 검사하는 순서, 원장은 추가만 함, REMOVE cascade 금지 | 표준 개념 설명(ORDINAL, protected 생성자, `open-in-view` 등) |
| 설정 함정: Hikari init SQL 롤백, `lock_timeout` < `statement_timeout`, 유휴 상한 ≥ 트랜잭션 상한, PG18 볼륨 경로 | 출처 표시 "(XxxTest 가 확인)", 버전을 고른 경위(한 줄만 남김) |
| 테스트 함정: 테스트 트랜잭션을 끈 이유와 커밋 데이터 정리, 공유 컨테이너(`@DirtiesContext` 금지), 소유자 접속 이유, flush 시점, 시간 상한 근거 | 이제 맞지 않는 주석("상태 변경 서비스는 ③에서 만든다", "취소 서비스가 아직 없어" 등) |

## 결과

| 범위 | 주석 줄(`^\s*//`) |
|---|---|
| `src/main/java` | 327 → 203 |
| `src/test/java` | 384 → 230 |

- 코드 토큰은 바뀌지 않았다. `git diff`에서 주석이 아닌 줄의 변화는 줄 끝 주석을 지우거나 고친 것뿐이다(직접 확인).
- 코드에 "레슨 N"·"사용자 결정"·`docs/changes`가 남아 있는지 grep으로 찾았다. 0건이다.

### CLAUDE.md 주석 규칙

```diff
diff --git a/hyunsu/CLAUDE.md b/hyunsu/CLAUDE.md
index 187e0cb..7b56888 100644
--- a/hyunsu/CLAUDE.md
+++ b/hyunsu/CLAUDE.md
@@ -48,8 +48,11 @@ Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로
 - 한국어로 답한다
 - 설명 순서: 실제 거래 예시 → 기능이 없을 때 장애 흐름 → 있을 때 비교 → 핵심 메서드 2~3개 → 파일 목록. 한 번에 다 쏟지 않는다
 - 가정 상황을 늘어놓지 않는다. 코드 근거를 먼저 보이고, 확인 안 한 건 "확인 안 함"이라고 쓴다
-- 코드 주석은 **코드만 봐서는 알 수 없는 것**만 단다: 왜 이렇게 했는지, 안 하면 무엇이 깨지는지(함정), 은행 업무 규칙, 직접 확인한 사실(예: "TIMESTAMPTZ는 마이크로초까지만 저장한다")
-  - 코드를 말로 다시 적은 주석(`// 저장소`, `// 기본 키`)은 쓰지 않는다
+- 코드 주석은 두 가지만 단다
+  - 클래스·함수가 무엇인지 한 줄(이름만으로 드러나면 생략)
+  - 없으면 돈·동시성·데이터 정합성·보안이 깨지는 함정 1~2줄(예: 잠금 순서, "TIMESTAMPTZ는 마이크로초까지만 저장한다")
+  - 레슨 번호, "사용자 결정", 문서 경로, 진행 이력("전에는 …")은 코드에 쓰지 않는다. 결정과 이력은 `docs/changes`에 남긴다
+  - 코드를 말로 다시 적은 주석(`// 저장소`, `// 기본 키`), 테스트 이름이나 단언을 다시 적은 주석은 쓰지 않는다
   - 같은 설명을 여러 파일에 반복하지 않는다. 한 곳(규칙이 사는 곳)에만 둔다
   - 개념 설명(record란, @Transactional이란 등)은 코드 대신 레슨 정리 문서에 쓴다
   - 이미 적용된 마이그레이션(V1, V2 …)은 주석도 고치지 않는다. Flyway 체크섬이 바뀌어 기존 DB에서 앱이 시작되지 않는다
```

### 바뀐 파일

```
 hyunsu/.env.example                                | 12 ++---
 hyunsu/CLAUDE.md                                   |  7 ++-
 hyunsu/build.gradle.kts                            | 22 +++-----
 hyunsu/compose.yaml                                | 21 +++-----
 .../docker/postgres/initdb/01-create-app-role.sh   |  7 ++-
 .../java/com/pocketbank/account/AccountApi.java    |  7 ++-
 .../java/com/pocketbank/account/AccountStatus.java |  3 +-
 .../com/pocketbank/account/IdempotencyKey.java     |  3 +-
 .../com/pocketbank/account/TransactionPage.java    | 11 ++--
 .../pocketbank/account/domain/AccountEntity.java   | 49 ++++++-----------
 .../pocketbank/account/domain/AccountNumber.java   |  2 +-
 .../account/domain/AccountRepository.java          | 13 ++---
 .../pocketbank/account/domain/AccountService.java  | 63 ++++++++--------------
 .../account/domain/DailyTransferLimit.java         | 11 ++--
 .../account/domain/IdempotencyStore.java           | 21 +++-----
 .../account/domain/JournalEntryEntity.java         | 37 ++++++-------
 .../account/domain/JournalEntryRepository.java     |  8 ++-
 .../account/domain/JournalLineEntity.java          |  2 +-
 .../account/domain/LedgerReconciliation.java       |  9 +---
 .../account/domain/TransactionHistoryQuery.java    | 22 +++-----
 .../pocketbank/channel/api/AccountController.java  | 35 ++++--------
 .../com/pocketbank/channel/api/CursorCodec.java    | 11 ++--
 .../pocketbank/channel/api/CursorProperties.java   |  9 ++--
 .../pocketbank/channel/api/ValidAccountNumber.java | 10 ++--
 .../java/com/pocketbank/external/package-info.java |  2 +-
 .../java/com/pocketbank/shared/ApiResponse.java    |  3 +-
 .../main/java/com/pocketbank/shared/ErrorCode.java |  8 ++-
 .../java/com/pocketbank/shared/ErrorReporter.java  |  8 ++-
 .../pocketbank/shared/GlobalExceptionHandler.java  | 43 +++++----------
 .../com/pocketbank/shared/SentryEventScrubber.java |  9 ++--
 .../com/pocketbank/shared/StrictJsonConfig.java    |  9 ++--
 .../java/com/pocketbank/shared/TraceIdFilter.java  |  9 ++--
 hyunsu/src/main/resources/application.yml          | 43 ++++++---------
 .../test/java/com/pocketbank/ModularityTest.java   |  9 ++--
 .../src/test/java/com/pocketbank/TestAccounts.java | 24 ++++-----
 .../java/com/pocketbank/TestIdempotencyKeys.java   |  3 +-
 .../pocketbank/TestcontainersConfiguration.java    | 21 +++-----
 .../com/pocketbank/account/AccountApiTest.java     |  6 +--
 .../account/AccountTableConstraintTest.java        |  3 +-
 .../pocketbank/account/AppDbRolePrivilegeTest.java | 10 ++--
 .../pocketbank/account/IdempotencyTableTest.java   |  5 +-
 .../account/JournalTableConstraintTest.java        | 14 ++---
 .../account/domain/AccountCancelTest.java          | 14 ++---
 .../account/domain/AccountConcurrencyTest.java     | 31 ++++-------
 .../account/domain/AccountDomainTestConfig.java    |  5 +-
 .../account/domain/AccountEntityTest.java          | 18 +------
 .../account/domain/AccountIdempotencyTest.java     |  7 +--
 .../account/domain/AccountNumberTest.java          |  3 --
 .../account/domain/AccountRepositoryTest.java      | 10 +---
 .../account/domain/AccountServiceTest.java         | 60 +++++++++------------
 .../pocketbank/account/domain/DbTimeoutTest.java   | 12 ++---
 .../domain/IdempotencyStoreConcurrencyTest.java    |  8 ++-
 .../account/domain/IdempotencyStoreTest.java       |  8 +--
 .../account/domain/JournalCommitTest.java          | 11 ++--
 .../account/domain/JournalEntryEntityTest.java     |  6 ---
 .../account/domain/JournalEntryRepositoryTest.java |  7 +--
 .../account/domain/LedgerReconciliationTest.java   |  2 -
 .../com/pocketbank/account/domain/StepClock.java   |  2 +-
 .../domain/TransactionHistoryQueryTest.java        | 10 +---
 .../channel/api/AccountControllerErrorTest.java    |  6 +--
 .../channel/api/AccountControllerTest.java         | 39 ++++----------
 .../channel/api/AccountResponseMappingTest.java    |  2 +-
 .../channel/api/ValidAccountNumberTest.java        |  5 +-
 .../shared/GlobalExceptionHandlerTest.java         |  2 -
 .../com/pocketbank/shared/SentryReportingTest.java |  8 +--
 .../com/pocketbank/shared/TraceIdFilterTest.java   |  3 +-
 hyunsu/src/test/resources/application.properties   |  5 +-
 67 files changed, 302 insertions(+), 606 deletions(-)
```

## 검증

- **`./gradlew spotlessApply` 후 `./gradlew check`:** 종료 코드 0. `test` 469개 통과
- **설정:** `docker compose config -q`가 통과했고, `bash -n`으로 initdb 스크립트 문법을 확인했다
- **작업 방식:** 서브 에이전트 셋이 겹치지 않는 파일 묶음을 나눠 정리했다(운영·설정 / account 테스트 / 나머지 테스트). 각자 남긴 함정 주석 목록을 보고했고, 몇 파일(`application.yml`, `AccountService`)은 직접 열어 확인했다
