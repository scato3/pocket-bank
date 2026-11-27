# 레슨 7 · ② 인덱스 비교와 조회 성능 실험 (V8 부분 복합 인덱스)

- 범위: 거래 내역 조회(①, QueryDSL·줄 id 커서 그대로)에 맞는 인덱스를 폐기용 DB에서 측정해 고르고, 가장 적합한 하나만 V8에 남긴다. ID Projection 검토, Redis 캐시는 ROADMAP 11d로
- 상태: 커밋 전(① 묶음도 아직 커밋 전이라 함께 커밋된다)
- 코드 파일 1개: 마이그레이션 `V8`. 실험 스크립트 2개(`docs/experiments/`: 데이터 생성, 조회 측정)는 다시 측정할 수 있게 남긴다

---

## 마이그레이션 (새 파일)

```diff
diff --git a/src/main/resources/db/migration/V8__index_journal_lines_account_history.sql b/src/main/resources/db/migration/V8__index_journal_lines_account_history.sql
new file mode 100644
--- /dev/null
+++ b/src/main/resources/db/migration/V8__index_journal_lines_account_history.sql
@@ -0,0 +1,12 @@
+-- 거래 내역 커서 페이징(레슨 7) 인덱스. 후보 7개를 줄 300만 건에서 측정해 골랐다(docs/changes/07-transaction-history.md 2-4)
+-- 계좌 다음에 id 를 두어 계좌 줄을 최근 것부터 바로 읽고 멈춘다. 기존 (account_id) 만으로는 몰린 계좌에서 줄을 전부 읽고
+-- 정렬했다(일반 계획 437 ms → 0.06 ms)
+-- WHERE account_id IS NOT NULL: 현금 줄(account_id 없음)을 빼 같은 복합 인덱스보다 작다(95 MB → 52 MB). 지우는 기존 단일
+-- 인덱스(21 MB)보다는 크다
+-- ledger_account 로 거르지 않는 이유: 쿼리에서 그 값은 바인딩 파라미터라 일반 계획(generic plan)이 부분 인덱스를 쓰지
+-- 못한다(212 ms). account_id = $1 은 값과 상관없이 IS NOT NULL 을 뜻해 일반 계획에서도 쓴다
+-- 전제: V3 CHECK 로 account_id 가 있는 줄은 모두 고객예금이다. 계좌를 가리키는 다른 계정(대출 등)이 생기면 다시 측정한다
+CREATE INDEX ix_journal_lines_account_id_id ON journal_lines (account_id, id DESC) WHERE account_id IS NOT NULL;
+
+-- 앞 열이 같아 새 인덱스가 대신한다. 계좌 삭제 때 외래 키 검사와 원장 대사도 새 인덱스를 쓰는 것을 실행 계획으로 확인했다
+DROP INDEX ix_journal_lines_account_id;
```

- `ix_journal_lines_account_id_id`: 계좌 줄을 최근 순으로 바로 읽는다. 현금 줄(`account_id` 없음)을 빼서 크기 절반
- `ix_journal_lines_account_id`(V3) 삭제: 외래 키 검사·원장 대사가 새 인덱스를 쓰는 것을 실행 계획으로 확인했다
- 크기: 지우는 기존 인덱스 21 MB → 새 인덱스 52 MB(2.5배). 같은 속도의 복합 인덱스 a(95 MB)보다는 절반
- 전제: V3 CHECK로 `account_id`가 있는 줄은 모두 고객예금이다. 계좌를 가리키는 다른 계정이 생기면 다시 측정한다(V8 주석)
- V8은 지속 DB에 적용된 적이 없어(로컬 개발 DB는 V8 전부터 꺼져 있었다) 주석을 커밋 전에 고쳐도 체크섬 문제가 없다

## 실험

- 환경: 폐기용 `postgres:18-alpine`(18.7) 컨테이너 `pb-index-exp`, V1~V7 그대로 적용. 측정 뒤 삭제(`docker rm -f`)
- 데이터(`docs/experiments/07-index-seed.sql`): 계좌 10,000, 전표 150만(입금 50%·출금 40%·이체 10%), 줄 300만(234 MB). 몰린 계좌 30만 줄, 보통 계좌 약 135줄, 현금 줄 135만. 대량 적재 동안 전표·줄 트리거를 껐다가 켰다
- 쿼리(`docs/experiments/07-index-queries.sql`): QueryDSL이 내는 SQL과 바인딩 타입 그대로 `PREPARE`. 바인딩은 Hibernate bind 로그(`LOGGING_LEVEL_ORG_HIBERNATE_ORM_JDBC_BIND=TRACE`)로 확인했다: 첫 쪽 `(BIGINT, VARCHAR 'CUSTOMER_DEPOSIT', INTEGER)`, 다음 쪽 `(BIGINT, VARCHAR, BIGINT, INTEGER)`
- 측정: 몰린·보통 계좌 × 첫 쪽·깊은 쪽 × custom·generic, `EXPLAIN (ANALYZE, BUFFERS)`. 크기, 만드는 시간, INSERT 20만 줄 5번 중앙값. `plan_cache_mode = auto`로 7번 실행해 실제로 어느 계획을 쓰는지

| 후보 | 크기 | INSERT 20만 줄(ms) | 몰린 계좌 첫 쪽(generic) | 보통 계좌 첫 쪽(generic) | 비고 |
|---|---|---|---|---|---|
| 없음 | — | 747 | | | 비교용 |
| base `(account_id)` | 21 MB | 973 | 437 ms, Sort | 0.40 ms, Sort | 기존 |
| a `(account_id, id DESC)` | 95 MB | 1,134 | 0.06 ms | 0.07 ms | 현금 줄까지 담아 큼 |
| b `(account_id, ledger_account, id DESC)` | 152 MB | 1,278 | 0.06 ms | 0.07 ms | `ledger_account`로 더 거르는 행 0 |
| c 부분 `WHERE ledger_account = 'CUSTOMER_DEPOSIT'` | 52 MB | 1,033 | 10 ms | 212 ms | 바인딩 파라미터라 generic이 못 씀(PK 역순 병렬, 약 300만 행 버림) |
| d 커버링 `INCLUDE (journal_entry_id, side, amount)` | 176 MB | 1,423 | 0.06 ms | 0.07 ms | `ledger_account`가 없어 Index Only 안 됨 |
| d2 커버링 + `ledger_account` | 233 MB | 1,346 | 0.06 ms | 0.06 ms | Index Only. 버퍼 90 → 88(몰린)·108 → 88(보통), 따뜻한 캐시 |
| **e 부분 `WHERE account_id IS NOT NULL`** | **52 MB** | **997** | **0.06 ms** | **0.07 ms** | **선택** |

- 오프셋 비교(몰린 계좌 `OFFSET 200000`): base 306 ms·e 259 ms(임시 파일 사용) vs 커서 0.07 ms
- `auto` 모드 7번 실행: base·c 모두 custom 유지(`generic_plans = 0`). 이번 분포에서는 일반 계획으로 바뀌지 않았지만 바뀔 수 있어, 어느 계획에서도 빠른 e를 골랐다
- 다른 쓰임(e만 남긴 상태): 외래 키 검사 `Index Cond: (account_id = $1)`(generic), 원장 대사 `Index Cond: (account_id = a.id)`
- ID Projection: 엔티티 전체·`id`만 모두 유니크 인덱스 → 테이블 한 행, 버퍼 3. 차이가 없어 메서드를 추가하지 않았다
- 최종: V8을 그대로 적용해 8가지 경우 모두 0.06~0.09 ms, 정렬 없음

## 검증

- `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 172개 통과(실패·에러 0). V8이 Testcontainers DB에 적용되고 기존 테스트가 그대로 통과
- 재현(실험): 기존 인덱스에서 몰린 계좌 첫 쪽이 generic 계획 437 ms(30만 행 읽고 정렬) → V8 0.06 ms

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | "d2가 INSERT도 가장 비싸다"는 원본과 다르다(d 1,423 > d2 1,346) | d가 가장 비싸다로 고침 |
| must-fix | 이 문서의 서브 에이전트 표가 자리표시자다 | 이 표로 채움 |
| should | c 일반 계획은 병렬(`loops=3`)이라 행 수가 워커 평균이다. 보통 계좌는 99만이 아니라 약 300만 행(테이블 전체)을 버렸다 | 3을 곱한 값으로 고치고 병렬임을 적음 |
| should | "부풀음은 비교에 영향 없다"는 근거가 없다. PK 역순 수치가 측정 순서대로 늘었다 | "섞였을 수 있음(확인 안 함)"으로, 후보 인덱스 수치는 영향 없어 보임 |
| should | 새 인덱스가 지운 기존 인덱스(21 MB)보다 2.5배 크다는 사실이 빠졌다 | V8 주석·레슨 문서·이 문서에 적음. base가 작은 이유(중복 키 묶음)는 "확인 안 함"으로 |
| should | 커버링 결론이 몰린 계좌만 근거로 한다 | 보통 계좌(108 → 88, 줄 쪽 24 → 4)와 "따뜻한 캐시만 측정"을 추가 |
| should | custom 요약의 "c도 자기 인덱스" 일부가 틀리다 | 몰린 계좌 깊은 쪽은 PK 역순임을 적음 |
| should | 실험 스크립트의 `:mode` 값이 틀렸고, 스크립트에 없는 측정을 있는 것처럼 썼고, seed의 전제(빈 DB, V7까지)가 불분명하다 | 값 고침, "조회 측정만 담았다", target=7·빈 DB 전제 적음 |
| should | `DROP INDEX`의 잠금이 빠졌다 | 읽기까지 막는다는 점과 `CONCURRENTLY` 적음 |
| should | e 선택이 V3 CHECK에 기댄다 | V8 주석·문서에 전제로 적음 |
| should | ROADMAP 11d에 `[심화]` 표시가 없어 필수가 된다 | 사용자가 "향후 성능 심화 레슨"이라고 해 `[심화]` 붙임 |
| should | V8 주석을 고치기 전에 로컬 DB 적용 여부 확인 | 로컬 컨테이너가 V8 전부터 꺼져 있어 적용된 적 없음을 확인 |
| nit | 전표 비율(입금 50%·출금 40%·이체 10%), 같은 계좌 이체 약 45건, 트리거 끄기는 superuser·재검사 없음 | seed 주석·문서 고침 |
| nit | MB 단위가 10진수, base는 21 MB, INSERT 흔들림이 ±20%보다 큼 | 고침 |
| nit | "같은 인덱스" OFFSET 비교는 base·e 두 상태다, "수천 배"는 깊은 쪽만 | 고침 |
| nit | pgjdbc·plan cache 설명이 조금 앞당겨졌다, 연결마다 센다 | 다섯 번째 실행·custom 다섯 번 뒤 비교, 측정 안 함으로 |
| nit | `DESC`는 없어도 된다(ASC로도 역순 스캔) | 측정한 그대로 두고 V8 주석에서 "DESC라서 정렬이 없다"로 읽히는 표현을 뺌 |
| 출처 | 18.7·234 MB·PK 64 → 210 MB·ID Projection 버퍼 3·bind 로그는 원본 파일에 없다 | 측정 출력에서 직접 본 값이라 어디서 확인했는지 문서에 적음 |

## 바뀐 파일

- `src/main/resources/db/migration/V8__index_journal_lines_account_history.sql` (새 파일)
- `docs/experiments/07-index-seed.sql`, `docs/experiments/07-index-queries.sql` (새 파일)
- `ROADMAP.md`(② 완료, 11d 거래 내역 캐시 레슨 추가), `docs/changes/07-transaction-history.md`(2-4, Q4~Q6), 이 문서

## 남은 작업

- ③ 거래 내역 HTTP API: 정문 `AccountApi`, 커서 형식(원장 줄 id 노출), 쪽 크기 검증, `package-info`
- 운영 규모 적용 시 `CREATE INDEX CONCURRENTLY`·`DROP INDEX CONCURRENTLY`(Flyway 트랜잭션 밖). 일반 `DROP INDEX`는 읽기까지 막는다
- 레슨 11d: 과거 쪽 캐시(Cache-Aside, TTL, 적중률, 정합성 검증)
