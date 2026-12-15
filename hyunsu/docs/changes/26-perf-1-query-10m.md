# 레슨 26 · 성능 1단계 — 원장 1천만 건에서 계정계 조회 시간

- 상태: 측정만 함. 운영 코드는 바꾸지 않았다
- 측정일: 2026-12-14 (KST)

## 환경과 데이터

- 맥북 M1(8코어, 16GB). Docker Desktop VM 메모리 약 4GB, PostgreSQL 18(alpine) 컨테이너 하나
- 설정: `shared_buffers=1GB`, `effective_cache_size=4GB`, `work_mem=16MB`, `max_wal_size=8GB` (나머지 기본값)
- 스키마: 계정계 Flyway 마이그레이션 V1~V31 그대로(인덱스 포함)
- 데이터: `perf/seed-10m.sql` (적재 3.3분)
  - 계좌 10만 개, 전표 10000000건, 원장 줄 20000000줄, 최근 365일에 고르게
  - 전표 종류: 입금 40%·출금 30%·당행 이체 30%
  - 거래 많은 계좌 1개(1번, 원장 줄 1000000줄), 나머지는 계좌당 평균 약 180줄(예: 50000번 120줄)
  - 크기: accounts 28 MB, journal_entries 1734 MB, journal_lines 3151 MB
  - 끝난 뒤 모든 계좌 잔액 = 원장 합계(잔액 대사 0건)
- 측정: 앱이 보내는 SQL(QueryDSL·JdbcClient 와 같은 형태)을 `EXPLAIN (ANALYZE, BUFFERS)`. "처음"은 DB 재시작 직후 첫 실행(OS 파일 캐시는 비우지 못했다), "반복"은 나머지 실행의 중앙값

## 결과 — 요청 처리 중 쿼리 (ms)

| 쿼리 | 처음 | 반복 | 실행 계획 |
|---|---|---|---|
| 계좌 조회(계좌번호) | 1.04 | 0.04 | Index Scan(uq_accounts_account_number) |
| 거래내역 첫 쪽 · 일반 계좌(120줄) | 16.58 | 0.19 | Nested Loop → Index Scan(ix_journal_lines_account_id_id) → Index Scan(journal_entries_pkey) |
| 거래내역 중간 쪽 · 일반 계좌 | 44.95 | 0.19 | Nested Loop → Index Scan(ix_journal_lines_account_id_id) → Index Scan(journal_entries_pkey) |
| 거래내역 첫 쪽 · 거래 많은 계좌(100만 줄) | 2.74 | 0.13 | Nested Loop → Index Scan(ix_journal_lines_account_id_id) → Index Scan(journal_entries_pkey) |
| 거래내역 중간 쪽 · 거래 많은 계좌 | 2.22 | 0.15 | Nested Loop → Index Scan(ix_journal_lines_account_id_id) → Index Scan(journal_entries_pkey) |
| 이체 한도(오늘 보낸 합계) · 일반 계좌 | 26.3 | 0.47 | Aggregate → Nested Loop → Bitmap Heap Scan(journal_lines) → Bitmap Index Scan(ix_journal_lines_account_id_id) → Index Scan(journal_entries_pkey) |
| 이체 한도(오늘 보낸 합계) · 거래 많은 계좌 | 26.68 | 11.91 | Aggregate → Nested Loop → Index Scan(ix_journal_entries_posted_at) → Index Scan(ix_journal_lines_journal_entry_id) |
| 보류 합계(오늘) | 0.03 | 0.03 | Aggregate → Seq Scan(payment_holds) |
| 거래 이벤트 대사 구간(10분) | 0.1 | 0.08 | Index Scan(ix_journal_entries_posted_at) |

모두 1ms 아래(반복), 처음 실행도 45ms 안쪽이다. 거래내역은 `(account_id, id DESC)` 인덱스와 커서 페이징 덕분에 줄이 120줄이든 100만 줄이든, 첫 쪽이든 중간 쪽이든 같은 시간이다(21줄만 읽는다). 거래 많은 계좌의 이체 한도는 플래너가 계좌 인덱스 대신 "오늘 전표"(`posted_at` 인덱스, 약 2.7만 건)부터 읽어 12ms 로 막았다.

## 결과 — 배치 쿼리 (ms)

| 쿼리 | 처음 | 반복 | 실행 계획 |
|---|---|---|---|
| 일 마감 불균형 전표(하루치) | 1276.74 | 1096.01 | Aggregate → Sort → Nested Loop → Seq Scan(journal_entries) → Index Scan(ix_journal_lines_journal_entry_id) |
| 시산표(전체) | 5341.29 | 4670.68 | Nested Loop → Index Only Scan(ledger_accounts_pkey) → Aggregate → Bitmap Heap Scan(journal_lines) → Bitmap Index Scan(ix_journal_lines_ledger_account) |
| 잔액 대사(전 계좌 vs 원장) | 4780.19 | 4999 | Aggregate → Sort → Hash Join → Seq Scan(journal_lines) → Seq Scan(accounts) → Seq Scan(ledger_accounts) |
| 불균형 전표(전체) | 18228.72 | 17625.67 | Aggregate → Merge Join → Index Only Scan(journal_entries_pkey) → Index Scan(ix_journal_lines_journal_entry_id) |

### 앱 설정(`statement_timeout=5s`)으로 다시 돌린 결과

계정계 커넥션은 `-c lock_timeout=3s -c statement_timeout=5s` 로 붙는다. 같은 옵션으로 앱 계정(`pocketbank_app`)이 돌리면:

| 쿼리 | 걸린 시간 | 결과 |
|---|---|---|
| 시산표(전체) | 3807ms | 성공 |
| 잔액 대사(전 계좌 vs 원장) | 4332ms | 성공 |
| 불균형 전표(전체) | 5181ms | **실패: canceling statement due to statement timeout** |
| 일 마감 불균형 전표(하루치) | 2044ms | 성공 |

**1천만 건에서 이미 대사 작업(`ReconciliationJob`)의 "불균형 전표(전체)" 가 5초 상한에 걸려 실패한다.** 시산표·잔액 대사도 4~5초라 데이터가 조금만 늘면 같이 실패한다. 셋 다 원장 전체를 매번 다시 읽어 데이터에 비례해 느려진다(1억 건이면 약 10배로 추정, 측정 안 함).

일 마감의 하루치 검사(`findUnbalancedEntryIds(date)`)는 `accounting_date` 인덱스가 없어 전표 1천만 건을 전부 훑는다(1.1~2초). 하루 전표 수가 아니라 **쌓인 전체 전표 수**에 비례하므로 1억 건이면 5초를 넘는다(추정).

## 고치는 방법 실험 (실험 뒤 되돌림)

| 실험 | 지금 | 실험 | 방법 |
|---|---|---|---|
| 일 마감 하루치 검사 | 1096.01ms | 69.79ms | `journal_entries(accounting_date)` 인덱스 |
| 불균형 전표 | 17625.67ms | 58.62ms | 마감 안 된 날 전표만 본다(마감한 날은 일 마감이 이미 검사했다) |
| 잔액 대사 | 4999ms | 111.97ms | 전날 마감 잔액 + 그 뒤 원장 줄. 이미 있는 `daily_account_balances.closing_balance` 를 쓸 수 있다. 불일치 0건으로 전체 대사와 같은 답 |

세 가지 모두 전체 데이터 크기와 상관없이 "하루치"에 비례하게 바뀐다.

## 검토

- **MUST FIX**: 대사 작업이 1천만 건에서 `statement_timeout` 5초로 실패한다. 대사가 조용히 멈추면 잔액·원장 어긋남을 못 잡는다
- **SHOULD IMPROVE**: 일 마감 하루치 검사에 `accounting_date` 인덱스(1억 건 전에 마감 실패)
- **ALTERNATIVE**: 대사만 별도 커넥션·긴 상한으로 돌리기(`SET LOCAL statement_timeout`). 가장 쉽지만 전체 스캔은 계속 커지고, 그동안 DB 를 몇 분씩 바쁘게 만든다. 읽기 복제본에서 돌리는 방법도 있다
- **KEEP**: 거래내역 커서 페이징, 계좌 인덱스, 이체 한도 쿼리. 100만 줄 계좌에서도 1ms 안쪽
- **확인 안 함**: API 전체 경로 P95·P99, 커넥션 풀·CPU 포화 지점(관측성 뒤 k6 로), 1억 건 실측


## 추가 측정 1 — 완전 냉시작 (2026-12-14)

방법: 쿼리마다 `docker restart pb-perf`(Postgres 캐시 비움) → `docker run --rm --privileged --pid=host alpine sh -c 'sync; echo 3 > /proc/sys/vm/drop_caches'`(Docker VM 페이지 캐시 비움, 비운 뒤 캐시 약 210MB) → 첫 실행. 맥 호스트의 캐시(`sudo purge`)는 비우지 않았다(비밀번호가 필요). Docker 디스크 이미지가 호스트 캐시에서 읽혔을 수 있다.

| 쿼리 | Postgres 재시작만(ms) | 완전 냉시작(ms) | 디스크에서 읽은 블록(8KB) | 반복(ms) |
|---|---|---|---|---|
| 계좌 조회(계좌번호) | 1.04 | 1.8 | 4 | 0.04 |
| 거래내역 첫 쪽 · 일반 계좌(120줄) | 16.58 | 21 | 81 | 0.19 |
| 거래내역 중간 쪽 · 일반 계좌 | 44.95 | 14.4 | 83 | 0.19 |
| 거래내역 첫 쪽 · 거래 많은 계좌(100만 줄) | 2.74 | 3.3 | 11 | 0.13 |
| 거래내역 중간 쪽 · 거래 많은 계좌 | 2.22 | 2.3 | 13 | 0.15 |
| 이체 한도(오늘 보낸 합계) · 일반 계좌 | 26.3 | 27.6 | 301 | 0.47 |
| 이체 한도(오늘 보낸 합계) · 거래 많은 계좌 | 26.68 | 15.8 | 791 | 11.91 |
| 보류 합계(오늘) | 0.03 | 0 | 0 | 0.03 |
| 거래 이벤트 대사 구간(10분) | 0.1 | 0.2 | 1 | 0.08 |
| 일 마감 불균형 전표(하루치) | 1276.74 | 1288.1 | 110074 | 1096.01 |
| 시산표(전체) | 5341.29 | 5411 | 425435 | 4670.68 |
| 잔액 대사(전 계좌 vs 원장) | 4780.19 | 5265 | 206442 | 4999 |
| 불균형 전표(전체) | 18228.72 | 17327 | 280755 | 17625.67 |

요청 처리 중 쿼리는 냉시작에도 28ms 안쪽이다. 읽는 블록이 수십~수백 개라 SSD 에서는 차이가 작다. 배치는 냉시작이든 아니든 수 초~17초로 같은 문제다.

## 추가 측정 2 — 거래 부하 + 대사 배치 동시 실행

- 부하: `pgbench` 16 연결, 60초, 앱과 같은 `lock_timeout=3s, statement_timeout=5s`. 스크립트는 `perf/pgbench/`
  - `history.sql`(70%): 임의 계좌 거래내역 첫 쪽
  - `transfer.sql`(30%): 두 계좌를 id 순서로 잠금 → 오늘 이체 합계 → 전표·원장 두 줄 → 잔액 두 개 → 커밋
  - **앱 이체와 다른 점(리뷰에서 지적, 2026-12-15):** 앱은 영업일 행을 `FOR SHARE` 로 읽고 멱등 키를 `idempotency_records` 에 INSERT 한다. 이 스크립트에는 둘 다 없다. 아래 TPS·"락 충돌 0" 은 그 두 경합 지점을 뺀 DB 하한 측정이다. 실제 경로 측정은 API 부하 테스트(k6)로 한다
- 대사: 부하 시작 5초 뒤 `batch.sql`(대사 작업의 세 쿼리, 상한 없이 끝까지) 을 다른 연결로 실행
- 지연은 pgbench 거래별 로그로 계산했다(트랜잭션 전체, ms)

| | 전체 TPS | 거래내역 p50 / p95 / p99 | 이체 p50 / p95 / p99 | 실패 |
|---|---|---|---|---|
| 부하만 | 1879 | 2.4 / 5.6 / 8.4 | 20.4 / 29.5 / 47.3 | 0 |
| 부하 + 대사 | 1818 | 2.5 / 6.5 / 9.6 | 20.8 / 35.4 / 48.4 | 0 |

10초 간격 TPS(부하 + 대사): 1867 → 1443 → 1428 → 1788 → 2216 → 2170. 대사가 겹친 10~30초 구간에 TPS 가 약 23% 떨어지고, 대사가 끝나자 회복했다.

대사 쿼리 시간(불균형 전표 / 잔액 대사 / 시산표): 혼자 12.0s / 4.3s / 3.4s, 부하 중 18.0s / 7.1s / 9.3s.

읽은 것:
- **락 충돌은 없다.** 대사는 읽기만 해서 MVCC 로 쓰기를 막지 않는다. 실패 0건
- **CPU·디스크 경합은 있다.** 대사가 도는 동안 TPS 가 떨어지고 이체 p95 가 오른다. 대사 쿼리도 부하 중에는 1.5~2.7배 느려져 5초 상한에서 더 확실히 실패한다
- **정합성:** 부하로 이체 약 6.7만 건을 넣은 뒤에도 잔액 대사 불일치 0건
- 이체 p50 이 20ms 로 조회(2.4ms)보다 훨씬 길다. 커밋마다 WAL 을 디스크에 쓰는(fsync) 시간과 락 대기로 보이지만 나눠 재지 않았다(확인 안 함)
- 노트북 DB 하나에서 이 조합은 약 1,900 TPS(이체 약 560 건/초)였다. 10,000 TPS 측정 전에 참고할 값이다

이 측정으로 MUST FIX 판단은 바뀌지 않는다. 오히려 낮 시간 부하와 겹치면 대사는 더 확실히 실패하므로 "하루치만 읽기"로 고치는 근거가 강해진다.

## 바뀐 파일

- `perf/seed-10m.sql` (새 파일, 측정용 시드)
- `perf/pgbench/history.sql`·`transfer.sql`·`batch.sql` (새 파일, 동시 실행 측정)
- 이 문서

## 다시 재려면

측정용 컨테이너는 `docker run ... postgres:18-alpine` 로 따로 띄웠다(compose 와 다른 포트 55433). 마이그레이션 V1~V31 을 순서대로 적용하고 `psql -f perf/seed-10m.sql`.
