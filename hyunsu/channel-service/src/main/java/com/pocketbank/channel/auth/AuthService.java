package com.pocketbank.channel.auth;

import com.pocketbank.shared.BusinessException;
import com.pocketbank.shared.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

// 가입·로그인·토큰 재발급·로그아웃. 비밀번호 해시 계산(느리다)은 트랜잭션 밖에서 한다. 그동안 커넥션을 쥐지 않는다
@Service
class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final UserRepository users;
    private final RefreshTokenRepository refreshTokens;
    private final AccessTokens accessTokens;
    private final PasswordEncoder passwordEncoder;
    private final TransactionTemplate transactionTemplate;
    private final AuthProperties properties;
    private final Clock clock;
    // 없는 아이디도 같은 비교를 한 번 한다. 바로 답하면 응답 시간으로 가입된 아이디를 가려낼 수 있다
    private final String unknownUserHash;

    AuthService(
            UserRepository users,
            RefreshTokenRepository refreshTokens,
            AccessTokens accessTokens,
            PasswordEncoder passwordEncoder,
            TransactionTemplate transactionTemplate,
            AuthProperties properties,
            Clock clock) {
        this.users = users;
        this.refreshTokens = refreshTokens;
        this.accessTokens = accessTokens;
        this.passwordEncoder = passwordEncoder;
        this.transactionTemplate = transactionTemplate;
        this.properties = properties;
        this.clock = clock;
        this.unknownUserHash = passwordEncoder.encode(UUID.randomUUID().toString());
    }

    AuthTokens signUp(String loginId, String password) {
        String passwordHash = passwordEncoder.encode(password);
        Instant now = now();
        return transactionTemplate.execute(tx -> {
            UserEntity user = UserEntity.create(loginId, passwordHash, now);
            try {
                users.saveAndFlush(user);
            } catch (DataIntegrityViolationException e) {
                // 같은 아이디가 동시에 가입하면 늦은 쪽이 유일 제약에 걸린다
                throw new BusinessException(ErrorCode.LOGIN_ID_TAKEN);
            }
            return issue(user.id(), now);
        });
    }

    AuthTokens logIn(String loginId, String password) {
        Optional<UserEntity> user = users.findByLoginId(loginId);
        boolean matches = passwordEncoder.matches(
                password, user.map(UserEntity::passwordHash).orElse(unknownUserHash));
        if (user.isEmpty() || !matches) {
            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
        }
        Instant now = now();
        return transactionTemplate.execute(tx -> issue(user.get().id(), now));
    }

    // 쓴 refresh token 은 다시 받지 않는다. 이미 쓴 토큰이 또 오면 탈취로 보고 그 사용자의 refresh token 을 모두 끊는다
    AuthTokens refresh(String refreshToken) {
        Instant now = now();
        Refreshed refreshed = transactionTemplate.execute(tx -> {
            Optional<RefreshTokenEntity> found = refreshTokens.findForUpdateByTokenHash(hash(refreshToken));
            if (found.isEmpty() || !found.get().isLive(now)) {
                return Refreshed.REJECTED;
            }
            RefreshTokenEntity token = found.get();
            if (token.isUsed()) {
                refreshTokens.revokeAll(token.userId(), now);
                log.warn("refresh token reused, revoked all refresh tokens userId={}", token.userId());
                return Refreshed.REJECTED;
            }
            token.markUsed(now);
            return new Refreshed(issue(token.userId(), now));
        });
        // 함정: 트랜잭션 안에서 예외로 거절하면 위의 일괄 폐기도 롤백된다. 커밋한 뒤에 거절한다
        if (refreshed.tokens() == null) {
            throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN);
        }
        return refreshed.tokens();
    }

    void logOut(String refreshToken) {
        Instant now = now();
        transactionTemplate.executeWithoutResult(
                tx -> refreshTokens.findForUpdateByTokenHash(hash(refreshToken)).ifPresent(token -> token.revoke(now)));
    }

    private AuthTokens issue(UUID userId, Instant now) {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String refreshToken = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        Instant refreshExpiresAt = now.plus(properties.refreshTokenTtl());
        refreshTokens.save(RefreshTokenEntity.issue(userId, hash(refreshToken), now, refreshExpiresAt));
        return new AuthTokens(
                accessTokens.issue(userId, now), accessTokens.expiresAt(now), refreshToken, refreshExpiresAt);
    }

    // TIMESTAMPTZ 는 마이크로초까지만 저장한다
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String hash(String refreshToken) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256").digest(refreshToken.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Refreshed(AuthTokens tokens) {
        static final Refreshed REJECTED = new Refreshed(null);
    }
}
