package com.pocketbank.account.domain;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "pocketbank.account-lock")
record AccountLockProperties(
        @NotBlank String redisAddress,
        @NotNull Duration waitTime,
        @NotNull Duration leaseTime,
        @NotNull Duration redisTimeout) {}
