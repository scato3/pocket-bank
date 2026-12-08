-- 밖에 내보내는 거래번호(레슨 8a ⑤ 사용자 결정). 내부 id 는 은행 전체에서 늘어나는 번호라 그대로 내보내면 거래량이 드러난다
-- 커서처럼 암호화하지 않고 따로 저장하는 무작위 값으로 둔다. 거래번호는 영수증·문의에 오래 남는데, 암호화하면 키를 바꿀 때
-- 예전 번호가 모두 무효가 되고 조회할 때마다 모양이 달라진다
-- 기본값은 기존 행을 채우고, SQL 로 바로 넣는 전표(운영 수작업·테스트)도 번호를 받게 남긴다. 앱은 Java 에서 만들어 넣는다
-- 컬럼을 더하며 기존 행을 채우는 건 UPDATE 가 아니라 append-only 트리거(V10)가 돌지 않는다. 앱 계정 권한(V11)은 테이블 단위라
-- 새 컬럼의 SELECT·INSERT 도 된다
ALTER TABLE journal_entries
    ADD COLUMN public_id UUID NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE journal_entries
    ADD CONSTRAINT uq_journal_entries_public_id UNIQUE (public_id);
