# pocket-bank (hyunsu)

Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로젝트다.
사용자는 프론트엔드 개발자이고 백엔드를 배우는 중이다.

## 기술 결정 (확정)

- Java 25 (LTS), Spring Boot는 start.spring.io 기본 안정판 (SNAPSHOT · M 버전 금지)
- 빌드: **Gradle Kotlin DSL** (`./gradlew`, `build.gradle.kts`). `pom.xml`을 만들지 않는다
- DB: **PostgreSQL**, 로컬은 docker compose + `spring-boot-docker-compose`, 테스트는 Testcontainers + `@ServiceConnection`
- H2 사용 금지 (락 동작이 다르다)
- 스키마는 Flyway로만 바꾼다. `ddl-auto`는 `validate`
- `open-in-view: false`, 시간은 UTC로 저장 (Hibernate `jdbc.time_zone`, JVM `user.timezone`, DB 컨테이너 모두)
- 비밀값은 커밋하지 않는 `.env`에 둔다. 커밋하는 건 `.env.example`

## 무조건 지키는 규칙 (MUST)

1. **Java/Spring 코드를 쓰거나 리뷰하기 전에 아래 스킬을 먼저 읽는다.** 읽지 않고 코드를 쓰지 않는다.
   - `java-spring-rules` (`~/.claude/skills/java-spring-rules`, 전역): Java 언어 · Spring/JPA · 돈(락 · 멱등성 · 원장 · 외부 호출) · 에러 처리/Sentry 규칙과 돈 코드 리뷰 체크리스트. `SKILL.md`의 목록에서 작업 영역의 `rules/*.md`만 읽는다. 없으면 없다고 말하고 진행 여부를 묻는다
   - `.claude/skills/spring-boot`: Spring Boot 4.x 일반 규칙 (sivalabs, MIT). 작업하는 영역의 reference만 읽는다
   - 코드 리뷰는 `.claude/skills/java-code-review`를 따른다
2. **규칙이 충돌하면 `java-spring-rules`가 이긴다.** 예: spring-boot 스킬은 `@Version` 낙관적 락을 기본으로 권하지만, 잔액 변경은 은행 규칙의 락 규칙을 따른다
3. **레슨이 끝나면 커밋하고 `origin hyunsu` 브랜치로 푸시한다** (사용자가 미리 승인함). 조건과 순서:
   - `./gradlew check` 종료 코드가 0일 때만. 실패하면 커밋·푸시하지 않고 실패 출력을 보여 준다
   - `docs/changes/NN-주제.md` 작성 → `./gradlew check` → 커밋 → `git push origin hyunsu` → 멈춤
   - `.env`가 스테이징되지 않았는지 확인한다
   - `main` 브랜치에는 푸시하지 않는다. 강제 푸시(`--force`)를 하지 않는다
   - 레슨 밖의 변경은 사용자가 "커밋"이라고 할 때만 커밋하고 푸시한다
4. 레슨마다 멈춘다. 다음 레슨으로 혼자 넘어가지 않는다
5. 외부 전송 · 되돌리기 어려운 작업은 사용자 승인 전에 하지 않는다 (규칙 3의 레슨 푸시는 승인됨)
6. **작업(레슨·변경)이 끝날 때마다 `docs/changes/NN-주제.md`에 정리한다.** 번호는 ROADMAP 레슨 번호를 따른다. 들어갈 내용:
   - 한눈에 보기 표 (변경 · 이유 한 줄)
   - 파일별 변경: 바뀐 코드(핵심 부분), 변경한 이유, 안 하면 무엇이 잘못되나
   - 검증 결과 (`./gradlew check` 종료 코드, 테스트 실패 → 통과 과정)
   - 면접 예상 질문과 모범 답안
   - 형식은 `docs/changes/00-setup.md`를 따른다
   - Initializr·프레임워크 기본 생성물·기본값은 정리하지 않는다. 직접 바꾸거나 추가한 것만 쓴다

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
