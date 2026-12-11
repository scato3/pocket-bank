-- Spring Batch 작업 실행 기록(JobRepository). spring-batch-core 6.0.6 의 schema-postgresql.sql 과 같은 열이다
-- 함정: Batch 를 올리면 이 스크립트가 바뀌었는지 비교해 새 마이그레이션으로 따라간다. 이 파일은 고치지 않는다
-- 작업 인스턴스 = 작업 이름 + 식별 파라미터(정산일). 같은 정산일 작업은 한 번만 끝난다(uq_batch_job_instance)
CREATE TABLE batch_job_instance (
    job_instance_id BIGINT       NOT NULL PRIMARY KEY,
    version         BIGINT,
    job_name        VARCHAR(100) NOT NULL,
    job_key         VARCHAR(32)  NOT NULL,
    CONSTRAINT uq_batch_job_instance UNIQUE (job_name, job_key)
);

CREATE TABLE batch_job_execution (
    job_execution_id BIGINT        NOT NULL PRIMARY KEY,
    version          BIGINT,
    job_instance_id  BIGINT        NOT NULL,
    create_time      TIMESTAMP     NOT NULL,
    start_time       TIMESTAMP DEFAULT NULL,
    end_time         TIMESTAMP DEFAULT NULL,
    status           VARCHAR(10),
    exit_code        VARCHAR(2500),
    exit_message     VARCHAR(2500),
    last_updated     TIMESTAMP,
    CONSTRAINT fk_batch_job_execution_instance FOREIGN KEY (job_instance_id)
        REFERENCES batch_job_instance (job_instance_id)
);

CREATE TABLE batch_job_execution_params (
    job_execution_id BIGINT        NOT NULL,
    parameter_name   VARCHAR(100)  NOT NULL,
    parameter_type   VARCHAR(100)  NOT NULL,
    parameter_value  VARCHAR(2500),
    identifying      CHAR(1)       NOT NULL,
    CONSTRAINT fk_batch_job_execution_params_execution FOREIGN KEY (job_execution_id)
        REFERENCES batch_job_execution (job_execution_id)
);

CREATE TABLE batch_step_execution (
    step_execution_id  BIGINT        NOT NULL PRIMARY KEY,
    version            BIGINT        NOT NULL,
    step_name          VARCHAR(100)  NOT NULL,
    job_execution_id   BIGINT        NOT NULL,
    create_time        TIMESTAMP     NOT NULL,
    start_time         TIMESTAMP DEFAULT NULL,
    end_time           TIMESTAMP DEFAULT NULL,
    status             VARCHAR(10),
    commit_count       BIGINT,
    read_count         BIGINT,
    filter_count       BIGINT,
    write_count        BIGINT,
    read_skip_count    BIGINT,
    write_skip_count   BIGINT,
    process_skip_count BIGINT,
    rollback_count     BIGINT,
    exit_code          VARCHAR(2500),
    exit_message       VARCHAR(2500),
    last_updated       TIMESTAMP,
    CONSTRAINT fk_batch_step_execution_job_execution FOREIGN KEY (job_execution_id)
        REFERENCES batch_job_execution (job_execution_id)
);

-- 단계가 어디까지 했는지(읽은 줄 수 등). 실패한 작업을 다시 돌리면 여기서 이어 간다
CREATE TABLE batch_step_execution_context (
    step_execution_id  BIGINT        NOT NULL PRIMARY KEY,
    short_context      VARCHAR(2500) NOT NULL,
    serialized_context TEXT,
    CONSTRAINT fk_batch_step_execution_context_step FOREIGN KEY (step_execution_id)
        REFERENCES batch_step_execution (step_execution_id)
);

CREATE TABLE batch_job_execution_context (
    job_execution_id   BIGINT        NOT NULL PRIMARY KEY,
    short_context      VARCHAR(2500) NOT NULL,
    serialized_context TEXT,
    CONSTRAINT fk_batch_job_execution_context_execution FOREIGN KEY (job_execution_id)
        REFERENCES batch_job_execution (job_execution_id)
);

CREATE SEQUENCE batch_step_execution_seq MAXVALUE 9223372036854775807 NO CYCLE;
CREATE SEQUENCE batch_job_execution_seq MAXVALUE 9223372036854775807 NO CYCLE;
CREATE SEQUENCE batch_job_instance_seq MAXVALUE 9223372036854775807 NO CYCLE;

-- 앱 계정은 실행 기록을 쓰고 고친다. 지우지 않는다(실행 이력은 남긴다)
GRANT SELECT, INSERT, UPDATE ON
    batch_job_instance, batch_job_execution, batch_job_execution_params,
    batch_step_execution, batch_step_execution_context, batch_job_execution_context
    TO pocketbank_interbank_app;
GRANT USAGE, SELECT ON batch_step_execution_seq, batch_job_execution_seq, batch_job_instance_seq
    TO pocketbank_interbank_app;
