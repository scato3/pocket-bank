package com.pocketbank.channel.client;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// 계정계·대외계를 따로 둔다. 서로 다른 시간 상한을 쓰고, 한쪽 장애가 다른 쪽 호출 설정에 섞이지 않는다
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DownstreamProperties.class)
class DownstreamClients {

    @Bean
    AccountServiceClient accountServiceClient(DownstreamProperties properties) {
        return new AccountServiceClient(properties.accountService());
    }

    @Bean
    InterbankServiceClient interbankServiceClient(DownstreamProperties properties) {
        return new InterbankServiceClient(properties.interbankService());
    }
}
