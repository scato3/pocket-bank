# 00. 프로젝트 뼈대

> 이 문서는 작성 당시(Maven) 기준 기록이다. 이후 바뀐 것:
> - 빌드 도구는 `00-1-gradle.md`에서 Gradle(Kotlin DSL)로 바꿨다. 지금 명령은 `./mvnw verify` → `./gradlew check`, `./mvnw spring-boot:run` → `./gradlew bootRun`
> - ROADMAP은 이후 확장됐다(`02-roadmap-expansion.md`). 아래 "레슨 22개"는 당시 숫자다
> - 브랜치 `hyunsu/setup`은 이후 `hyunsu`로 이름을 바꿨다

- 커밋: `8619349` (작성 당시 브랜치 `hyunsu/setup`, 지금은 `hyunsu`)
- 검증: `./mvnw verify` 종료 코드 0. 테스트 1개 통과, 커버리지 기준 충족, 포맷 검사 통과
- 로컬 실행 확인: `./mvnw spring-boot:run`을 실행하면 compose로 PostgreSQL 18.7이 뜨고, `GET /api/health`가 `{"status":"UP","checkedAt":"2026-11-17T01:21:59Z"}`를 응답

---

## 1. 한눈에 보기

| 영역 | 변경 | 이유 (한 줄) |
|---|---|---|
| 빌드 | Maven + Spring Boot 4.1.2 + Java 25 | Initializr 기본 안정판, LTS |
| DB | PostgreSQL. 로컬은 docker compose, 테스트는 Testcontainers | 락·트랜잭션 동작을 처음부터 실제 DB에서 확인 |
| 스키마 | Flyway + `ddl-auto: validate` | 테이블 변경을 파일로 기록하고, Hibernate가 몰래 바꾸지 못하게 |
| 커넥션 | OSIV 끄기, auto-commit 끄기 | 커넥션을 오래 붙잡지 않게 |
| 시간 | JVM·Hibernate·DB 모두 UTC | 서버 위치와 상관없이 같은 시각으로 저장 |
| 비밀값 | `.env`(커밋 안 함) + `.env.example` | 비밀번호가 git 기록에 남지 않게 |
| 품질 | spotless(포맷), jacoco(커버리지 80%) | `verify`에서 자동으로 걸러내기 |
| API | `GET /api/health` + 통합 테스트 | 앱·DB·Flyway가 모두 뜨는지 한 번에 확인 |
| 작업 규칙 | `CLAUDE.md`, `ROADMAP.md`, `.claude/skills/` | 매 작업이 같은 규칙을 따르게 |

---

## 2. 파일별 변경

### 2-1. `pom.xml` — 의존성과 빌드 플러그인

> parent와 의존성 목록은 Initializr 기본 생성물이라 생략했어요. 아래는 직접 추가한 부분만이에요.

```xml
<!-- 실제 포트로 API를 호출하는 테스트 클라이언트 -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-resttestclient</artifactId>
    <scope>test</scope>
</dependency>
```

```xml
<plugin>
    <artifactId>maven-surefire-plugin</artifactId>
    <configuration>
        <!-- @{argLine}: JaCoCo 에이전트 설정을 지우지 않고 뒤에 UTC를 덧붙인다 -->
        <argLine>@{argLine} -Duser.timezone=UTC</argLine>
    </configuration>
</plugin>
```

```xml
<plugin>
    <artifactId>jacoco-maven-plugin</artifactId>
    <configuration>
        <excludes>
            <!-- main() 진입점은 @SpringBootTest가 거치지 않아서 측정할 수 없음 -->
            <exclude>com/pocketbank/PocketBankApplication.class</exclude>
        </excludes>
    </configuration>
    <!-- prepare-agent → report → check(라인 커버리지 80%) -->
</plugin>
```

```xml
<plugin>
    <!-- 포맷이 어긋나면 compile 단계에서 실패. 고치려면 ./mvnw spotless:apply -->
    <artifactId>spotless-maven-plugin</artifactId>
    <!-- palantirJavaFormat, importOrder, removeUnusedImports -->
</plugin>
```

**왜 이렇게 했나**
- `@{argLine}`: JaCoCo는 `argLine` 속성에 에이전트 옵션을 넣어요. 그냥 `<argLine>-Duser.timezone=UTC</argLine>`로 쓰면 그 값을 덮어써서 **커버리지가 0%** 로 나와요.
- `main()` 제외: 처음 verify에서 커버리지가 57%라 실패했어요. 테스트는 `main()`을 실행하지 않고 앱을 띄우기 때문이에요. `main()`에는 로직이 없어서 측정 대상에서 뺐어요.

### 2-2. `application.yml` — 핵심 설정

```yaml
spring:
  datasource:
    hikari:
      auto-commit: false            # 커넥션을 auto-commit 꺼진 상태로 준다
  jpa:
    open-in-view: false             # 요청이 끝날 때까지 커넥션을 붙잡지 않는다
    hibernate:
      ddl-auto: validate            # 테이블은 Flyway만 만들고 Hibernate는 검사만
    properties:
      hibernate:
        jdbc:
          time_zone: UTC            # 시각을 UTC로 저장·조회
        connection:
          provider_disables_autocommit: true   # auto-commit:false와 짝
  flyway:
    locations: classpath:db/migration
  mvc:
    problemdetails:
      enabled: true                 # 에러 응답을 RFC 9457 형식으로 통일
```

**왜 이렇게 했나**

| 설정 | 안 하면 무엇이 잘못되나 |
|---|---|
| `open-in-view: false` | HTTP 요청이 끝날 때까지 DB 커넥션을 쥐고 있어요. 외부 API를 기다리는 동안에도 쥐고 있어서, 트래픽이 몰리면 커넥션 풀이 바닥나요 |
| `ddl-auto: validate` | `update`로 두면 운영 DB 스키마가 기록 없이 바뀌어요. 컬럼 삭제나 이름 변경은 반영되지도 않아요 |
| `time_zone: UTC` | JVM 시간대에 따라 저장되는 값이 9시간씩 달라질 수 있어요 |
| `auto-commit: false` + `provider_disables_autocommit` | Hibernate가 트랜잭션을 시작할 때마다 `setAutoCommit(false)`를 호출하느라 커넥션을 일찍 잡아요 |

### 2-3. `compose.yaml` — 로컬 DB

```yaml
services:
  postgres:
    image: 'postgres:18-alpine'      # latest 대신 버전 고정
    environment:
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:?cp .env.example .env 를 먼저 실행하세요}
      TZ: UTC
      PGTZ: UTC
    ports:
      - '5432'                       # 호스트 포트를 고정하지 않음 (임의 포트)
```

**바꾼 것 (Initializr 원본 대비)**
- 이미지: `postgres:latest` → `postgres:18-alpine`. `latest`를 쓰면 어느 날 메이저 버전이 바뀌어서 기존 데이터 폴더와 맞지 않을 수 있어요.
- 비밀번호: 원본은 `secret`이 파일에 그대로 적혀 있었어요. 이제 `.env`에서 읽어요. `.env`가 없으면 안내 문구와 함께 기동이 실패해요.
- 앱은 `spring-boot-docker-compose`가 컨테이너에서 접속 정보를 읽어 자동으로 연결해요. 그래서 `application.yml`에 비밀번호가 없어요.

### 2-4. `.env.example`, `.gitignore`

```
POSTGRES_DB=pocketbank
POSTGRES_USER=pocketbank
POSTGRES_PASSWORD=change-me-local-only
```

`.gitignore`에 `.env`를 추가했어요. 처음 쓸 때는 `cp .env.example .env`를 실행해요.

### 2-5. `PocketBankApplication.java` — JVM 시간대

```java
public static void main(String[] args) {
    TimeZone.setDefault(TimeZone.getTimeZone("UTC")); // 서버 OS 시간대를 따라가지 않게
    SpringApplication.run(PocketBankApplication.class, args);
}
```

UTC를 고정하는 곳은 모두 네 군데예요: 여기(`main`), 테스트 JVM(`surefire argLine`), `spring-boot:run`(`jvmArguments`), DB 컨테이너(`TZ`).

### 2-6. `HealthController.java` — 첫 API

```java
@RestController
class HealthController {                       // public 아님: 밖에서 쓸 일이 없으면 감춘다

    @GetMapping("/api/health")
    HealthResponse health() {
        return new HealthResponse("UP", Instant.now());   // Instant → "...Z" (UTC 표시)
    }

    record HealthResponse(String status, Instant checkedAt) {}   // 응답 전용 DTO
}
```

- `Instant`를 쓴 이유: `LocalDateTime`은 오프셋 없이 `"2026-11-17T10:00:00"`으로 나가서, 클라이언트가 이 시각이 KST인지 UTC인지 알 수 없어요.
- 패키지는 `health/api`예요. 기술 계층(controller/service)이 아니라 기능(모듈)으로 나누는 스킬 규칙을 따랐어요.

### 2-7. 테스트

```java
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {
    @Bean
    @ServiceConnection   // 컨테이너의 임의 포트와 계정을 DataSource에 자동 연결
    PostgreSQLContainer postgresContainer() {
        return new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));
    }
}
```

```java
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
class HealthControllerTest {
    @Autowired RestTestClient restTestClient;

    @Test
    void 헬스_체크는_200과_UP을_UTC_시각과_함께_돌려준다() {
        restTestClient.get().uri("/api/health").exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.status").isEqualTo("UP")
                .jsonPath("$.checkedAt").value(String.class, t -> assertThat(t).endsWith("Z"));
    }
}
```

이 테스트가 통과하려면 앱 전체가 떠야 해요. 그래서 DB 연결, Flyway, `ddl-auto: validate` 중 하나라도 깨지면 여기서 실패해요.

### 2-8. 작업 규칙 파일

| 파일 | 내용 |
|---|---|
| `CLAUDE.md` | 기술 결정, 반드시 지킬 규칙(코드를 쓰기 전에 스킬 읽기, 커밋 조건), 답하는 방식 |
| `ROADMAP.md` | 레슨 22개와 레슨마다 재현할 문제·통과 기준 |
| `.claude/skills/spring-boot` | Spring Boot 4.x 일반 규칙 (sivalabs, MIT, 커밋 `94f8d9f`) |
| `.claude/skills/java-code-review` | 리뷰 절차 |

---

## 3. 면접 예상 질문

### 설정·JPA

**Q1. OSIV(Open Session In View)가 무엇이고, 왜 끄나요?**
> HTTP 요청이 시작될 때부터 응답이 끝날 때까지 영속성 컨텍스트와 DB 커넥션을 열어 두는 기능이에요. 켜 두면 컨트롤러나 뷰에서도 지연 로딩이 되어 편하지만, 그동안 커넥션을 계속 쥐고 있어요. 외부 API 호출이나 느린 응답 직렬화 중에도 커넥션을 놓지 않아서, 동시 요청이 몰리면 커넥션 풀이 고갈돼요. 끄면 트랜잭션이 끝날 때 커넥션을 반납해요. 대신 필요한 데이터는 서비스 계층에서 DTO로 다 꺼내 둬야 해요.

**Q2. `ddl-auto`의 옵션별 차이와 운영에서 쓰는 값은?**
> `create`/`create-drop`은 테이블을 지우고 다시 만들고, `update`는 차이만 반영해요(컬럼 삭제는 안 함), `validate`는 검사만, `none`은 아무것도 안 해요. 운영에서는 `validate`나 `none`을 쓰고, 스키마 변경은 Flyway나 Liquibase 같은 마이그레이션 도구로 버전 관리해요. `update`는 변경 이력이 남지 않고, 롤백할 수 없고, 의도하지 않은 변경이 생길 수 있어요.

**Q3. Flyway는 어떻게 동작하나요? 이미 적용된 마이그레이션 파일을 고치면 어떻게 되나요?**
> `flyway_schema_history` 테이블에 적용한 버전과 체크섬을 기록해요. 앱이 시작될 때 아직 적용하지 않은 `V{n}__*.sql`을 순서대로 실행해요. 이미 적용된 파일을 고치면 체크섬이 달라져서 validate 단계에서 실패해요. 그래서 수정하지 말고 새 버전 파일을 추가해야 해요.

**Q4. 서버 시간대를 UTC로 통일하는 이유는?**
> 서버가 여러 지역에 있거나 서머타임이 있는 지역에 있으면 같은 순간이 다른 값으로 저장돼요. UTC로 저장하고 보여 줄 때만 사용자 시간대로 바꾸면 비교와 정렬이 정확해요. 그리고 API에는 `Instant`나 `OffsetDateTime`처럼 오프셋이 있는 형식으로 내보내요.

**Q5. `LocalDateTime`, `Instant`, `OffsetDateTime`의 차이는?**
> `LocalDateTime`은 시간대 정보가 없는 "벽시계 시각"이에요. `Instant`는 UTC 기준 타임라인 위의 한 점이에요. `OffsetDateTime`은 시각에 `+09:00` 같은 오프셋을 함께 가져요. 저장과 전송에는 `Instant`나 `OffsetDateTime`을 써야 의미가 모호하지 않아요.

### 커넥션·트랜잭션

**Q6. HikariCP의 `auto-commit=false`는 왜 설정하나요?**
> Spring 트랜잭션은 시작할 때 커넥션의 auto-commit을 끄고, 끝날 때 원래대로 돌려 놓아요. 풀에서 처음부터 꺼진 커넥션을 받고 Hibernate에 `provider_disables_autocommit=true`를 알려 주면, 이 확인과 변경 과정을 건너뛰어요. 그 결과 커넥션을 실제 SQL이 필요한 시점까지 늦게 잡을 수 있어요.

### 테스트

**Q7. 왜 H2 대신 Testcontainers를 쓰나요?**
> H2는 PostgreSQL 호환 모드가 있어도 락, 격리 수준, SQL 문법, 함수 동작이 달라요. 특히 `SELECT ... FOR UPDATE`나 데드락 같은 동시성 동작은 H2에서 재현되지 않아요. 테스트가 통과해도 운영에서 실패할 수 있어요. Testcontainers는 운영과 같은 DB를 도커로 띄워서 그 차이를 없애요.

**Q8. `@ServiceConnection`은 무엇을 해 주나요? `@DynamicPropertySource`와 차이는?**
> `@ServiceConnection`은 컨테이너의 접속 정보(임의 포트, 계정)를 읽어서 `JdbcConnectionDetails` 같은 빈을 자동으로 만들어 줘요. 그래서 접속 설정을 손으로 적지 않아도 돼요. `@DynamicPropertySource`는 Spring Boot가 이 연결을 지원하지 않는 컨테이너일 때, 프로퍼티를 직접 등록하는 방법이에요.

**Q9. `@SpringBootTest`와 `@WebMvcTest`, `@DataJpaTest`는 언제 쓰나요?**
> `@SpringBootTest`는 앱 전체 컨텍스트를 띄워서 느리지만 실제와 가까워요. 연결 확인용 스모크 테스트나 E2E 테스트에 써요. `@WebMvcTest`는 웹 계층만, `@DataJpaTest`는 JPA 계층만 띄우는 슬라이스 테스트라 빨라요. 많은 테스트는 슬라이스로 쓰고, 전체 테스트는 몇 개만 둬요.

**Q10. 테스트 커버리지 기준(80%)은 어떤 의미가 있고, 한계는?**
> 테스트가 실행하지 않은 코드를 찾아 줘요. 하지만 실행했다고 해서 검증했다는 뜻은 아니에요. assert 없이 호출만 해도 커버리지는 올라가요. 그래서 커버리지는 최소 기준으로만 보고, 중요한 비즈니스 규칙(잔액, 동시성)은 따로 시나리오 테스트로 검증해요.

### 빌드·운영

**Q11. Maven 라이프사이클에서 `test`와 `verify`의 차이는?**
> `verify`는 `test` 이후 단계예요. `package`(jar 생성)와 통합 테스트, 그리고 `verify` 단계에 붙은 검사(여기서는 jacoco 커버리지 체크)까지 실행해요. 그래서 커밋 기준을 `verify`로 잡았어요.

**Q12. 비밀값은 어떻게 관리하나요?**
> 코드와 git에는 넣지 않아요. 로컬은 커밋하지 않는 `.env`, 운영은 환경 변수나 Vault, AWS Secrets Manager 같은 비밀 저장소를 써요. 레포에는 형식만 보여 주는 `.env.example`을 둬요. 한 번이라도 커밋된 비밀값은 git 기록에 남기 때문에 즉시 교체해야 해요.

**Q13. 엔티티를 API 응답으로 그대로 내보내면 안 되는 이유는?**
> 내부 필드(비밀번호 해시, 내부 상태)가 노출될 수 있어요. 지연 로딩 프록시 때문에 직렬화 오류나 N+1이 생길 수 있어요. DB 구조가 바뀌면 API 응답도 같이 바뀌어요. 그래서 응답 전용 DTO(`record`)를 둬요.
