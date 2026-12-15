package com.pocketbank.channel.auth;

import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.pocketbank.TestcontainersConfiguration;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;

// 가입·로그인·토큰 재발급·로그아웃과 access token 검증
@Import(TestcontainersConfiguration.class)
@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureRestTestClient
class AuthTest {

    static final String TRANSACTIONS = "/api/accounts/100-0000000001/transactions";

    @RegisterExtension
    static WireMockExtension accountService = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void downstream(DynamicPropertyRegistry registry) {
        registry.add("pocketbank.account-service.base-url", accountService::baseUrl);
    }

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    AccessTokens accessTokens;

    @Autowired
    RSAKey signingKey;

    @Test
    void 가입하면_받은_access_token으로_계좌_API를_부른다() {
        String body = post("/api/auth/signup", Map.of("loginId", newLoginId(), "password", "pass-word1"), 201);

        assertThat(status(TRANSACTIONS, JsonPath.read(body, "$.data.accessToken")))
                .isNotEqualTo(401);
        accountService.verify(getRequestedFor(urlPathEqualTo("/internal/accounts/100-0000000001/transactions")));
    }

    @Test
    void 비밀번호는_원문이_아니라_해시로_저장한다() {
        String loginId = newLoginId();
        post("/api/auth/signup", Map.of("loginId", loginId, "password", "pass-word1"), 201);

        String stored = JdbcClient.create(TestcontainersConfiguration.appDataSource())
                .sql("SELECT password_hash FROM users WHERE login_id = ?")
                .param(loginId)
                .query(String.class)
                .single();
        assertThat(stored).startsWith("{bcrypt}").doesNotContain("pass-word1");
    }

    @Test
    void 같은_아이디로는_가입하지_못한다() {
        String loginId = newLoginId();
        post("/api/auth/signup", Map.of("loginId", loginId, "password", "pass-word1"), 201);

        String body = post("/api/auth/signup", Map.of("loginId", loginId, "password", "other-pass1"), 409);
        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("LOGIN_ID_TAKEN");
    }

    @Test
    void 틀린_비밀번호와_없는_아이디는_같은_401로_답한다() {
        String loginId = newLoginId();
        post("/api/auth/signup", Map.of("loginId", loginId, "password", "pass-word1"), 201);

        String wrongPassword = post("/api/auth/login", Map.of("loginId", loginId, "password", "wrong-pass1"), 401);
        String unknownUser = post("/api/auth/login", Map.of("loginId", newLoginId(), "password", "pass-word1"), 401);

        assertThat(JsonPath.<String>read(wrongPassword, "$.code")).isEqualTo("INVALID_CREDENTIALS");
        assertThat(unknownUser).isEqualTo(wrongPassword);
    }

    @Test
    void 로그인하면_새_토큰을_준다() {
        String loginId = newLoginId();
        post("/api/auth/signup", Map.of("loginId", loginId, "password", "pass-word1"), 201);

        String body = post("/api/auth/login", Map.of("loginId", loginId, "password", "pass-word1"), 200);
        assertThat(JsonPath.<String>read(body, "$.data.refreshToken")).isNotBlank();
    }

    @Test
    void 만료되거나_다른_키로_서명하거나_발급자가_다른_access_token은_401() throws Exception {
        UUID user = UUID.randomUUID();
        String expired = accessTokens.issue(user, Instant.now().minus(Duration.ofHours(1)));

        var pair = KeyPairGenerator.getInstance("RSA");
        pair.initialize(2048);
        var keys = pair.generateKeyPair();
        RSAKey otherKey = new RSAKey.Builder((RSAPublicKey) keys.getPublic())
                .privateKey((RSAPrivateKey) keys.getPrivate())
                .build();
        String forged =
                sign(new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(otherKey))), "pocketbank-channel", user);

        assertThat(status(TRANSACTIONS, expired)).isEqualTo(401);
        assertThat(status(TRANSACTIONS, forged)).isEqualTo(401);
        assertThat(status(TRANSACTIONS, "not-a-jwt")).isEqualTo(401);
        String otherIssuer =
                sign(new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(signingKey))), "someone-else", user);
        assertThat(status(TRANSACTIONS, otherIssuer)).isEqualTo(401);
        String sameIssuer =
                sign(new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(signingKey))), "pocketbank-channel", user);
        assertThat(status(TRANSACTIONS, sameIssuer)).isNotEqualTo(401);
    }

    @Test
    void 공개키_JWKS로_access_token을_검증할_수_있다() throws Exception {
        UUID user = UUID.randomUUID();
        String token = accessTokens.issue(user, Instant.now());
        String jwks = restTestClient
                .get()
                .uri("/.well-known/jwks.json")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        RSAKey publicKey = (RSAKey) JWKSet.parse(jwks).getKeys().getFirst();
        assertThat(publicKey.isPrivate()).isFalse();
        assertThat(NimbusJwtDecoder.withPublicKey(publicKey.toRSAPublicKey())
                        .build()
                        .decode(token)
                        .getSubject())
                .isEqualTo(user.toString());
    }

    @Test
    void refresh_token은_한_번만_쓰고_새_토큰으로_바꾼다() {
        String first = refreshTokenOf(signUp());

        String rotated = post("/api/auth/refresh", Map.of("refreshToken", first), 200);
        String next = JsonPath.read(rotated, "$.data.refreshToken");

        assertThat(next).isNotEqualTo(first);
        assertThat(status(TRANSACTIONS, JsonPath.read(rotated, "$.data.accessToken")))
                .isNotEqualTo(401);
    }

    @Test
    void 이미_쓴_refresh_token이_다시_오면_그_사용자의_refresh_token을_모두_끊는다() {
        String first = refreshTokenOf(signUp());
        String next =
                JsonPath.read(post("/api/auth/refresh", Map.of("refreshToken", first), 200), "$.data.refreshToken");

        String reused = post("/api/auth/refresh", Map.of("refreshToken", first), 401);

        assertThat(JsonPath.<String>read(reused, "$.code")).isEqualTo("INVALID_REFRESH_TOKEN");
        // 탈취한 쪽이 먼저 바꿔 간 새 토큰도 더는 쓰지 못한다
        post("/api/auth/refresh", Map.of("refreshToken", next), 401);
    }

    @Test
    void 같은_refresh_token으로_동시에_재발급하면_한_쪽만_새_토큰을_받는다() throws Exception {
        String token = refreshTokenOf(signUp());
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Integer>> calls = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            calls.add(CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return exchange("/api/auth/refresh", Map.of("refreshToken", token))
                        .getStatus()
                        .value();
            }));
        }
        start.countDown();

        List<Integer> statuses = calls.stream().map(CompletableFuture::join).toList();
        assertThat(statuses).containsOnly(200, 401);
        assertThat(statuses.stream().filter(status -> status == 200)).hasSize(1);
    }

    @Test
    void 만료된_access_token을_실어_보내도_재발급은_된다() {
        String token = refreshTokenOf(signUp());
        String expired = accessTokens.issue(UUID.randomUUID(), Instant.now().minus(Duration.ofHours(1)));

        int status = restTestClient
                .post()
                .uri("/api/auth/refresh")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + expired)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("refreshToken", token))
                .exchange()
                .returnResult(String.class)
                .getStatus()
                .value();

        assertThat(status).isEqualTo(200);
    }

    @Test
    void 로그아웃한_refresh_token은_쓸_수_없다() {
        String token = refreshTokenOf(signUp());

        post("/api/auth/logout", Map.of("refreshToken", token), 200);

        post("/api/auth/refresh", Map.of("refreshToken", token), 401);
    }

    @Test
    void 없는_refresh_token은_401() {
        post("/api/auth/refresh", Map.of("refreshToken", "unknown"), 401);
    }

    @Test
    void 앱_계정은_사용자와_토큰을_고치거나_지울_수_없다() {
        JdbcClient app = JdbcClient.create(TestcontainersConfiguration.appDataSource());

        assertThatThrownBy(() -> app.sql("UPDATE users SET password_hash = 'x'").update())
                .rootCause()
                .hasMessageContaining("permission denied");
        assertThatThrownBy(() ->
                        app.sql("UPDATE refresh_tokens SET expires_at = now()").update())
                .rootCause()
                .hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.sql("DELETE FROM users").update())
                .rootCause()
                .hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.sql("DELETE FROM refresh_tokens").update())
                .rootCause()
                .hasMessageContaining("permission denied");
    }

    private String signUp() {
        return post("/api/auth/signup", Map.of("loginId", newLoginId(), "password", "pass-word1"), 201);
    }

    private static String refreshTokenOf(String body) {
        return JsonPath.read(body, "$.data.refreshToken");
    }

    private static String sign(NimbusJwtEncoder encoder, String issuer, UUID user) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(user.toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(600))
                .build();
        return encoder.encode(JwtEncoderParameters.from(
                        JwsHeader.with(SignatureAlgorithm.RS256).build(), claims))
                .getTokenValue();
    }

    private int status(String path, String accessToken) {
        return restTestClient
                .get()
                .uri(path)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .exchange()
                .returnResult(String.class)
                .getStatus()
                .value();
    }

    private String post(String path, Object body, int expectedStatus) {
        EntityExchangeResult<String> result = exchange(path, body);
        assertThat(result.getStatus().value()).as(result.getResponseBody()).isEqualTo(expectedStatus);
        return result.getResponseBody();
    }

    private EntityExchangeResult<String> exchange(String path, Object body) {
        return restTestClient
                .post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange()
                .returnResult(String.class);
    }

    private static String newLoginId() {
        return "u" + UUID.randomUUID().toString().replace("-", "").substring(0, 15);
    }
}
