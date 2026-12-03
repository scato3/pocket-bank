# 레슨 10 · ③ 동시성 테스트: 시간 대신 DB 락 대기로 확인

- 범위: `IdempotencyStoreConcurrencyTest`의 `Thread.sleep(500)` 두 곳. 운영 코드는 바꾸지 않는다
- 상태: 커밋 전
- 사용자 결정: `pg_blocking_pids` + Awaitility (직접 폴링 루프, 그대로 두기와 비교해 고름)
- `DbTimeoutTest.pauseJava`의 `Thread.sleep`은 "자바가 멈춘 상황(GC 등)" 흉내라 그대로 둔다

---

## 무엇이 문제였나

같은 멱등키로 두 요청이 동시에 오면 뒤 요청의 `INSERT`는 앞 트랜잭션이 끝날 때까지 DB에서 기다려야 한다. 테스트는 이것을 이렇게 확인했다.

```java
Thread.sleep(500);
assertThat(second).isNotDone();
```

500ms 뒤 "뒤 요청이 아직 안 끝났다"만 본다. 안 끝난 이유가 락 대기인지, 뒤 요청이 아직 DB에 닿지도 않았는지는 구분하지 못한다. 그리고 매번 1초(테스트 두 개 × 500ms)를 그냥 기다린다.

## 재현 → 수정

| 단계 | 변이 | 결과 |
|---|---|---|
| 재현 | 뒤 요청이 DB가 아니라 자바 래치(`finish`)를 기다린 뒤 선점하게 바꿈. DB 락 대기는 한 번도 일어나지 않는다 | 예전 테스트 **통과**(exit 0). 거짓 통과 |
| 수정 후 | 같은 변이 | `ConditionTimeoutException`으로 **실패**(exit 1) |
| 수정 후 | 변이 없음 | 통과 |

## 바꾼 것

| 파일 | 변경 |
|---|---|
| `IdempotencyStoreConcurrencyTest` | 앞 트랜잭션이 선점한 뒤 `pg_backend_pid()`를 `CompletableFuture<Integer>`로 넘긴다(`claimed` 래치 대신). `awaitBlockedBy(pid)`는 `pg_stat_activity`에서 `pg_blocking_pids(pid)`에 앞 PID가 들어 있는 세션이 생길 때까지 Awaitility로 최대 5초 폴링한다. 그 뒤의 `isNotDone()`은 같은 것을 다시 보는 단언이라 지웠다. 래치 helper `await`는 Awaitility `await()`와 이름이 겹쳐 `awaitLatch`로 바꿨다(같은 이름의 멤버 메서드가 static import를 가린다) |
| `build.gradle.kts` | 아래 diff |

### build.gradle.kts

```diff
@@ -54,6 +54,7 @@ dependencies {
     }
     annotationProcessor("io.github.openfeign.querydsl:querydsl-apt:$querydslVersion:jpa")
     testImplementation("org.springframework.modulith:spring-modulith-starter-test")
+    testImplementation("org.awaitility:awaitility")
     testRuntimeOnly("org.junit.platform:junit-platform-launcher")
 }
```

Awaitility 4.3.0은 이미 `spring-modulith-starter-test`를 거쳐 테스트 클래스패스에 있었다. 직접 쓰는 라이브러리를 남의 전이 의존성에 기대지 않으려고 명시했다. 버전은 Boot BOM이 관리한다.

## 왜 `pg_blocking_pids`인가

- `pg_stat_activity.wait_event_type = 'Lock'`만 보면 다른 테스트 세션의 락 대기도 잡힌다. `pg_blocking_pids(pid)`는 "누가 이 세션을 막고 있나"를 돌려줘서, 앞 트랜잭션 PID로 좁힐 수 있다
- `pg_backend_pid()`는 앞 트랜잭션 안에서 `JdbcClient`로 부른다. `JpaTransactionManager`가 트랜잭션의 JDBC 커넥션을 `DataSourceUtils`에 묶어 두어 같은 커넥션(같은 PID)이 나온다. 다른 커넥션이었다면 수정 후 테스트가 통과하지 못했다

## 검증

- `./gradlew check`: 종료 코드 0, 테스트 467개 그대로 모두 통과 (리뷰 반영 뒤 다시 돌림)
- 서브 에이전트 검증(읽기 전용)
  - **MUST FIX**: 없음
  - **SHOULD IMPROVE**: `awaitBlockedBy` 뒤의 `assertThat(second).isNotDone()`은 지워도 된다. 앞 PID에 막혀 있다는 것이 곧 아직 안 끝났다는 뜻이고, 락 상한(3초)을 넘겨 예외로 끝나면 `second.get`에서 드러난다 → **반영**(두 줄 삭제)
  - **ALTERNATIVE**: `AccountConcurrencyTest`의 데드락·해지/입금 테스트에도 "실제로 락을 다퉜나"를 붙일 수 있다. 다만 이 테스트들은 결과 불변식(잔액·원장)을 보고 경합은 반복으로 만든다. "아직 안 끝났다"를 시간으로 보는 단언이 없어 같은 거짓 통과 패턴은 아니다
  - **DEFER**: `awaitBlockedBy`가 실패하면 `finish` 래치가 안 풀려 앞 트랜잭션이 최대 10초 열려 있다. 실패 경로에서만 생기고 정리가 막히지도 않아(커밋 안 된 행은 정리 DELETE에 안 보이고, 뒤 요청은 락 상한 3초로 끝남) 고치지 않았다
  - **KEEP**: 같은 커넥션(`IdempotencyStore`가 `JdbcClient`로 INSERT, 통과 자체가 증거), 앱 계정 권한(`pg_stat_activity`의 `pid`는 다른 사용자 행도 보이고 `pg_blocking_pids`도 제한 없음), 다른 세션 간섭 없음(병렬 실행 설정 없음, 키는 랜덤 UUID), Awaitility 명시, 별칭 문자열, 주석 두 줄, 락 상한 시간 측정 단언(`AccountConcurrencyTest`·`DbTimeoutTest`: 상한값 자체를 검증하므로 거짓 통과 아님)

## 바뀐 파일

- `build.gradle.kts`
- `src/test/java/com/pocketbank/account/domain/IdempotencyStoreConcurrencyTest.java`
- `ROADMAP.md`
- `docs/changes/10-review-fixes-11.md` (새 파일)

## 남은 작업

- 레슨 11 대사(reconciliation)
