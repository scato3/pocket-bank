# 05. 동시 출금 — lost update

- 진행: ①(`e560d22`), ②-a(`d968f3b`) 커밋. ②-b 409 응답 완료(커밋 전). ③ 낙관적 락과 비교가 남았다
- 검증: `./gradlew check` 종료 코드 0, 테스트 145개 통과(②-b 기준)
- 테스트 코드는 이 문서에 싣지 않는다. 무엇을 확인하는지만 적는다
- 묶음별 diff는 `05-lost-update-1.md`부터 있다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | `AccountRepository.findForUpdateByAccountNumber`(`PESSIMISTIC_WRITE` → PostgreSQL `FOR NO KEY UPDATE`)를 입금·출금의 첫 조회로 | 같은 계좌의 잔액 변경이 한 줄로 서서, 잔액 확인과 변경 사이에 다른 요청이 끼어들지 못한다 |
| ②-a | 커넥션마다 `lock_timeout=3s`(PgJDBC 접속 파라미터 `options`) | 한 거래가 계좌를 오래 잠가도 다른 요청이 무한정 기다리며 커넥션 풀을 바닥내지 않는다 |
| ②-b | 락 대기 초과(`PessimisticLockingFailureException`)는 409 `CONCURRENT_TRANSACTION`, WARN 로그 | 혼잡이 500·ERROR(서버 장애)로 보이지 않고, 고객에게 "잠시 후 다시 시도"를 안내한다 |

---

## 2. 파일별 변경

### 2-1. 재현 — 동시 요청 테스트 (①)

**실제 거래 예시:** 잔액 10,000원 계좌에 모바일 앱과 ATM에서 거의 같은 순간에 10,000원 출금 요청이 온다.

**락이 없을 때의 흐름** (PostgreSQL 기본 격리 수준 READ COMMITTED)

| 시점 | 요청 A | 요청 B |
|---|---|---|
| 1 | 계좌 읽음: 잔액 10,000 | |
| 2 | | 계좌 읽음: 잔액 10,000 (A가 아직 커밋 전이라 옛 값) |
| 3 | 10,000 ≥ 10,000 → 통과, 잔액 0으로 UPDATE | |
| 4 | | 10,000 ≥ 10,000 → 통과, 잔액 0으로 UPDATE (A의 변경을 덮어씀) |
| 5 | 커밋 | 커밋 |

두 건 모두 성공해 20,000원이 나갔는데 잔액은 0원이다. 잔액이 음수가 아니라서 V1의 `balance >= 0` CHECK도 막지 못한다. 원장에는 출금 전표가 두 개 남아 원장 잔액(−10,000)과 계좌 잔액(0)이 어긋난다.

**테스트로 확인한 것** (`AccountConcurrencyTest`, 실제 PostgreSQL)
- 잔액 10,000원에 10,000원 출금 8건을 `CountDownLatch`로 동시에 출발시켰더니 **8건 모두 성공**했다(두 번 실행해 두 번 같음).
- 1,000원 입금 8건을 동시에 보냈더니 잔액이 8,000원이 아니라 **1,000원**이었다. 일곱 번의 변경이 사라졌다.

**테스트 만들 때 주의한 점**
- 테스트 트랜잭션을 끈다(`NOT_SUPPORTED`). 테스트 트랜잭션은 테스트를 돌리는 스레드에만 묶여서, 켜 두면 준비한 계좌·입금이 커밋되지 않아 요청을 보내는 다른 스레드에서 보이지 않는다. 대신 만든 계좌와 원장은 직접 지운다.
- 모든 스레드가 준비된 뒤 한 번에 출발시킨다(`ready`·`start` 래치). 하나씩 출발하면 앞 요청이 끝난 뒤 다음이 와서 버그가 안 보인다.
- 스레드 수(8)를 커넥션 풀(Hikari 기본 10)보다 적게 둔다. 모든 요청이 커넥션 대기열이 아니라 DB 행 락에서 경합하게 한다.
- 락 대기 상한이 아직 없어 락이 안 풀리면 영원히 기다린다. 30초 안에 끝나지 않으면 스레드를 중단(`shutdownNow`)하고, 클래스에 `@Timeout(60)`을 달아 테스트가 멈추지 않고 실패하게 했다.
- 성공 건수만 보지 않는다. 실패가 모두 `INSUFFICIENT_BALANCE`인지, 잔액·전표 수·원장 ↔ 잔액 대사까지 본다.

### 2-2. `AccountRepository.findForUpdateByAccountNumber` — 비관적 락 (①)

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
Optional<AccountEntity> findForUpdateByAccountNumber(String accountNumber);
```

- **쿼리 메서드로 쓴 이유:** 처음엔 JPQL(`@Query("SELECT a FROM AccountEntity a WHERE …")`)로 썼다. Spring Data JPA는 이름으로 만드는 쿼리 메서드에도 `@Lock`을 붙일 수 있어서, 기존 `findByAccountNumber`와 같은 방식으로 맞췄다(사용자 결정). 두 방식 모두 나가는 SQL은 `select … from accounts ae1_0 where ae1_0.account_number=? for no key update`로 같았다(직접 확인).
- **이름 규칙:** `find`와 `By` 사이의 단어(`ForUpdate`)는 이름일 뿐 조건이 되지 않는다. 조건은 `By` 뒤(`AccountNumber`)에서 만들어지고, 잠그는 건 `@Lock`이다. 기존 `findByAccountNumber`와 이름이 겹치지 않게 이 자리를 썼다.

**락이 있을 때의 흐름**

| 시점 | 요청 A | 요청 B |
|---|---|---|
| 1 | `SELECT … FOR NO KEY UPDATE`: 행을 잠그고 잔액 10,000 읽음 | |
| 2 | | 같은 SELECT: A가 쥔 락을 **기다림** |
| 3 | 통과, 잔액 0, 출금 전표 저장, 커밋(락 해제) | |
| 4 | | 락을 얻고 **커밋된 잔액 0**을 읽음 → `INSUFFICIENT_BALANCE`, 롤백 |

- `PESSIMISTIC_WRITE`는 PostgreSQL에서 `SELECT … FOR UPDATE`가 아니라 **`FOR NO KEY UPDATE`**로 나간다. 확인: 동시성 테스트의 SQL 로그에 `for no key update of ae1_0`이 17번(준비 입금 1 + 출금 8 + 입금 8), `for update`는 0번. 처음에는 `FOR UPDATE`로 적었다가 서브 에이전트 검증에서 바로잡았다.
- 두 락의 차이: `FOR UPDATE`는 그 행을 가리키는 외래 키 검사(`FOR KEY SHARE`)까지 막는다. `FOR NO KEY UPDATE`는 기본 키를 바꾸지 않는 변경용이라 외래 키 검사는 막지 않는다. 같은 행을 `FOR NO KEY UPDATE`·`FOR UPDATE`로 잠그거나 UPDATE하려는 트랜잭션끼리는 서로 기다리므로, 잔액 변경끼리 줄 세우는 효과는 같다. 락 없는 일반 SELECT는 기다리지 않는다.
- 잔액 확인(`AccountEntity.withdraw` 안의 `compareTo`)과 차감이 락을 쥔 동안 일어난다(`lock-check-inside-lock`).
- 락 조회를 트랜잭션의 **첫 조회**로 쓴다(`lock-first-query`). 같은 트랜잭션에서 락 없이 먼저 읽으면, 나중에 락 조회로 다시 읽어도 영속성 컨텍스트가 처음 읽은(오래된) 엔티티를 돌려준다.
- 입금도 같은 메서드를 쓴다. 입금은 잔액 부족 검사가 없지만 "읽고 더해서 쓰기"라 똑같이 변경이 사라진다.
- 개설(`open`)은 새 행을 만들 뿐 기존 잔액을 바꾸지 않아 락이 필요 없다.

### 2-3. `AccountService` — 입금·출금이 락 조회를 쓴다 (①)

```java
AccountEntity account = accountRepository
        .findForUpdateByAccountNumber(accountNumber)
        .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
```

- 락은 트랜잭션이 끝날 때 풀린다. 그래서 서비스 메서드의 `@Transactional`이 락을 쥐는 범위다. 트랜잭션 안에서 외부 API를 부르면 그동안 이 계좌의 다른 요청이 모두 기다린다(`tx-no-external-call`, 레슨 13).
- 엔티티(`AccountEntity`)의 "락 전이라 동시 출금이 통과할 수 있다"는 주석을 "호출하는 쪽이 잠그고 읽는다"로 바꿨다. 최댓값 초과를 DB overflow가 마지막으로 막는다는 주석도 지웠다. 이제 동시 입금도 한 줄로 서서 엔티티 검사가 먼저 막는다.


### 2-4. `application.yml` — 락 대기 상한 (②-a)

```yaml
spring:
  datasource:
    hikari:
      data-source-properties:
        options: "-c lock_timeout=3s"
```

- **예시:** 어떤 출금 트랜잭션이 계좌를 잠근 채 오래 걸린다(느린 쿼리, 버그, 트랜잭션 안의 외부 호출 등). 같은 계좌로 온 다른 요청은 락을 기다린다.
- **상한이 없으면:** PostgreSQL 기본값은 `lock_timeout = 0`(무한 대기)이다. 기다리는 요청마다 DB 커넥션을 쥐고 있어서, 같은 계좌로 요청이 몰리면 커넥션 풀(기본 10개)이 바닥나고 **다른 계좌의 요청까지** 커넥션을 못 얻어 멈춘다. 테스트에서는 출금이 상대가 잠근 10초를 다 기다린 뒤 성공했다.
- **상한이 있으면:** 3초를 넘기면 PostgreSQL이 `55P03 canceling statement due to lock timeout`으로 그 문장을 취소한다. 트랜잭션은 롤백돼 잔액·원장이 그대로다. 테스트에서는 3.06초 만에 실패했다.
- **예외 사슬(직접 확인):** `CannotAcquireLockException`(Spring) ← `LockTimeoutException`(Hibernate) ← `PSQLException`. `CannotAcquireLockException`은 `PessimisticLockingFailureException`의 하위 클래스다. 지금은 전역 처리기의 `Exception` 처리기로 가서 500 + `traceId`가 된다. ②-b에서 409 "잠시 후 다시 시도"로 바꾼다.
- **함정 — `connection-init-sql`은 효과가 없었다:** 처음엔 규칙 문서대로 `connection-init-sql: "SET lock_timeout = '3s'"`를 썼다. 그런데 `SHOW lock_timeout`이 계속 `0`이었다. 원인(HikariCP 7.0.2 `PoolBase.executeSql` 소스로 확인): Hikari는 `isolate-internal-queries`가 꺼져 있으면 초기화 SQL을 실행만 하고 커밋하지 않는다. 이 프로젝트는 `auto-commit: false`라 `SET`이 커밋되지 않은 트랜잭션 안에 남고, 그 트랜잭션이 롤백되면(PostgreSQL의 `SET`은 트랜잭션을 따른다) 함께 되돌아간다. 그래서 커넥션을 만들 때 PostgreSQL에 넘기는 접속 파라미터(`options=-c lock_timeout=3s`)로 바꿨다. 트랜잭션과 상관없이 세션 설정으로 들어간다.
- **Flyway에도 걸린다:** 마이그레이션도 같은 커넥션 풀을 쓴다. 배포 중 긴 트랜잭션이 테이블을 쥐고 있으면 `ALTER TABLE`(V6 같은)이 3초 뒤 실패해 앱이 시작되지 않는다. PostgreSQL에서는 마이그레이션 하나가 한 트랜잭션이라 반쯤 적용되지는 않고, DDL이 락을 기다리며 뒤의 요청을 줄줄이 막는 것도 피한다(실제 배포로는 확인 안 함).
- **락마다 적용된다:** `lock_timeout`은 락 한 번 기다릴 때마다의 상한이다. 한 거래가 락을 여러 번 기다리면(레슨 6 이체) 최대 그 배수가 될 수 있다.
- **3초인 이유:** 정상 입출금은 밀리초 단위로 끝난다. 3초를 기다려도 못 얻으면 앞 거래에 문제가 있는 것이라, 오래 기다리기보다 빨리 실패시키고 다시 시도하게 하는 편이 낫다.


### 2-5. `GlobalExceptionHandler` — 락 대기 초과는 409 (②-b)

```java
@ExceptionHandler(PessimisticLockingFailureException.class)
ResponseEntity<Object> handleLockConflict(PessimisticLockingFailureException e) {
    log.warn("lock conflict: {}", e.getClass().getSimpleName());
    ErrorCode code = ErrorCode.CONCURRENT_TRANSACTION; // 409
    return json(code.status(), new HttpHeaders(), ApiResponse.failure(code));
}
```

```json
// HTTP 409
{ "code": "CONCURRENT_TRANSACTION", "message": "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요", "data": null }
```

- **전에는:** 락 대기 초과가 `Exception` 처리기로 떨어져 500 + `traceId` + ERROR 로그였다. 같은 계좌에 요청이 몰리는 정상적인 혼잡이 "서버 버그"로 알림을 울린다.
- **왜 409인가:** 요청 자체는 맞지만 지금 같은 자원(계좌)을 다른 거래가 쓰고 있어 충돌했다. 고객은 잠시 뒤 같은 요청을 다시 보내면 된다. 서버 장애(5xx)가 아니고, 고객 입력이 틀린 400도 아니다.
- **다시 보내도 안전한가:** 락 대기 초과는 첫 조회(락)에서 나서 잔액·원장이 바뀌기 전이고, 트랜잭션도 롤백된다(②-a 테스트가 확인). 그래서 이 응답을 받은 요청은 처리되지 않았다. 다만 멱등키가 없어서 "응답을 못 받은" 요청을 다시 보내면 두 번 처리될 수 있다(레슨 9). 클라이언트 타임아웃이 락 대기 3초보다 짧으면 이런 경우가 생긴다. 그리고 이 보장은 요청 하나가 트랜잭션 하나일 때만 맞다. 지급 보류 → 송금처럼 여러 트랜잭션으로 나뉘는 흐름(레슨 12a·13)에서는 앞 단계가 이미 커밋됐을 수 있다.
- **로그:** WARN, 예외 클래스 이름과 SQLState만. 예외 메시지에는 SQL이 있어서 응답에도 로그에도 싣지 않는다. 락 대기 초과(55P03)와 데드락(40P01)은 Spring 예외 클래스가 같아서(`CannotAcquireLockException`, 소스 기준) SQLState로 구분한다. 많이 쌓이면 락을 오래 쥐는 거래가 있다는 신호다.
- **처리기 선택:** 전역 처리기 안에서 예외 계층이 더 가까운 처리기가 선택된다. `CannotAcquireLockException`은 `PessimisticLockingFailureException`의 하위 클래스라 `Exception` 처리기보다 이 처리기가 먼저다.

---

## 3. 재현 → 수정 기록

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 잔액 10,000원에 10,000원 출금 8건 동시 → 8건 모두 성공(`expected: 1 but was: 8`) | 입금·출금의 첫 조회를 `findForUpdateByAccountNumber`로 | 1건 성공, 7건 `INSUFFICIENT_BALANCE`, 잔액 0, 출금 전표 1개, 대사 일치 |
| 1,000원 입금 8건 동시 → 잔액 1,000원(`expected: "8000" but was: "1000"`) | 같음 | 잔액 8,000원, 대사 일치 |

수정 후 동시성 테스트를 세 번 연달아 돌려 모두 통과했다.

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| `SHOW lock_timeout`이 `0`, 다른 거래가 10초 잠근 계좌의 출금이 10.1초 기다린 뒤 성공 | `connection-init-sql`의 `SET` → 여전히 `0`(효과 없음) → 접속 파라미터 `options=-c lock_timeout=3s` | `3s`, 출금이 3.06초 만에 `CannotAcquireLockException`, 잔액·원장 그대로 |
| 락 대기 초과(`CannotAcquireLockException`)가 500 + `traceId`(`expected: 409 but was: 500`) | 전역 처리기에 `PessimisticLockingFailureException` 처리기 | 409 `CONCURRENT_TRANSACTION`, `data` null |

---

## 4. 면접 예상 질문

**Q1. lost update가 무엇이고 은행에서 왜 위험한가요?**
두 트랜잭션이 같은 값을 읽고 각자 계산해 쓰면, 나중에 쓴 쪽이 앞의 변경을 덮어써 한 번의 변경이 사라지는 현상입니다. 출금이면 잔액보다 많은 돈이 나가고, 입금이면 고객 돈이 사라집니다. 잔액이 음수가 아닐 수 있어 DB CHECK로도 못 막습니다.

**Q2. `@Transactional`만 붙이면 동시성 문제가 해결되지 않나요?**
아닙니다. PostgreSQL 기본 격리 수준(READ COMMITTED)에서는 일반 SELECT가 행을 잠그지 않습니다. 두 트랜잭션이 같은 잔액을 읽고 둘 다 검사를 통과합니다. 트랜잭션은 "함께 반영되거나 함께 롤백"을 보장할 뿐, 다른 트랜잭션이 같은 행을 읽는 걸 막지 않습니다.

**Q3. 비관적 락은 어떻게 동작하나요?**
`SELECT … FOR UPDATE`(JPA `PESSIMISTIC_WRITE`. Hibernate는 PostgreSQL에서 외래 키 검사를 막지 않는 `FOR NO KEY UPDATE`를 씁니다)로 읽는 순간 행을 잠급니다. 같은 행을 잠그려는 다른 트랜잭션은 앞 트랜잭션이 끝날 때까지 기다렸다가, 커밋된 최신 값을 읽습니다. 잔액 확인과 변경이 락을 쥔 동안 일어나므로 끼어들 틈이 없습니다.

**Q4. 락 조회를 트랜잭션의 첫 조회로 해야 하는 이유는?**
JPA 영속성 컨텍스트는 같은 트랜잭션에서 이미 읽은 엔티티를 다시 DB 값으로 덮어쓰지 않습니다. 락 없이 먼저 읽고 나중에 `FOR UPDATE`로 다시 읽으면, 락은 잡히지만 돌려받는 객체는 처음 읽은 오래된 엔티티라 lost update가 그대로 납니다.

**Q5. 동시성 버그는 어떻게 테스트하나요?**
실제 DB에서 여러 스레드가 같은 계좌로 동시에 요청을 보내게 합니다. `CountDownLatch`로 모든 스레드를 준비시킨 뒤 한 번에 출발시키고, 테스트 트랜잭션은 끕니다. 성공 건수뿐 아니라 잔액, 원장 전표 수, 원장과 잔액의 대사 같은 불변식을 확인합니다. 하나씩 보내는 테스트로는 이 버그가 절대 드러나지 않습니다.

**Q6. 비관적 락을 쓰려면 JPQL을 직접 써야 하나요?**
아닙니다. Spring Data JPA는 `findForUpdateByAccountNumber`처럼 이름으로 만드는 쿼리 메서드에도 `@Lock(PESSIMISTIC_WRITE)`을 붙일 수 있습니다. `find`와 `By` 사이 단어는 조건이 아니라 이름이라, 락 없는 `findByAccountNumber`와 나란히 둘 수 있습니다. 이 프로젝트에서 두 방식이 같은 SQL을 내는 것을 로그로 확인했습니다.

**Q7. 비관적 락을 쓰면 생기는 운영 위험은? 어떻게 줄였나요?**
락을 쥔 트랜잭션이 오래 걸리면 같은 행을 원하는 요청이 모두 줄을 섭니다. 기다리는 요청마다 DB 커넥션을 쥐고 있어서 커넥션 풀이 바닥나면 상관없는 요청까지 멈춥니다. PostgreSQL 기본은 무한 대기라, 커넥션마다 `lock_timeout`(3초)을 걸어 그 이상은 기다리지 않고 실패시킵니다. 그리고 락을 쥔 트랜잭션은 짧게 유지합니다(트랜잭션 안에서 외부 API를 부르지 않기).

**Q8. 락 대기 시간을 넘긴 요청에는 어떤 응답을 주나요?**
409와 `CONCURRENT_TRANSACTION` "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"를 줍니다. 서버 버그가 아니라 같은 계좌를 다른 거래가 쓰고 있어서 생긴 충돌이라 5xx로 장애 알림을 울리지 않고 WARN 로그만 남깁니다. 실패한 요청은 잔액을 바꾸기 전에 롤백돼서 다시 보내도 됩니다. 다만 응답을 못 받은 요청의 재시도는 멱등키가 있어야 안전합니다.
