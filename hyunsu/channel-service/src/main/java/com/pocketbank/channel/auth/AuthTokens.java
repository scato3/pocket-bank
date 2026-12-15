package com.pocketbank.channel.auth;

import java.time.Instant;

// 로그인·재발급 결과. 토큰 원문이 로그에 찍히지 않게 toString 을 가린다
record AuthTokens(
        String accessToken, Instant accessTokenExpiresAt, String refreshToken, Instant refreshTokenExpiresAt) {

    @Override
    public String toString() {
        return "AuthTokens[accessTokenExpiresAt=%s, refreshTokenExpiresAt=%s]"
                .formatted(accessTokenExpiresAt, refreshTokenExpiresAt);
    }
}
