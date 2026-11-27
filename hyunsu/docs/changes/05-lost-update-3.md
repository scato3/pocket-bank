# 레슨 5 · ③ 낙관적 락(@Version)과 비교 (실험 후 되돌림)

- 범위: 잔액 변경을 잠시 낙관적 락으로 바꿔 같은 동시성 테스트를 돌려 보고, 결과를 레슨 문서에 남긴 뒤 되돌린다. 운영 코드·스키마 변화 없음
- 상태: 커밋 전
- 방식 결정: "실험 후 문서로"(사용자 결정). 다른 선택지는 `@Version`을 이중 방어로 남기기, 문서로만 비교하기였다
- 코드 파일 0개: 문서와 ROADMAP만 바뀐다

---

## 실험 (되돌림)

잠시 바꾼 것(손으로 쓴 요약, 실제 `git diff` 아님). 결과 기록 뒤 `git checkout`과 파일 삭제로 모두 되돌렸고, `git status`가 깨끗한 것을 확인했다. 임시 V7은 매번 새로 만드는 테스트 컨테이너에만 적용됐다(`TestcontainersConfiguration`에 재사용 설정이 없고, 로컬 개발 DB 컨테이너는 꺼져 있었다).

```diff
+-- 임시 V7__experiment_accounts_version.sql
+ALTER TABLE accounts ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

 // AccountEntity
+    @jakarta.persistence.Version
+    @Column(name = "version", nullable = false)
+    private long version;

 // AccountService.deposit·withdraw
-                .findForUpdateByAccountNumber(accountNumber)
+                .findByAccountNumber(accountNumber)
```

동시성 테스트에 성공·실패 건수를 출력하는 줄을 잠시 넣어 세 번 돌렸다(세 번 모두 같은 결과).

```
EXP withdraw success=1 insufficient=0 optimistic=7 other=0 balance=0 withdrawals=1 mismatch=false
EXP deposit optimistic=7 balance=1000 deposits=1 mismatch=false
```

| 시나리오 | 비관적 락(지금) | 낙관적 락(실험) |
|---|---|---|
| 잔액 10,000원에 10,000원 출금 8건 동시 | 성공 1, `INSUFFICIENT_BALANCE` 7 | 성공 1, `ObjectOptimisticLockingFailureException` 7 |
| 1,000원 입금 8건 동시 | 8건 성공, 잔액 8,000원 | 성공 1, 실패 7, 잔액 1,000원 |
| 대사 | 맞음 | 맞음 |
| 다른 거래가 행을 오래 잠금 | 락 조회에서 3초 뒤 `CannotAcquireLockException` | 쓰기 단계(전표 INSERT의 외래 키 검사 또는 계좌 UPDATE)에서 3초 뒤 같은 예외(3.07초). 어느 문장인지는 확인 안 함 |

- 건수는 타이밍에 따라 달라진다. 8건을 래치로 한 번에 출발시켜 모두 첫 커밋 전에 읽었기 때문이다. 커밋 뒤에 읽은 요청은 낙관적 락에서도 최신 잔액을 본다

- 실패 메시지(Hibernate가 낸 SQL): `Unexpected row count (expected row count 1 but was 0) [update accounts set balance=?,owner_name=?,status=?,version=? where id=? and version=?]`
- 낙관적 락 실패는 `PessimisticLockingFailureException`과 형제 계열이라 지금 전역 처리기에서는 500이 된다(Spring 소스 기준. 실험은 서비스를 직접 불러 HTTP 응답은 실행 확인 안 함)

## 결정

잔액 변경은 비관적 락을 유지한다. 둘 다 lost update는 막지만, 낙관적 락에서는 먼저 읽어 버린 진 출금이 "잔액 부족"이라는 정확한 이유 대신 "충돌"을 받고, 정상 입금 8건 중 7건이 실패해 재시도가 필요했다. 같은 계좌로 동시 요청이 실제로 오는 잔액에는 줄을 세우는 쪽이 맞다.

## 검증

- 되돌린 뒤 `git status` 깨끗함, `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 145개 통과(실패·에러 0)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 보고서에 서브 에이전트 표 자리표시자가 남아 있다 | 이 표로 채움 |
| must-fix | 락을 오래 잡은 경우 "UPDATE가 행 락을 기다려"라고 단정했다. 전표는 IDENTITY라 `save()` 때 INSERT가 먼저 나가고, 그 외래 키 검사(`FOR KEY SHARE`)가 holder의 `FOR UPDATE`와 충돌하므로 거기서 기다렸을 수 있다 | "쓰기 단계(전표 INSERT의 외래 키 검사 또는 UPDATE), 어느 문장인지는 확인 안 함"으로 |
| should | 1건 성공·7건 충돌은 타이밍 결과다. 커밋 뒤에 읽은 요청은 낙관적 락에서도 `INSUFFICIENT_BALANCE`·성공을 받는다 | "동시에 읽은/먼저 읽어 버린" 한정과 "건수는 타이밍에 따라 다르다"를 추가 |
| should | 500 주장은 맞지만 HTTP로는 실행 확인 안 했다 | "실행 확인 안 함" 명시 |
| should | 실험 diff는 손으로 쓴 요약이다 | 그렇다고 명시 |
| nit | V7이 테스트 컨테이너에만 적용됐다는 근거 | 재사용 설정 없음·로컬 DB 꺼짐을 적음 |
| nit | 레슨 문서 검증 줄, ROADMAP 현재 위치 첫머리, 빈 줄 두 개 | 고침 |
| nit | 대안으로 조건부 UPDATE 한 문장도 있다 | 레슨 문서 결정 앞에 적음 |
| 판단 | 레슨 5 ✅는 통과 기준(동시성 테스트에서 정확히 1건 성공, ①)으로 타당 | — |

## 바뀐 파일

- `ROADMAP.md`(레슨 5 ✅, 현재 위치), `docs/changes/05-lost-update.md`(2-6 실험, Q9), 이 문서

## 남은 작업

- 레슨 6 이체: 두 계좌를 잠그는 순서와 데드락(락 대기 초과·데드락이 같은 409 처리기로 오는지 실행으로 확인)
