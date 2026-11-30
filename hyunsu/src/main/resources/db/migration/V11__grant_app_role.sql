-- 앱 전용 계정(pocketbank_app) 권한. 레슨 8a 사용자 결정: 원장 append-only 를 트리거(V10)와 계정 권한 둘 다로 지킨다
-- 계정 자체는 DB 초기화 스크립트(docker/postgres/initdb/01-create-app-role.sh)가 비밀번호와 함께 만든다. 비밀번호를 마이그레이션에
-- 넣지 않으려고 나눴다. 계정이 없는 DB(초기화 스크립트가 돌지 않은 기존 볼륨 등)에서도 이 마이그레이션이 실패하지 않게
-- 로그인할 수 없는 계정으로 먼저 만들어 둔다(로그인·비밀번호 주는 법: docs/changes/08a-reversal-2.md)
-- 운영에서는 계정을 인프라가 만들고 이 DO 블록은 건너뛴다(Flyway 계정에 CREATEROLE 이 없어도 계정이 이미 있으면 통과한다)
-- 함정: 새 테이블·시퀀스를 만드는 마이그레이션은 이 계정 권한도 함께 줘야 한다. 빠뜨리면 앱이 "permission denied"로 실패한다
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'pocketbank_app') THEN
        CREATE ROLE pocketbank_app NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
    END IF;
END;
$$;

GRANT USAGE ON SCHEMA public TO pocketbank_app;

-- 계좌: 개설과 잔액·상태 변경. DELETE 는 없다(해지도 상태 변경이다)
-- UPDATE 는 Hibernate 가 실제로 쓰는 컬럼만 준다. 계좌번호·개설 시각은 updatable = false 라 UPDATE 에 들어가지 않는다
-- 잠금 조회(SELECT … FOR NO KEY UPDATE)는 이 컬럼 UPDATE 권한으로 된다(확인: AppDbRolePrivilegeTest)
GRANT SELECT, INSERT ON accounts TO pocketbank_app;
GRANT UPDATE (owner_name, balance, status) ON accounts TO pocketbank_app;
GRANT USAGE ON SEQUENCE account_number_seq TO pocketbank_app;

-- 원장: 추가만. 전표는 취소 표시(status)만 바꿀 수 있다. 기본 키(IDENTITY)는 INSERT 권한만으로 번호를 받는다(확인: AppDbRolePrivilegeTest)
GRANT SELECT, INSERT ON journal_entries, journal_lines TO pocketbank_app;
GRANT UPDATE (status) ON journal_entries TO pocketbank_app;

-- 계정과목표는 읽기만(대사가 읽는다)
GRANT SELECT ON ledger_accounts TO pocketbank_app;
