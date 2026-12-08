-- 보류 무효 기록: 대외계 복구 작업이 "보류 없음"을 확인하면 그 보류 번호를 무효(VOIDED)로 남긴다
-- 늦게 도착한 묶기 요청은 같은 번호의 유니크 제약에 걸려 묶지 못한다(묶은 뒤 아무도 풀지 않는 보류를 막는다)
-- 무효 기록은 계좌·금액이 없다. 묶은 적이 없으니 한도·보류 대사에 들어가지 않는다
ALTER TABLE payment_holds
    ALTER COLUMN account_id DROP NOT NULL,
    ALTER COLUMN amount DROP NOT NULL,
    ALTER COLUMN held_at DROP NOT NULL,
    DROP CONSTRAINT ck_payment_holds_status,
    ADD CONSTRAINT ck_payment_holds_status CHECK (status IN ('HELD', 'SETTLED', 'RELEASED', 'VOIDED')),
    ADD CONSTRAINT ck_payment_holds_voided CHECK (
        (status = 'VOIDED') = (account_id IS NULL)
        AND (status = 'VOIDED') = (amount IS NULL)
        AND (status = 'VOIDED') = (held_at IS NULL));
