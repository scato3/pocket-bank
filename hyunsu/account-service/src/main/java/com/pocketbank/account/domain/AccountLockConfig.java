package com.pocketbank.account.domain;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AccountLockProperties.class)
class AccountLockConfig {

    // 함정: Redis 가 없어도 앱이 떠야 한다(lazy). 다시 시도하면 Redis 장애 동안 거래마다 그만큼 늦어진다
    @Bean(destroyMethod = "shutdown")
    RedissonClient accountLockRedisson(AccountLockProperties properties) {
        int timeoutMillis = Math.toIntExact(properties.redisTimeout().toMillis());
        Config config = new Config().setLazyInitialization(true);
        config.useSingleServer()
                .setAddress(properties.redisAddress())
                .setConnectTimeout(timeoutMillis)
                .setTimeout(timeoutMillis)
                .setRetryAttempts(0);
        return Redisson.create(config);
    }
}
