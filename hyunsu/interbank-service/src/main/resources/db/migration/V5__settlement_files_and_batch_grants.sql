-- 정산일마다 처음 검사를 통과한 정산 파일. 다시 받은 파일의 해시가 다르면 이어 싣지 않는다. 고치거나 지우지 않는다
CREATE TABLE settlement_files (
    settlement_date DATE           NOT NULL,
    sha256          CHAR(64)       NOT NULL,
    line_count      BIGINT         NOT NULL,
    total           NUMERIC(19, 0) NOT NULL,
    verified_at     TIMESTAMPTZ    NOT NULL,
    CONSTRAINT pk_settlement_files PRIMARY KEY (settlement_date),
    CONSTRAINT ck_settlement_files_sha256 CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_settlement_files_summary CHECK (line_count >= 0 AND total >= 0)
);

GRANT SELECT, INSERT ON settlement_files TO pocketbank_interbank_app;

-- Batch(spring-batch-core 6.0.6 JDBC DAO)는 작업 인스턴스·작업 파라미터를 넣기만 하고 고치지 않는다
REVOKE UPDATE ON batch_job_instance, batch_job_execution_params FROM pocketbank_interbank_app;
