# 레슨 5 · ②-a 락 대기 상한 (lock_timeout 3초)

- 범위: 모든 DB 커넥션에 `lock_timeout=3s`를 건다. 다른 거래가 계좌를 잠그고 있으면 3초까지만 기다리고 실패한다. 실패를 409 응답으로 바꾸는 일은 ②-b
- 상태: 커밋 전
- 계획 변경: ②를 ②-a(설정과 동작 확인) → ②-b(409 응답)로 나눴다. 한 번에 하면 설정·`ErrorCode`·전역 처리기와 테스트 2개다
- 코드 파일 2개: 설정 `application.yml`, 테스트 `AccountConcurrencyTest`

---

## 설정

```diff
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -6,6 +6,13 @@ spring:
     hikari:
       # 아래 provider_disables_autocommit 과 짝: 트랜잭션마다 setAutoCommit(false) 호출을 건너뛰고 커넥션을 늦게 잡는다
       auto-commit: false
+      # PostgreSQL 은 기본으로 락을 무한정 기다린다(lock_timeout = 0). 한 거래가 계좌를 오래 잠그면 같은 계좌 요청이
+      # 커넥션을 쥔 채 줄을 서 풀이 바닥난다. 3초를 넘기면 실패시킨다(AccountConcurrencyTest)
+      # 커넥션을 만들 때 접속 파라미터로 건다. connection-init-sql 은 쓰지 않는다. Hikari 는 isolate-internal-queries 가
+      # 꺼져 있으면 init SQL 을 커밋하지 않아(HikariCP 7.0.2 PoolBase.executeSql), auto-commit: false 에서는 롤백 때
+      # SET 이 되돌아간다(확인: SHOW lock_timeout 이 0)
+      data-source-properties:
+        options: "-c lock_timeout=3s"
 
   jpa:
     # 켜 두면 HTTP 요청이 끝날 때까지 DB 커넥션을 붙잡아, 트래픽이 몰리면 커넥션 풀이 바닥난다
```

- PostgreSQL 기본은 락을 무한정 기다린다(`lock_timeout = 0`). 기다리는 요청마다 커넥션을 쥐고 있어 같은 계좌로 요청이 몰리면 커넥션 풀이 바닥나고 다른 계좌의 요청까지 멈춘다
- PgJDBC 접속 파라미터 `options`로 커넥션을 만들 때 세션 설정을 건다
- 처음 쓴 `connection-init-sql: "SET lock_timeout = '3s'"`는 효과가 없었다(`SHOW lock_timeout` → `0`). HikariCP 7.0.2 `PoolBase.executeSql`은 `isolate-internal-queries`가 꺼져 있으면 초기화 SQL을 커밋하지 않는다(소스 확인). `auto-commit: false`인 이 프로젝트에서는 롤백 때 `SET`이 되돌아간다. 이 함정을 주석에 남겼다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountConcurrencyTest` | 풀 커넥션의 `SHOW lock_timeout`이 `3s` |
| | 다른 스레드가 계좌를 `FOR UPDATE`로 최대 10초 잠근 동안 출금하면 `PessimisticLockingFailureException`, 2.5~8초 사이에 실패(바로 실패도 무한 대기도 아님), 잔액 1000·출금 전표 0개 그대로 |
| | `@Timeout` 주석을 "lock_timeout 설정이 빠지면 락 대기가 끝나지 않는다"로 |

## 검증

- 재현: 설정 없이 2개 실패. `SHOW lock_timeout`이 `0`, 출금이 10.1초를 기다린 뒤 성공(`Expecting code to raise a throwable`)
- 첫 수정(`connection-init-sql`): 같은 2개가 그대로 실패(`0`, 10.07초)
- 둘째 수정(`options`): 통과. 출금이 3.06초 만에 `55P03 canceling statement due to lock timeout`
- 예외 사슬(테스트에서 잠시 출력해 확인한 뒤 되돌림): `CannotAcquireLockException` ← `org.hibernate.exception.LockTimeoutException` ← `PSQLException`
- `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 144개 통과(실패·에러 0). 서브 에이전트 반영 뒤 다시 실행해도 같다

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음 | — |
| should | yml 주석이 실패 원인을 관찰로만 적었다. HikariCP 7.0.2 `PoolBase.executeSql`은 `isolate-internal-queries`가 꺼져 있으면 init SQL을 커밋하지 않는다 | 소스를 직접 열어 확인하고 주석·레슨 문서를 그 근거로 고침 |
| should | 전역 스킬 `java-spring-rules`의 `lock-timeout` 규칙이 `connection-init-sql`을 올바른 예로 든다. `auto-commit: false`에서는 틀린다 | 사용자 결정으로 스킬의 올바른 예를 접속 파라미터 `options`로 바꾸고, `connection-init-sql` 함정과 확인 방법을 참고에 적음(레포 밖 파일이라 이 커밋에는 없다) |
| should | Flyway도 같은 풀이라 마이그레이션에 3초 상한이 걸린다 | 레슨 문서에 영향 기록. 코드는 그대로 |
| should | ②-b 전까지 락 대기 실패는 500 + ERROR 로그다. `PessimisticLockingFailureException`에는 데드락(40P01)도 들어간다 | 남은 작업에 적음. 데드락을 함께 409로 묶을지는 ②-b에서 정한다 |
| nit | 시간 단언이 위쪽(8초)만 본다 | 2.5~8초 사이로. 바로 실패하는 경우와 구분 |
| nit | 테스트 이름 "커넥션마다"인데 하나만 본다 | "풀 커넥션에"로 |
| nit | `lock_timeout`은 락 한 번마다라 여러 락을 기다리면 그 배수, PgBouncer transaction 모드에서는 `options`가 안 먹을 수 있다 | 앞의 것은 레슨 문서에. 뒤의 것은 지금 해당 없음 |

## 바뀐 파일

- `src/main/resources/application.yml`
- `src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java`
- `ROADMAP.md`, `docs/changes/05-lost-update.md`, 이 문서

## 남은 작업

- ②-b: 락 대기 초과(`PessimisticLockingFailureException`)를 409 + "잠시 후 다시 시도" 응답으로. 지금은 500 + `traceId` + ERROR 로그라 정상적인 혼잡이 서버 장애처럼 보인다. 같은 예외 계층에 데드락도 있으니 함께 정한다
- ③ 낙관적 락(`@Version`)과 비교
