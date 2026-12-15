package com.pocketbank.channel.auth;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

// signingKey: access token 서명 키(RSA, PKCS#8 DER 을 Base64). 공개키는 여기서 끌어낸다
@Validated
@ConfigurationProperties("pocketbank.auth")
record AuthProperties(
        @NotBlank String signingKey,
        @NotBlank String issuer,
        @NotNull Duration accessTokenTtl,
        @NotNull Duration refreshTokenTtl) {

    @Override
    public String toString() {
        return "AuthProperties[issuer=%s, accessTokenTtl=%s, refreshTokenTtl=%s, signingKey=****]"
                .formatted(issuer, accessTokenTtl, refreshTokenTtl);
    }
}
