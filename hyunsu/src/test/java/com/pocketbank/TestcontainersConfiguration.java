package com.pocketbank;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

// 테스트용 PostgreSQL 을 도커로 띄운다. H2 를 쓰지 않는 이유: 락·격리 수준 동작이 실제 DB 와 달라서
// 동시성 버그가 테스트에서 안 보인다
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    // 컨테이너를 static 필드 하나로 둔다: 테스트 전체(JVM 하나)에서 컨테이너가 딱 하나만 만들어진다
    // 안 하면: 테스트 클래스마다 설정 조합이 다르면 스프링이 컨텍스트를 따로 만들고, 그때마다 @Bean 이 새 컨테이너를 띄운다
    //         (이 프로젝트에서 실제로 4개가 떴다. 느리고, 테스트가 끝날 때까지 4개가 모두 메모리를 차지한다)
    // 공유해서 생긴 제약 두 가지:
    //   1) 테스트에 @DirtiesContext 를 쓰지 않는다. 컨텍스트 하나가 닫히면 스프링이 이 컨테이너를 멈추고(close),
    //      아직 살아 있는 다른 컨텍스트들은 멈춘 DB 를 가리키게 되어 테스트 순서에 따라 실패한다
    //   2) 데이터를 실제로 커밋하는 테스트는 끝날 때 직접 지운다. 안 지우면 다음 테스트 클래스에 데이터가 남는다
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            // TZ: DB 를 처음 만들 때(initdb) 이 값이 서버 설정 파일(postgresql.conf)의 timezone 으로 들어간다
            //     (확인: TZ=Asia/Seoul 로 띄우면 설정 파일에 timezone = 'Asia/Seoul' 이 적힌다)
            //     안 하면: 서버 기본 시간대가 이미지 기본값에 달려서, DB 시간대에 기대는 SQL(now()::date 등) 결과가 바뀔 수 있다
            .withEnv("TZ", "UTC")
            // PGTZ: psql 같은 libpq 클라이언트의 세션 시간대. 앱(JDBC)은 읽지 않고 JVM 시간대(-Duser.timezone=UTC)를 쓴다
            //       컨테이너 안에서 psql 로 확인할 때도 UTC 로 보이게 compose.yaml 과 맞춰 둔다
            .withEnv("PGTZ", "UTC");

    @Bean
    @ServiceConnection // 컨테이너의 임의 포트·계정을 읽어 DataSource 에 자동 연결. 접속 설정을 손으로 적지 않는다
    PostgreSQLContainer postgresContainer() {
        // 컨텍스트가 몇 개든 같은 컨테이너를 돌려준다. 이미 떠 있으면 스프링이 다시 시작하지 않는다
        // compose.yaml 과 같은 이미지: 로컬 실행과 테스트가 같은 DB 버전에서 돈다
        return POSTGRES;
    }
}
