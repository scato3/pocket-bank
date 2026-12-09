-- 예약 작업 잠금(ShedLock). 작업 이름마다 한 행: 언제까지 누가 잡았나
-- 시각은 시간대 없는 TIMESTAMP 다. ShedLock 이 DB 시각을 timezone('utc', CURRENT_TIMESTAMP)(시간대 없는 UTC)로 넣고 비교한다
CREATE TABLE shedlock (
    name       VARCHAR(64)  NOT NULL,
    lock_until TIMESTAMP    NOT NULL,
    locked_at  TIMESTAMP    NOT NULL,
    locked_by  VARCHAR(255) NOT NULL,
    CONSTRAINT pk_shedlock PRIMARY KEY (name)
);

GRANT SELECT, INSERT, UPDATE ON shedlock TO pocketbank_interbank_app;
