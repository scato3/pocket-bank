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

    // 제약 테스트는 소유자로 접속한다. 앱 계정은 권한(42501)에서 먼저 막혀 제약까지 가지 않는다
    public static final String CONNECT_AS_OWNER = "pocketbank.test.connect-as-owner=true";

    public static final String APP_USER = "pocketbank_app";
    // 비밀번호는 저장소에 두지 않고 테스트 JVM 마다 새로 만든다
    private static final String APP_PASSWORD = UUID.randomUUID().toString();

    // static 하나로 공유한다. 컨텍스트 하나가 닫히면 컨테이너도 멈추므로 @DirtiesContext 금지,
    // 실제로 커밋한 테스트는 데이터를 직접 지운다(안 지우면 다음 테스트 클래스에 남는다)
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            // TZ 는 initdb 때 DB timezone 이 된다. 없으면 now()::date 같은 SQL 결과가 이미지 기본값에 달린다
            .withEnv("TZ", "UTC")
            // PGTZ 는 psql 같은 libpq 만 읽는다. JDBC 는 JVM user.timezone 을 쓴다
            .withEnv("PGTZ", "UTC")
            .withEnv("POSTGRES_APP_PASSWORD", APP_PASSWORD)
            // 로컬 compose 와 같은 초기화 스크립트를 모두 돌린다(대외계 database 도 생긴다. 계정계 테스트는 쓰지 않는다)
            .withEnv("POSTGRES_INTERBANK_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_INTERBANK_APP_PASSWORD", UUID.randomUUID().toString())
            .withCopyFileToContainer(
                    MountableFile.forHostPath(System.getProperty("pocketbank.initdb"), 0755),
                    "/docker-entrypoint-initdb.d");

    public static String appPassword() {
        return APP_PASSWORD;
    }

    public static String jdbcUrl() {
        return POSTGRES.getJdbcUrl();
    }

    // 앱 계정에 권한이 없는 테스트 정리(원장 삭제)용 소유자 접속
    public static DataSource ownerDataSource() {
        return new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @Bean
    PostgreSQLContainer postgresContainer() {
        return POSTGRES;
    }

    // 운영처럼 앱은 권한이 좁은 계정, Flyway 는 소유자로 접속한다. @ServiceConnection 은 둘을 나누지 못한다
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
