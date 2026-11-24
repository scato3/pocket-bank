# 레슨 2 · 검토 반영 (묶음 3-b: 문서·규칙·스킬 정리)

- 계기: 문서 검토 에이전트의 지적 중 3-a(ROADMAP·레슨 2 문서)에서 다루지 않은 나머지와, ROADMAP 확장 검토에서 범위 밖으로 남겨 둔 `application.yml` 주석
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0 (코드 동작 변경 없음, 테스트 30개 통과)
- 상태: 커밋 전 (작업 트리 diff). 테스트 코드 변경 없음

---

## 1. `docs/changes/00-setup.md`

```diff
@@ -1,5 +1,10 @@
 # 00. 프로젝트 뼈대
 
-- 커밋: `8619349` (브랜치 `hyunsu/setup`)
+> 이 문서는 작성 당시(Maven) 기준 기록이다. 이후 바뀐 것:
+> - 빌드 도구는 `00-1-gradle.md`에서 Gradle(Kotlin DSL)로 바꿨다. 지금 명령은 `./mvnw verify` → `./gradlew check`, `./mvnw spring-boot:run` → `./gradlew bootRun`
+> - ROADMAP은 이후 확장됐다(`02-roadmap-expansion.md`). 아래 "레슨 22개"는 당시 숫자다
+> - 브랜치 `hyunsu/setup`은 이후 `hyunsu`로 이름을 바꿨다
+
+- 커밋: `8619349` (작성 당시 브랜치 `hyunsu/setup`, 지금은 `hyunsu`)
 - 검증: `./mvnw verify` 종료 코드 0. 테스트 1개 통과, 커버리지 기준 충족, 포맷 검사 통과
 - 로컬 실행 확인: `./mvnw spring-boot:run`을 실행하면 compose로 PostgreSQL 18.7이 뜨고, `GET /api/health`가 `{"status":"UP","checkedAt":"2026-11-17T01:21:59Z"}`를 응답
```

**왜:** 작성 당시(Maven) 기록이라 지금 상태로 오해할 수 있었다. 내용은 그대로 두고, 맨 위에 이후 바뀐 것(Gradle 전환, ROADMAP 확장, 브랜치 이름)을 안내했다. CLAUDE.md는 이 문서를 형식 기준으로 쓰고 있었는데, 그 기준도 `02-account-open.md`로 옮겼다(아래 CLAUDE.md)

## 2. `docs/changes/00-1-gradle.md`

```diff
@@ -3,4 +3,5 @@
 - 검증: `./gradlew check` 종료 코드 0. 테스트 1개 통과, 라인 커버리지 100%(18줄 중 18줄), spotless 통과
 - 로컬 실행 확인: `./gradlew bootRun`을 실행하면 compose로 PostgreSQL 18.7이 뜨고(임의 포트), `GET /api/health`가 `{"status":"UP",...Z}`를 응답
+- 테스트 실패 → 통과 과정: 해당 없음. 기능이 아니라 빌드 도구를 바꾼 작업이라, 같은 테스트가 Maven 때와 똑같이 통과하는지(회귀 없음)로 확인했다
 
 ---
@@ -10,5 +11,5 @@
 | 변경 | 이유 (한 줄) |
 |---|---|
+| `pom.xml`, `mvnw`, `.mvn/` 삭제 → `build.gradle.kts`, `settings.gradle.kts`, `gradlew`, `gradle/` 추가 | 요즘 Spring 신규 프로젝트의 기본값(Initializr 기본이 Gradle)이고, Kotlin 프로젝트에서 흔히 쓰는 도구 |
 | Maven 플러그인 설정을 Gradle로 옮김 | spotless·jacoco·UTC 설정을 그대로 유지 |
 | 커밋 기준 `./mvnw verify` → `./gradlew check` | Gradle에서 테스트·포맷·커버리지 검사를 한 번에 돌리는 작업 |
```

**왜:** CLAUDE.md 규칙 6은 검증 결과에 "실패 → 통과 과정"을 요구한다. 빌드 도구 전환이라 재현할 실패가 없어서 "해당 없음"과 이유를 적었다. 공유 레포라 특정 조직을 가리키는 표현을 일반적인 표현으로 바꿨다(원래 문구가 담긴 삭제 줄은 이 보고서에서 뺐다)

## 3. `CLAUDE.md`

```diff
@@ -29,11 +29,16 @@ Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로
 4. 레슨마다 멈춘다. 다음 레슨으로 혼자 넘어가지 않는다
 5. 외부 전송 · 푸시 · 되돌리기 어려운 작업은 사용자 승인 전에 하지 않는다
-6. **작업(레슨·변경)이 끝날 때마다 `docs/changes/NN-주제.md`에 정리한다.** 번호는 ROADMAP 레슨 번호를 따른다. 들어갈 내용:
-   - 한눈에 보기 표 (변경 · 이유 한 줄)
-   - 파일별 변경: 바뀐 코드(핵심 부분), 변경한 이유, 안 하면 무엇이 잘못되나
-   - 검증 결과 (`./gradlew check` 종료 코드, 테스트 실패 → 통과 과정)
-   - 면접 예상 질문과 모범 답안
-   - 형식은 `docs/changes/00-setup.md`를 따른다
-   - Initializr·프레임워크 기본 생성물·기본값은 정리하지 않는다. 직접 바꾸거나 추가한 것만 쓴다
+6. **작업이 끝날 때마다 `docs/changes/`에 문서를 남긴다.** 문서는 두 종류다.
+   - **레슨 정리 문서** (`NN-주제.md`, 번호는 ROADMAP 레슨 번호. 예: `02-account-open.md`): 레슨 하나를 정리한다. 레슨이 진행 중이면 이어 쓴다. 형식은 `02-account-open.md`를 따른다(`00-setup.md`는 Maven 시절 기록이라 기준으로 쓰지 않는다)
+     - 한눈에 보기 표 (변경 · 이유 한 줄)
+     - 파일별 변경: 핵심 코드, 변경한 이유, 안 하면 무엇이 잘못되나
+     - 재현 → 수정 기록 (테스트 실패 → 통과)
+     - 면접 예상 질문과 모범 답안
+   - **묶음 보고서** (`NN-주제.md` 또는 `NN-review-fixes-N.md`처럼 레슨 번호로 시작. 묶음 이름은 문서 제목에 쓴다): 묶음(레슨의 한 단계, 검토 반영 등)마다 만든다. 제목은 `레슨 N · 묶음 이름`이고 서론 없이 본론
+     - 파일별 `git diff` 그대로 + 이유. **테스트 코드 diff는 넣지 않고** 테스트 변경은 표로 한 줄씩만 적는다
+     - 검증 결과(`./gradlew check` 종료 코드, 재현 실패 → 통과, 서브 에이전트 검증), 바뀐 파일, 남은 작업
+     - 면접 질문·한눈에 보기 표는 넣지 않는다(레슨 정리 문서에 모은다)
+     - 지운 문구(개인·조직 정보 등)를 diff 삭제 줄로 다시 싣지 않는다
+   - 공통: CLAUDE.md·ROADMAP 같은 작업 규칙·계획 변경도 그 작업의 문서에 기록한다. Initializr·프레임워크 기본 생성물·기본값은 정리하지 않는다. 직접 바꾸거나 추가한 것만 쓴다
 
 ## 답하는 방식
@@ -48,5 +53,5 @@ Java + Spring Boot로 은행 서비스를 처음부터 만드는 학습 프로
 
 - 레슨 하나 = 개념 하나
-- **한 번에 한 묶음만 만든다.** 레슨 안에서도 DB 테이블 → 엔티티 → 저장·로직 → HTTP API처럼 계층(묶음) 하나씩 만들고, 묶음마다 멈춰서 설명하고 확인받는다. 한 번에 만드는 파일은 2~3개를 넘기지 않는다
+- **한 번에 한 묶음만 만든다.** 레슨 안에서도 DB 테이블 → 엔티티 → 저장·로직 → HTTP API처럼 계층(묶음) 하나씩 만들고, 묶음마다 멈춰서 설명하고 확인받는다. 한 번에 만들거나 고치는 코드 파일(운영 코드·테스트·마이그레이션)은 2~3개를 넘기지 않는다. 이 제한은 작업(묶음) 단위이고, 문서·설정 주석 정리는 예외다. 사용자가 확인한 여러 묶음을 한 커밋으로 묶는 건 괜찮다
 - 문제를 먼저 테스트로 재현하고(실패 확인), 그다음에 고친다(통과 확인)
 - 레슨 목록은 `ROADMAP.md`
```

**왜:** 형식 기준 문서를 지금 상태와 맞는 `02-account-open.md`로 바꿨다. 사용자가 정한 묶음 보고서 방식(md 파일, diff + 이유, 테스트 코드 diff 제외)과 "규칙·계획 변경도 보고서에 기록"을 규칙으로 옮겼다. "한 번에 2~3개 파일"이 작업 단위인지 커밋 단위인지, 문서도 포함인지 모호하다는 지적이 있어 "코드 파일 기준, 작업 단위, 문서·설정 주석 정리는 예외"로 적었다. 검증에서 규칙 6이 레슨 정리 문서와 묶음 보고서의 형식을 섞어 쓴다는 지적이 있어 두 종류로 나눴다

## 4. `.claude/skills/spring-boot/references/taskfile.md`

```diff
@@ -38,5 +38,5 @@ version: '3'
 vars:
   GOOS: "{{default OS .GOOS}}"
-  MVNW: '{{if eq .GOOS "windows"}}mvnw.cmd{{else}}./mvnw{{end}}'
+  GRADLEW: '{{if eq .GOOS "windows"}}gradlew.bat{{else}}./gradlew{{end}}'
   SLEEP_CMD: '{{if eq .GOOS "windows"}}timeout{{else}}sleep{{end}}'
   BACKEND_DIR: "."
@@ -53,5 +53,5 @@ tasks:
     desc: Run all the tests and build the application
     cmds:
-      - "{{.MVNW}} clean spotless:apply verify"
+      - "{{.GRADLEW}} clean spotlessApply check"
 
   build_docker_image:
@@ -59,5 +59,5 @@ tasks:
     desc: Build Docker Image using Buildpacks
     cmds:
-      - "{{.MVNW}} clean compile spring-boot:build-image -DskipTests"
+      - "{{.GRADLEW}} clean bootBuildImage"
 
   start:
```

**왜:** 이 프로젝트는 Gradle인데 Taskfile 예시가 `./mvnw`를 쓰고 있었다. 스킬이 Maven 명령을 안내하지 않게 Gradle 명령으로 바꿨다(`spring-boot:build-image` → `bootBuildImage`)

## 5. `.claude/skills/spring-boot/SOURCE.txt`

```diff
@@ -7,2 +7,3 @@ Local modifications (pocket-bank):
 - SKILL.md, spring-boot-docker-compose.md, spring-boot-rest-api-testing.md: Maven snippets changed to Gradle
 - SKILL.md: Gradle translation note for remaining Maven XML snippets
+- references/taskfile.md: Maven wrapper commands changed to Gradle (./gradlew clean spotlessApply check, bootBuildImage)
```

**왜:** MIT 원본 대비 수정 내역에 taskfile.md 변경을 추가했다

## 6. `.gitignore`

```diff
@@ -39,2 +39,5 @@ out/
 ### 로컬 비밀값 (커밋 금지. 형식은 .env.example 참고) ###
 .env
+
+### java-code-review 스킬이 만드는 리뷰 결과 (로컬 확인용, 커밋하지 않음) ###
+/review.md
```

**왜:** java-code-review 스킬은 레포 루트에 `review.md`를 쓴다. 실수로 커밋되지 않게 무시 목록에 넣었다

## 7. `src/main/resources/application.yml`

```diff
@@ -27,5 +27,5 @@ spring:
 
   flyway:
-    # 마이그레이션 파일 위치 (V1__xxx.sql 형식). 레슨 1에서 첫 테이블을 만든다
+    # 마이그레이션 파일 위치 (V1__xxx.sql 형식). 첫 테이블(accounts)은 레슨 2에서 만들었다
     locations: classpath:db/migration
 
```

**왜:** "레슨 1에서 첫 테이블을 만든다"는 계획 당시 문구였고, 실제로는 레슨 2에서 만들었다. 주석만 고쳤다

---

## 바뀐 파일

```
 M .claude/skills/spring-boot/SOURCE.txt
 M .claude/skills/spring-boot/references/taskfile.md
 M .gitignore
 M CLAUDE.md
 M docs/changes/00-1-gradle.md
 M docs/changes/00-setup.md
 M src/main/resources/application.yml
?? docs/changes/02-review-fixes-4.md
```

## 남은 작업

- 검토 반영 묶음은 이것으로 끝. 다음은 레슨 2 ④ 계정계 공개 API (`AccountApi`, `AccountResult`)
