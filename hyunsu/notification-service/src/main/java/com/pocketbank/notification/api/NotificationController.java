package com.pocketbank.notification.api;

import com.pocketbank.notification.Notifications;
import com.pocketbank.shared.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// 알림 서비스 내부 API. 계정계 누락 대사가 받은 거래를 묻는다
@RestController
@RequestMapping("/internal/notifications")
class NotificationController {

    private final Notifications notifications;

    NotificationController(Notifications notifications) {
        this.notifications = notifications;
    }

    // 조회지만 번호 목록이 길어 POST 로 받는다
    @PostMapping("/received")
    ApiResponse<TransactionIds> received(@Valid @RequestBody TransactionIds request) {
        return ApiResponse.success(new TransactionIds(List.copyOf(notifications.received(request.transactionIds()))));
    }

    record TransactionIds(@NotNull @Size(max = 1000) List<@NotNull UUID> transactionIds) {}
}
