package com.pocketbank;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

// H2 를 쓰지 않는다: 락·격리 수준 동작이 달라 동시성 버그가 테스트에서 안 보인다
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    // 스키마 테스트가 앱 계정 대신 소유자 계정으로 접속할 때 @JdbcTest(properties = ...) 에 넣는다
    // 트리거·제약이 정말 막는지는 소유자로 본다. 앱 계정으로는 권한(42501)에서 먼저 막혀 트리거까지 가지 않는다
    public static final String CONNECT_AS_OWNER = "pocketbank.test.connect-as-owner=true";

    // static 하나로 공유한다. @Bean 에서 매번 만들면 컨텍스트마다 컨테이너가 떴다(실제로 4개)
    // 공유해서 생긴 제약:
    //   1) @DirtiesContext 금지. 컨텍스트 하나가 닫히면 이 컨테이너도 멈춰, 남은 컨텍스트가 순서에 따라 실패한다
    //   2) 실제로 커밋하는 테스트는 끝날 때 데이터를 직접 지운다. 안 지우면 다음 테스트 클래스에 남는다
    // 앱 전용 DB 계정(docker/postgres/initdb/01-create-app-role.sh 가 만들고 V11 이 권한을 준다). 이름은 비밀이 아니라 고정이다
    public static final String APP_USER = "pocketbank_app";
    // 비밀번호는 저장소에 두지 않고 테스트 JVM 마다 새로 만든다
    private static final String APP_PASSWORD = UUID.randomUUID().toString();

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            // TZ: initdb 때 postgresql.conf 의 timezone 이 된다 (TZ=Asia/Seoul 로 띄우면 'Asia/Seoul' 이 적힌다)
            //     없으면 now()::date 같은 SQL 결과가 이미지 기본값에 달린다
            .withEnv("TZ", "UTC")
            // PGTZ: psql 같은 libpq 클라이언트만 읽는다. JDBC 는 읽지 않고 JVM user.timezone 을 쓴다. compose.yaml 과 맞춘 값
            .withEnv("PGTZ", "UTC")
            // 앱 전용 계정을 로컬(compose)과 같은 스크립트로 만든다
            .withEnv("POSTGRES_APP_PASSWORD", APP_PASSWORD)
            .withCopyFileToContainer(
                    MountableFile.forHostPath("docker/postgres/initdb/01-create-app-role.sh", 0755),
                    "/docker-entrypoint-initdb.d/01-create-app-role.sh");

    public static String appPassword() {
        return APP_PASSWORD;
    }

    // 테스트가 이 컨테이너에 붙었는지 확인할 때 쓴다
    public static String jdbcUrl() {
        return POSTGRES.getJdbcUrl();
    }

    // 앱 계정에 권한이 없는 테스트 정리(원장 삭제, 트리거 끄기)용 소유자(superuser) 접속. 앱 커넥션 풀과 따로 연다
    public static DataSource ownerDataSource() {
        return new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @Bean
    PostgreSQLContainer postgresContainer() {
        return POSTGRES;
    }

    // application.yml 과 같은 모양으로 앱과 Flyway 계정을 나눈다(@ServiceConnection 을 쓰지 않는 이유도 그곳)
    @Bean
    DynamicPropertyRegistrar databaseProperties(PostgreSQLContainer postgres, Environment environment) {
        boolean asOwner = environment.getProperty("pocketbank.test.connect-as-owner", Boolean.class, false);
        return registry -> {
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.username", () -> asOwner ? postgres.getUsername() : APP_USER);
            registry.add("spring.datasource.password", () -> asOwner ? postgres.getPassword() : APP_PASSWORD);
            registry.add("spring.flyway.user", postgres::getUsername);
            registry.add("spring.flyway.password", postgres::getPassword);
        };
    }
}
