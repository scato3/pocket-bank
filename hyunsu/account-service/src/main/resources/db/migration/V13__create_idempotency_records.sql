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
