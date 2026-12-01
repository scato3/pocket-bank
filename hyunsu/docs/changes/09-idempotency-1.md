# 레슨 9 · ① 멱등 기록 테이블 (V13)

- 범위: `idempotency_records` 테이블과 앱 계정 권한. 기록을 쓰는 코드는 ②, 서비스 연결은 ③, HTTP 헤더는 ④
- 상태: 커밋 전
- 사용자 결정(레슨 9 시작): 계정계 서비스가 잔액 변경과 같은 트랜잭션에서 저장 / 입금·출금·이체·취소에 `Idempotency-Key` 필수 / 같은 키 동시 요청은 먼저 기록을 넣고(선점) 기다렸다 같은 결과 / 업무 오류는 저장하지 않고 다시 처리
- 파일: 마이그레이션 1개(새 V13), 테스트 2개(새 `IdempotencyTableTest`, `AppDbRolePrivilegeTest` 거부 목록)

---

## 설계

| 컬럼 | 뜻 |
|---|---|
| `scope` | 키의 범위 = 계정계 작업(`DEPOSIT`·`WITHDRAWAL`·`TRANSFER`·`CANCEL`). HTTP의 "메서드 + 경로 템플릿"에 해당한다. CHECK로 값을 막는다 |
| `idempotency_key` | 클라이언트가 보낸 키(최대 255자, 형식 검증은 ④) |
| `request_hash` | 정규화한 요청 내용(계좌번호·금액 등)의 SHA-256 16진수. 같은 키에 다른 내용이 오면 거부하는 데 쓴다. CHECK로 형식을 막는다 |
| `result` | 처리 결과(JSONB). 선점할 때는 비어 있고 같은 트랜잭션에서 채운다 |
| `created_at` | 앱이 Clock으로 넣는다(기본값 없음, V1과 같은 이유) |

- **PK `(scope, idempotency_key)`:** "먼저 조회하고 없으면 저장"은 동시 요청이 둘 다 "없음"을 본다. 유니크 제약이 마지막 방어선이고, ②의 `INSERT … ON CONFLICT DO NOTHING` 선점도 이 제약에 기댄다.
- **진행 중 상태 컬럼이 필요 없는 이유:** 선점한 행은 커밋 전이라 다른 트랜잭션에 보이지 않고, 같은 키로 INSERT하는 쪽은 PostgreSQL이 먼저 넣은 트랜잭션이 끝날 때까지 기다리게 한다. 그래서 커밋된 행은 늘 결과가 채워져 있다(앱이 지키는 약속이고 DB가 강제하지는 않는다).
- **권한:** `SELECT, INSERT, UPDATE(result)`. `ON CONFLICT DO NOTHING`은 INSERT 권한만 있으면 된다(`DO UPDATE`면 UPDATE도 필요). 키·해시를 바꾸거나 지울 권한은 없다. 지우면 같은 키의 재시도가 다시 처리돼 두 번 출금된다.

| 다른 방식 | 판단 |
|---|---|
| 끝에서 완성된 행을 한 번에 INSERT + 앞에서 `pg_advisory_xact_lock(키 해시)`로 줄 세우기 | `result NOT NULL`을 DB가 강제할 수 있지만 잠금이 하나 더 생긴다 |
| `status`(처리 중/완료) 컬럼 | 기록을 따로 커밋하는 구조(채널계 필터 방식)에서 필요하다. 같은 트랜잭션 구조에서는 처리 중인 행이 남지 않는다 |
| `request_hash`를 `BYTEA`(32바이트) | 저장 공간이 절반이다. 64자 16진수는 늘 꽉 차 `CHAR(64)`도 문제는 없다 |
| 결과를 `TEXT`로 | JSONB는 키 순서·공백을 정규화해 재생 응답이 바이트가 아니라 의미로 같다. 바이트까지 같아야 하면 TEXT |

```sql
-- 멱등 기록(레슨 9). 클라이언트가 응답을 못 받고 같은 요청을 다시 보내면 처리하지 않고 첫 결과를 돌려준다
-- 사용자 결정: 계정계 서비스가 잔액 변경·원장과 같은 트랜잭션에서 쓴다. 기록만 남고 돈은 안 움직이거나 그 반대가 없다
-- 업무 오류로 끝난 요청은 트랜잭션과 함께 기록도 롤백돼 남지 않는다(같은 키로 다시 오면 새로 처리한다, 사용자 결정)
CREATE TABLE idempotency_records (
    -- 키의 범위. 계정계 작업 이름(DEPOSIT 등)이 HTTP 의 "메서드 + 경로 템플릿"에 해당한다
    -- 계좌번호는 범위가 아니라 요청 해시에 들어간다: 같은 키로 다른 계좌에 보내면 내용이 달라 거부된다
    scope           VARCHAR(30)  NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    -- 정규화한 요청 내용의 SHA-256(16진수). 같은 키에 내용이 다른 요청을 가려낸다
    request_hash    CHAR(64)     NOT NULL,
    -- 처리 결과. 앱은 키를 먼저 넣고(선점) 처리한 뒤 같은 트랜잭션에서 채워, 비어 있는 행을 커밋하지 않는다(DB 가 강제하지는 않는다)
    result          JSONB,
    -- 기본값 now() 를 두지 않는다(V1 과 같은 이유): 앱이 Clock 으로 넣어야 보관 기간 정리를 테스트에서 시각을 고정해 볼 수 있다
    created_at      TIMESTAMPTZ  NOT NULL,
    CONSTRAINT pk_idempotency_records PRIMARY KEY (scope, idempotency_key),
    -- 오타 난 범위로 키 공간이 갈라지지 않게 막는다. 값을 더하면 이 제약도 새 마이그레이션으로 바꾼다
    CONSTRAINT ck_idempotency_records_scope CHECK (scope IN ('DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'CANCEL')),
    CONSTRAINT ck_idempotency_records_request_hash CHECK (request_hash ~ '^[0-9a-f]{64}$')
);

-- 앱 계정: 넣고 결과만 채운다. 키·해시를 바꾸거나 지우면 같은 키의 재시도가 다른 결과를 받는다
-- 오래된 기록 정리(보관 기간)는 운영 계정의 일이다(레슨 9 이후)
GRANT SELECT, INSERT ON idempotency_records TO pocketbank_app;
GRANT UPDATE (result) ON idempotency_records TO pocketbank_app;
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `IdempotencyTableTest` (새, 앱 계정) | 같은 작업·같은 키 두 번 → PK 위반 / 작업이 다르면 같은 키도 따로 / 모르는 작업·형식이 틀린 해시 → CHECK 위반 / 결과를 JSON으로 채우기 |
| `AppDbRolePrivilegeTest` | 앱 계정은 멱등 기록의 해시를 바꾸거나 지울 수 없다(42501) |

## 검증

- **재현 → 수정:** 테스트를 먼저 써 `relation "idempotency_records" does not exist` → V13 → 통과
- **변이:** 권한을 `UPDATE, DELETE`로 넓히면 거부 테스트 2개 실패 → 되돌림
- **`./gradlew check --rerun-tasks`:** 종료 코드 0, 테스트 352개 통과

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | `created_at DEFAULT now()`가 V1 원칙(앱이 Clock으로)과 어긋남 | 기본값 제거 |
| SHOULD IMPROVE | `scope`·`request_hash` 값을 DB가 막지 않음 | CHECK 두 개와 테스트 |
| SHOULD IMPROVE | `UPDATE(result)`면 이미 채운 결과도 덮어쓸 수 있다 | ②에서 `UPDATE … WHERE result IS NULL`로 쓰고 바뀐 행 수를 확인 |
| SHOULD IMPROVE | 권한 테스트 주석이 V13 주석과 중복 | V13을 가리키게 |
| ALTERNATIVE | 위 표 | — |
| DEFER | 보관 기간·정리(결과에 예금주 이름이 남는다, `created_at` 인덱스, DELETE 권한이 있는 별도 계정). 보관 기간은 클라이언트 재시도 기간보다 길어야 한다(짧으면 만료 뒤 같은 키가 다시 처리돼 두 번 출금) / 결과 JSON 형식이 바뀔 때 예전 기록 읽기 | 이후 |
| KEEP | PK에 범위가 있어 해시에 범위를 넣지 않는다, 키 255자 | — |

## 바뀐 파일

```
 M src/test/java/com/pocketbank/account/AppDbRolePrivilegeTest.java
?? src/main/resources/db/migration/V13__create_idempotency_records.sql
?? src/test/java/com/pocketbank/account/IdempotencyTableTest.java
 M ROADMAP.md
?? docs/changes/09-idempotency.md
?? docs/changes/09-idempotency-1.md
```

## 남은 작업

② 멱등 기록 부품(선점 `INSERT … ON CONFLICT DO NOTHING`, 결과 채우기, 재생, 같은 키 동시 요청) → ③ 입금·출금·이체·취소 연결 → ④ HTTP 헤더
