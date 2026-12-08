-- 앱 계정이 현재 영업일을 바꾸고(영업일 전환 작업), 거래가 그 행을 공유 잠금(FOR SHARE)으로 읽게 한다
-- 함정: SELECT … FOR SHARE 도 그 테이블의 UPDATE 권한이 있어야 한다. SELECT 권한만으로는 "permission denied" 다
-- 날짜 컬럼만 준다. 행을 지우면 현재 영업일이 없어진다
GRANT UPDATE (business_date) ON business_day TO pocketbank_app;
