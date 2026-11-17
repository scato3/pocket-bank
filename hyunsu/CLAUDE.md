# pocket-bank (hyunsu)

Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로젝트다.
사용자는 프론트엔드 개발자이고 백엔드를 배우는 중이다.

## 기술 결정 (확정)

- Java 25 (LTS), Spring Boot는 start.spring.io 기본 안정판 (SNAPSHOT · M 버전 금지)
- 빌드: **Maven** (`./mvnw`)
- DB: **PostgreSQL**, 로컬은 docker compose + `spring-boot-docker-compose`, 테스트는 Testcontainers + `@ServiceConnection`
- H2 사용 금지 (락 동작이 다르다)
- 스키마는 Flyway로만 바꾼다. `ddl-auto`는 `validate`
- `open-in-view: false`, 시간은 UTC로 저장 (Hibernate `jdbc.time_zone`, JVM `user.timezone`, DB 컨테이너 모두)
- 비밀값은 커밋하지 않는 `.env`에 둔다. 커밋하는 건 `.env.example`

## 무조건 지키는 규칙 (MUST)

1. **Java/Spring 코드를 쓰거나 리뷰하기 전에 아래 스킬을 먼저 읽는다.** 읽지 않고 코드를 쓰지 않는다.
   - `java-spring-rules`: 은행 도메인 규칙 (트랜잭션 · 락 · 돈 · 멱등성). 사용자가 `~/.claude/skills/java-spring-rules`에 넣는다. 없으면 없다고 말하고 진행 여부를 묻는다
   - `.claude/skills/spring-boot`: Spring Boot 4.x 일반 규칙 (sivalabs, MIT). 작업하는 영역의 reference만 읽는다
   - 코드 리뷰는 `.claude/skills/java-code-review`를 따른다
2. **규칙이 충돌하면 `java-spring-rules`가 이긴다.** 예: spring-boot 스킬은 `@Version` 낙관적 락을 기본으로 권하지만, 잔액 변경은 은행 규칙의 락 규칙을 따른다
3. 커밋은 사용자가 "커밋"이라고 말할 때만 한다. 그리고 `./mvnw verify` 종료 코드가 0일 때만 한다
4. 레슨마다 멈춘다. 다음 레슨으로 혼자 넘어가지 않는다
5. 외부 전송 · 푸시 · 되돌리기 어려운 작업은 사용자 승인 전에 하지 않는다

## 답하는 방식

- 한국어로 답한다
- 설명 순서: 실제 거래 예시 → 기능이 없을 때 장애 흐름 → 있을 때 비교 → 핵심 메서드 2~3개 → 파일 목록. 한 번에 다 쏟지 않는다
- 가정 상황을 늘어놓지 않는다. 코드 근거를 먼저 보이고, 확인 안 한 건 "확인 안 함"이라고 쓴다
- 레슨 코드는 줄마다 주석을 단다: 무엇을 하는지 · 왜 하는지 · 안 하면 무엇이 잘못되는지
- 사용자가 골라야 할 것이 있으면 번호 선택지(AskUserQuestion)로 묻는다. 권장안을 첫 번째에 둔다

## 레슨 원칙

- 레슨 하나 = 개념 하나
- 문제를 먼저 테스트로 재현하고(실패 확인), 그다음에 고친다(통과 확인)
- 레슨 목록은 `ROADMAP.md`
