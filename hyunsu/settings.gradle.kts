rootProject.name = "pocket-bank"

// 서비스 3개와 공통 라이브러리
include("common-web", "account-service", "interbank-service", "channel-service")
// 세 서비스를 실제 프로세스로 띄워 서비스 사이를 확인한다
include("system-test")
// 로컬 실행용 가짜 상대 은행(타행 송금 규격: docs/changes/14-interbank-recovery.md)
include("fake-bank")
