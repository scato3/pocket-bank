/**
 * 알림 (notification) — 계정계 거래 이벤트(Kafka)를 받아 계좌별 알림을 남긴다.
 *
 * <ul>
 *   <li>Kafka 는 같은 메시지를 다시 줄 수 있다(최소 한 번). 거래 번호로 받은 기록을 남겨 한 번만 처리한다
 *   <li>실패 처리는 KafkaErrorHandling. 계정계 누락 대사가 받은 기록을 묻는다
 * </ul>
 */
@ApplicationModule(displayName = "알림 (notification)")
package com.pocketbank.notification;

import org.springframework.modulith.ApplicationModule;
