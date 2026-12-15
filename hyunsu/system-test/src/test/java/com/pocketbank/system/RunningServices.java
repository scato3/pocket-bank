package com.pocketbank.system;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.jayway.jsonpath.JsonPath;
import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

// PostgreSQL(서비스별 database)·Kafka·가짜 상대 은행(WireMock)·서비스 jar 를 띄운다. 테스트 클래스 하나가 한 벌을 쓴다
// 요청 스레드는 채널계·대외계 모두 4개로 줄여 운영 200개일 때의 고갈을 빠르게 보인다
// 채널계 동시 호출 상한도 운영(application.yml)과 비슷한 비율로 줄인다
// 함정: 서비스 작업 폴더를 임시 폴더로 둔다. 저장소 루트에서 띄우면 개발자의 .env 를 읽는다
final class RunningServices implements AutoCloseable {

    static final int REQUEST_THREADS = 4;
    static final int ACCOUNT_CONCURRENT_CALLS = 2;
    static final int INTERBANK_CONCURRENT_CALLS = 1;

    private static final String OWNER_PASSWORD = UUID.randomUUID().toString();
    private static final String APP_PASSWORD = UUID.randomUUID().toString();
    private static final String INTERBANK_OWNER_PASSWORD = UUID.randomUUID().toString();
    private static final String INTERBANK_APP_PASSWORD = UUID.randomUUID().toString();
    private static final String NOTIFICATION_OWNER_PASSWORD = UUID.randomUUID().toString();
    private static final String NOTIFICATION_APP_PASSWORD = UUID.randomUUID().toString();
    private static final String CHANNEL_OWNER_PASSWORD = UUID.randomUUID().toString();
    private static final String CHANNEL_APP_PASSWORD = UUID.randomUUID().toString();

    final WireMockServer bank =
            new WireMockServer(WireMockConfiguration.options().dynamicPort());
    final int accountPort = freePort();
    final int interbankPort = freePort();
    final int channelPort = freePort();
    final int notificationPort = freePort();

    private final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            .withEnv("TZ", "UTC")
            .withEnv("POSTGRES_APP_PASSWORD", APP_PASSWORD)
            .withEnv("POSTGRES_INTERBANK_PASSWORD", INTERBANK_OWNER_PASSWORD)
            .withEnv("POSTGRES_INTERBANK_APP_PASSWORD", INTERBANK_APP_PASSWORD)
            .withEnv("POSTGRES_NOTIFICATION_PASSWORD", NOTIFICATION_OWNER_PASSWORD)
            .withEnv("POSTGRES_NOTIFICATION_APP_PASSWORD", NOTIFICATION_APP_PASSWORD)
            .withEnv("POSTGRES_CHANNEL_PASSWORD", CHANNEL_OWNER_PASSWORD)
            .withEnv("POSTGRES_CHANNEL_APP_PASSWORD", CHANNEL_APP_PASSWORD)
            .withPassword(OWNER_PASSWORD)
            .withCopyFileToContainer(
                    MountableFile.forHostPath(System.getProperty("pocketbank.initdb"), 0755),
                    "/docker-entrypoint-initdb.d");
    private final KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.0"));
    private final List<Process> processes = new ArrayList<>();
    private final HttpClient client = HttpClient.newHttpClient();
    private String accessToken;

    RunningServices start() throws Exception {
        postgres.start();
        kafka.start();
        bank.start();
        Map<String, String> common = new HashMap<>();
        common.put("SENTRY_DSN", "");
        common.put("POSTGRES_PORT", String.valueOf(postgres.getFirstMappedPort()));
        common.put("POCKETBANK_ACCOUNT_SERVICE_URL", "http://localhost:" + accountPort);
        common.put("POCKETBANK_INTERBANK_SERVICE_URL", "http://localhost:" + interbankPort);
        common.put("POCKETBANK_NOTIFICATION_SERVICE_URL", "http://localhost:" + notificationPort);
        common.put("KAFKA_BOOTSTRAP_SERVERS", kafka.getBootstrapServers());

        Map<String, String> account = new HashMap<>(common);
        account.put("ACCOUNT_SERVICE_PORT", String.valueOf(accountPort));
        account.put("POSTGRES_DB", postgres.getDatabaseName());
        account.put("POSTGRES_USER", postgres.getUsername());
        account.put("POSTGRES_PASSWORD", OWNER_PASSWORD);
        account.put("POSTGRES_APP_PASSWORD", APP_PASSWORD);
        // 누락 대사는 끈다. 커밋 뒤 발행만으로 알림이 가는지 본다
        account.put("POCKETBANK_TRANSACTIONEVENTS_RECONCILIATION_CRON", "-");
        launch("account-service", account, accountPort, List.of());

        Map<String, String> notification = new HashMap<>(common);
        notification.put("NOTIFICATION_SERVICE_PORT", String.valueOf(notificationPort));
        notification.put("POSTGRES_NOTIFICATION_PASSWORD", NOTIFICATION_OWNER_PASSWORD);
        notification.put("POSTGRES_NOTIFICATION_APP_PASSWORD", NOTIFICATION_APP_PASSWORD);
        launch("notification-service", notification, notificationPort, List.of());

        Map<String, String> interbank = new HashMap<>(common);
        interbank.put("INTERBANK_SERVICE_PORT", String.valueOf(interbankPort));
        interbank.put("POSTGRES_INTERBANK_PASSWORD", INTERBANK_OWNER_PASSWORD);
        interbank.put("POSTGRES_INTERBANK_APP_PASSWORD", INTERBANK_APP_PASSWORD);
        interbank.put("POCKETBANK_EXTERNAL_BANK_URL", bank.baseUrl());
        // 상대 은행이 느린 동안 대외계 요청 스레드를 붙잡아 두려고 읽기 상한을 지연(5초)보다 길게 둔다
        interbank.put("POCKETBANK_EXTERNALBANK_READTIMEOUT", "10s");
        interbank.put("POCKETBANK_INTERBANKRECOVERY_CRON", "-");
        interbank.put("POCKETBANK_HOLDRECONCILIATION_CRON", "-");
        interbank.put("SERVER_TOMCAT_THREADS_MAX", String.valueOf(REQUEST_THREADS));
        launch("interbank-service", interbank, interbankPort, List.of());

        Map<String, String> channel = new HashMap<>(common);
        channel.put("CHANNEL_SERVICE_PORT", String.valueOf(channelPort));
        channel.put("POCKETBANK_CURSOR_KEY", newCursorKey());
        channel.put("POSTGRES_CHANNEL_PASSWORD", CHANNEL_OWNER_PASSWORD);
        channel.put("POSTGRES_CHANNEL_APP_PASSWORD", CHANNEL_APP_PASSWORD);
        channel.put("POCKETBANK_AUTH_SIGNING_KEY", newSigningKey());
        channel.put("SERVER_TOMCAT_THREADS_MAX", String.valueOf(REQUEST_THREADS));
        launch(
                "channel-service",
                channel,
                channelPort,
                List.of(
                        "--resilience4j.bulkhead.instances.account-service.max-concurrent-calls="
                                + ACCOUNT_CONCURRENT_CALLS,
                        "--resilience4j.bulkhead.instances.interbank-service.max-concurrent-calls="
                                + INTERBANK_CONCURRENT_CALLS));
        accessToken = signUp("systemtest");
        return this;
    }

    // 채널계 API 는 로그인한 사용자만 부른다. 테스트 사용자 하나로 가입해 받은 access token 을 싣는다
    String authorization() {
        return "Bearer " + accessToken;
    }

    // 내부 API 를 직접 부를 때 싣는 고객 id. 채널계가 싣는 값과 같게 토큰의 sub 를 꺼낸다
    String customerId() {
        String payload = new String(
                java.util.Base64.getUrlDecoder().decode(accessToken.split("\\.")[1]),
                java.nio.charset.StandardCharsets.UTF_8);
        return JsonPath.read(payload, "$.sub");
    }

    // 가입하고 access token 을 돌려준다
    String signUp(String loginId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(channel("/api/auth/signup"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"loginId\":\"" + loginId + "\",\"password\":\"system-test-1\"}"))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 201) {
            throw new IllegalStateException("sign up failed: " + response.statusCode() + " " + response.body());
        }
        return JsonPath.read(response.body(), "$.data.accessToken");
    }

    URI channel(String path) {
        return URI.create("http://localhost:" + channelPort + path);
    }

    URI interbank(String path) {
        return URI.create("http://localhost:" + interbankPort + path);
    }

    URI notification(String path) {
        return URI.create("http://localhost:" + notificationPort + path);
    }

    URI account(String path) {
        return URI.create("http://localhost:" + accountPort + path);
    }

    @Override
    public void close() {
        processes.forEach(Process::destroy);
        bank.stop();
        kafka.stop();
        postgres.stop();
    }

    private void launch(String name, Map<String, String> env, int port, List<String> args) throws Exception {
        Path workDir = Files.createTempDirectory(name);
        File log = Path.of(System.getProperty("pocketbank.logs"), name + ".log").toFile();
        log.getParentFile().mkdirs();
        List<String> command = new ArrayList<>(List.of(
                System.getProperty("pocketbank.java"),
                "-Duser.timezone=UTC",
                "-jar",
                System.getProperty("pocketbank.jar." + name)));
        command.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log);
        builder.environment().putAll(env);
        processes.add(builder.start());
        awaitHealthy(name, port, log);
    }

    private void awaitHealthy(String name, int port, File log) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(90));
        HttpRequest health = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/health"))
                .timeout(Duration.ofSeconds(2))
                .build();
        while (Instant.now().isBefore(deadline)) {
            try {
                if (client.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException notYet) {
                // 아직 포트를 열지 않았다
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException(name + " did not start. See " + log);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String newSigningKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return Base64.getEncoder()
                .encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
    }

    private static String newCursorKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }
}
