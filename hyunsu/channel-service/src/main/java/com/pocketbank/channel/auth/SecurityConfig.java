package com.pocketbank.channel.auth;

import com.pocketbank.shared.ApiResponse;
import com.pocketbank.shared.ErrorCode;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import tools.jackson.databind.json.JsonMapper;

// 로그인·토큰 재발급·헬스 체크·공개키 말고는 access token 이 있어야 부를 수 있다
@Configuration(proxyBeanMethods = false)
class SecurityConfig {

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, JsonMapper jsonMapper) {
        AuthenticationEntryPoint unauthorized = (request, response, exception) -> {
            response.setStatus(ErrorCode.UNAUTHORIZED.status().value());
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            jsonMapper.writeValue(response.getOutputStream(), ApiResponse.failure(ErrorCode.UNAUTHORIZED));
        };
        // 함정: Bearer 헤더가 있으면 permitAll 경로에서도 먼저 검증한다. 만료된 access token 을 실은 재발급이 401 로 막힌다
        RequestMatcher authApi = PathPatternRequestMatcher.withDefaults().matcher("/api/auth/**");
        DefaultBearerTokenResolver bearerTokens = new DefaultBearerTokenResolver();
        BearerTokenResolver ignoreOnAuthApi =
                request -> authApi.matches(request) ? null : bearerTokens.resolve(request);
        return http
                // 쿠키가 아니라 Authorization 헤더로만 인증해 브라우저가 자동으로 실어 보내는 요청(CSRF)이 통하지 않는다
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(requests -> requests.requestMatchers(
                                "/api/health", "/api/auth/**", "/.well-known/jwks.json", "/error")
                        .permitAll()
                        .anyRequest()
                        .authenticated())
                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults())
                        .bearerTokenResolver(ignoreOnAuthApi)
                        .authenticationEntryPoint(unauthorized))
                .exceptionHandling(handling -> handling.authenticationEntryPoint(unauthorized))
                .build();
    }

    // 저장 형식 앞에 {bcrypt} 처럼 방식이 붙는다. 나중에 방식을 바꿔도 예전 해시를 읽는다
    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }
}
