package com.pocketbank.fakebank;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// responseDelay: 처리한 뒤 응답을 늦춘다. 은행 앱의 읽기 상한(3초)보다 길면 "입금은 됐는데 응답을 못 받음"이 된다
// rejectSuffix: 이 문자열로 끝나는 계좌번호는 거절한다(없는 계좌)
// processingCutoff: requestedAt 에서 이만큼 지난 요청은 처리하지 않는다(규격 10분)
@ConfigurationProperties(prefix = "fake-bank")
record FakeBankProperties(Duration responseDelay, String rejectSuffix, Duration processingCutoff) {}
