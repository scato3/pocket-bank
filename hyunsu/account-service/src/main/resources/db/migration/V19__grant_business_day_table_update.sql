-- 영업일 전환은 UPDATE 전에 테이블을 EXCLUSIVE 로 잠근다(BusinessCalendar.advanceTo). LOCK TABLE 은 테이블 단위 UPDATE 권한이 있어야 한다
-- id 컬럼 UPDATE 도 함께 열리지만 CHECK (id) 라 TRUE 말고는 바꿀 수 없다
GRANT UPDATE ON business_day TO pocketbank_app;
