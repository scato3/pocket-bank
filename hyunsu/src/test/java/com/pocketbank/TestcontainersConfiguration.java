package com.pocketbank;

import java.util.UUID;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

// H2 를 쓰지 않는다: 락·격리 수준 동작이 달라 동시성 버그가 테스트에서 안 보인다
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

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

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgresContainer() {
        return POSTGRES;
    }
}
