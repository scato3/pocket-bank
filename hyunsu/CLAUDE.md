# pocket-bank (hyunsu)

Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로젝트다.
사용자는 프론트엔드 개발자이고 백엔드를 배우는 중이다.

## 기술 결정 (확정)

- Java 25 (LTS), Spring Boot는 start.spring.io 기본 안정판 (SNAPSHOT · M 버전 금지)
- 빌드: **Gradle Kotlin DSL** (`./gradlew`, `build.gradle.kts`). `pom.xml`을 만들지 않는다
- DB: **PostgreSQL**, 로컬은 docker compose + `spring-boot-docker-compose`, 테스트는 Testcontainers + `@ServiceConnection`
- H2 사용 금지 (락 동작이 다르다)
- 스키마는 Flyway로만 바꾼다. `ddl-auto`는 `validate`
- 조회: 단순 조회는 Spring Data 저장소(쿼리 메서드), 조인·동적 조건이 있는 복잡한 조회는 **QueryDSL**(OpenFeign 포크 `io.github.openfeign.querydsl`)로 쓴다. JdbcClient 순수 SQL은 QueryDSL로 표현하기 어려운 경우(엔티티가 없는 테이블, 복잡한 집계)에만 이유를 적고 쓴다. 잠금 조회(`@Lock`)와 DB 함수 호출(`nextval` native `@Query`)은 Spring Data 저장소에 둔다 (레슨 7에서 사용자 결정)
- 이름 규칙: JPA 엔티티 클래스는 `...Entity`로 끝낸다 (`AccountEntity`). 테이블과 연결된 클래스인 게 이름에서 드러나고, API 응답(`...Response`)·결과(`...Result`)와 섞이지 않는다
- SQL 표기: 키워드는 대문자(`CREATE TABLE`, `NOT NULL`), 테이블·컬럼·제약 이름은 소문자 snake_case(`account_number`). 따옴표로 감싼 대문자 이름은 쓰지 않는다
- `open-in-view: false`, 시간은 UTC로 저장 (Hibernate `jdbc.time_zone`, JVM `user.timezone`, DB 컨테이너 모두)
- 비밀값은 커밋하지 않는 `.env`에 둔다. 커밋하는 건 `.env.example`

## 무조건 지키는 규칙 (MUST)

1. **Java/Spring 코드를 쓰거나 리뷰하기 전에 아래 스킬을 먼저 읽는다.** 읽지 않고 코드를 쓰지 않는다.
   - `java-spring-rules` (`~/.claude/skills/java-spring-rules`, 전역): Java 언어 · Spring/JPA · 돈(락 · 멱등성 · 원장 · 외부 호출) · 에러 처리/Sentry 규칙과 돈 코드 리뷰 체크리스트. `SKILL.md`의 목록에서 작업 영역의 `rules/*.md`만 읽는다. 없으면 없다고 말하고 진행 여부를 묻는다
   - `.claude/skills/spring-boot`: Spring Boot 4.x 일반 규칙 (sivalabs, MIT). 작업하는 영역의 reference만 읽는다
   - 코드 리뷰는 `.claude/skills/java-code-review`를 따른다
2. **규칙이 충돌하면 `java-spring-rules`가 이긴다.** 예: spring-boot 스킬은 `@Version` 낙관적 락을 기본으로 권하지만, 잔액 변경은 은행 규칙의 락 규칙을 따른다
3. **커밋 · 푸시를 하지 않는다. 변경은 작업 트리(diff)에 그대로 남긴다.** 사용자가 diff를 직접 보고 확인한 뒤 커밋·푸시한다.
   - 레슨이 끝나면: `docs/changes/NN-주제.md` 작성 → `./gradlew check` → 결과(종료 코드)와 `git status`로 바뀐 파일 목록을 보여 주고 멈춘다
   - `git add`(스테이징)도 하지 않는다
   - 사용자가 "커밋" 또는 "푸시"라고 명시적으로 말할 때만 그 동작을 한다. 그때도 `./gradlew check` 종료 코드 0일 때만, `.env`가 포함되지 않았는지 확인하고, `main`과 강제 푸시(`--force`)는 하지 않는다
4. 레슨마다 멈춘다. 다음 레슨으로 혼자 넘어가지 않는다
5. 외부 전송 · 푸시 · 되돌리기 어려운 작업은 사용자 승인 전에 하지 않는다
6. **작업이 끝날 때마다 `docs/changes/`에 문서를 남긴다.** 문서는 두 종류다.
   - **레슨 정리 문서** (`NN-주제.md`, 번호는 ROADMAP 레슨 번호. 예: `02-account-open.md`): 레슨 하나를 정리한다. 레슨이 진행 중이면 이어 쓴다. 형식은 `02-account-open.md`를 따른다(`00-setup.md`는 Maven 시절 기록이라 기준으로 쓰지 않는다)
     - 한눈에 보기 표 (변경 · 이유 한 줄)
     - 파일별 변경: 핵심 코드, 변경한 이유, 안 하면 무엇이 잘못되나
     - 재현 → 수정 기록 (테스트 실패 → 통과)
     - 면접 예상 질문과 모범 답안
   - **묶음 보고서** (`NN-주제.md` 또는 `NN-review-fixes-N.md`처럼 레슨 번호로 시작. 묶음 이름은 문서 제목에 쓴다): 묶음(레슨의 한 단계, 검토 반영 등)마다 만든다. 제목은 `레슨 N · 묶음 이름`이고 서론 없이 본론
     - 파일별 `git diff` 그대로 + 이유. **테스트 코드 diff는 넣지 않고** 테스트 변경은 표로 한 줄씩만 적는다
     - 검증 결과(`./gradlew check` 종료 코드, 재현 실패 → 통과, 서브 에이전트 검증), 바뀐 파일, 남은 작업
     - 면접 질문·한눈에 보기 표는 넣지 않는다(레슨 정리 문서에 모은다)
     - 지운 문구(개인·조직 정보 등)를 diff 삭제 줄로 다시 싣지 않는다
   - 공통: CLAUDE.md·ROADMAP 같은 작업 규칙·계획 변경도 그 작업의 문서에 기록한다. Initializr·프레임워크 기본 생성물·기본값은 정리하지 않는다. 직접 바꾸거나 추가한 것만 쓴다

## 답하는 방식

- 한국어로 답한다
- 설명 순서: 실제 거래 예시 → 기능이 없을 때 장애 흐름 → 있을 때 비교 → 핵심 메서드 2~3개 → 파일 목록. 한 번에 다 쏟지 않는다
- 가정 상황을 늘어놓지 않는다. 코드 근거를 먼저 보이고, 확인 안 한 건 "확인 안 함"이라고 쓴다
- 코드 주석은 **코드만 봐서는 알 수 없는 것**만 단다: 왜 이렇게 했는지, 안 하면 무엇이 깨지는지(함정), 은행 업무 규칙, 직접 확인한 사실(예: "TIMESTAMPTZ는 마이크로초까지만 저장한다")
  - 코드를 말로 다시 적은 주석(`// 저장소`, `// 기본 키`)은 쓰지 않는다
  - 같은 설명을 여러 파일에 반복하지 않는다. 한 곳(규칙이 사는 곳)에만 둔다
  - 개념 설명(record란, @Transactional이란 등)은 코드 대신 레슨 정리 문서에 쓴다
  - 이미 적용된 마이그레이션(V1, V2 …)은 주석도 고치지 않는다. Flyway 체크섬이 바뀌어 기존 DB에서 앱이 시작되지 않는다
- 사용자가 골라야 할 것이 있으면 번호 선택지(AskUserQuestion)로 묻는다. 권장안을 첫 번째에 둔다

## 레슨 원칙

- 레슨 하나 = 개념 하나
- **한 번에 한 묶음만 만든다.** 레슨 안에서도 DB 테이블 → 엔티티 → 저장·로직 → HTTP API처럼 계층(묶음) 하나씩 만들고, 묶음마다 멈춰서 설명하고 확인받는다. 한 번에 만들거나 고치는 코드 파일(운영 코드·테스트·마이그레이션)은 2~3개를 넘기지 않는다. 이 제한은 작업(묶음) 단위이고, 문서·설정과 주석만 고치는 정리(동작 변화 없음)는 예외다. 사용자가 확인한 여러 묶음을 한 커밋으로 묶는 건 괜찮다
- 문제를 먼저 테스트로 재현하고(실패 확인), 그다음에 고친다(통과 확인)
- 레슨 목록은 `ROADMAP.md`
