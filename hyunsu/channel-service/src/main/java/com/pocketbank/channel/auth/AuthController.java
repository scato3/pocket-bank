package com.pocketbank.channel.auth;

import com.pocketbank.shared.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
class AuthController {

    private final AuthService authService;

    AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/signup")
    @ResponseStatus(HttpStatus.CREATED)
    ApiResponse<AuthTokens> signUp(@Valid @RequestBody SignUpRequest request) {
        return ApiResponse.success(authService.signUp(request.loginId(), request.password()));
    }

    @PostMapping("/login")
    ApiResponse<AuthTokens> logIn(@Valid @RequestBody LogInRequest request) {
        return ApiResponse.success(authService.logIn(request.loginId(), request.password()));
    }

    @PostMapping("/refresh")
    ApiResponse<AuthTokens> refresh(@Valid @RequestBody RefreshTokenRequest request) {
        return ApiResponse.success(authService.refresh(request.refreshToken()));
    }

    @PostMapping("/logout")
    ApiResponse<Void> logOut(@Valid @RequestBody RefreshTokenRequest request) {
        authService.logOut(request.refreshToken());
        return ApiResponse.success(null);
    }

    // 비밀번호: 공백 없는 ASCII 8~64자. bcrypt 는 72바이트 뒤를 버려 더 긴 비밀번호는 받지 않는다
    record SignUpRequest(
            @NotNull @Pattern(regexp = "[a-z0-9]{4,20}") String loginId,

            @NotNull @Pattern(regexp = "[\\x21-\\x7E]{8,64}")
            String password) {

        @Override
        public String toString() {
            return "SignUpRequest[loginId=%s, password=****]".formatted(loginId);
        }
    }

    record LogInRequest(
            @NotNull @Pattern(regexp = "[a-z0-9]{4,20}") String loginId,

            @NotNull @Pattern(regexp = "[\\x21-\\x7E]{8,64}")
            String password) {

        @Override
        public String toString() {
            return "LogInRequest[loginId=%s, password=****]".formatted(loginId);
        }
    }

    record RefreshTokenRequest(@NotBlank String refreshToken) {

        @Override
        public String toString() {
            return "RefreshTokenRequest[refreshToken=****]";
        }
    }
}
