-- 거래 내역 커서 페이징(레슨 7) 인덱스. 후보 7개를 줄 300만 건에서 측정해 골랐다(docs/changes/07-transaction-history.md 2-4)
-- 계좌 다음에 id 를 두어 계좌 줄을 최근 것부터 바로 읽고 멈춘다. 기존 (account_id) 만으로는 몰린 계좌에서 줄을 전부 읽고
-- 정렬했다(일반 계획 437 ms → 0.06 ms)
-- WHERE account_id IS NOT NULL: 현금 줄(account_id 없음)을 빼 같은 복합 인덱스보다 작다(95 MB → 52 MB). 지우는 기존 단일
-- 인덱스(21 MB)보다는 크다
-- ledger_account 로 거르지 않는 이유: 쿼리에서 그 값은 바인딩 파라미터라 일반 계획(generic plan)이 부분 인덱스를 쓰지
-- 못한다(212 ms). account_id = $1 은 값과 상관없이 IS NOT NULL 을 뜻해 일반 계획에서도 쓴다
-- 전제: V3 CHECK 로 account_id 가 있는 줄은 모두 고객예금이다. 계좌를 가리키는 다른 계정(대출 등)이 생기면 다시 측정한다
CREATE INDEX ix_journal_lines_account_id_id ON journal_lines (account_id, id DESC) WHERE account_id IS NOT NULL;

-- 앞 열이 같아 새 인덱스가 대신한다. 계좌 삭제 때 외래 키 검사와 원장 대사도 새 인덱스를 쓰는 것을 실행 계획으로 확인했다
DROP INDEX ix_journal_lines_account_id;
