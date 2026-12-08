/**
 * 대외계 (external) — 타 은행 · 기관 연동. 타임아웃 · 재시도 · 결과 조회.
 *
 * <ul>
 *   <li>계정계 · 채널계에 의존하지 않는다. 외부와 통신만 하고, 결과는 호출한 쪽(송금 모듈)이 계정계에 반영한다
 *   <li>외부 장애가 계정계로 번지지 않게 하는 경계
 * </ul>
 */
@ApplicationModule(displayName = "대외계 (external)")
package com.pocketbank.external;

import org.springframework.modulith.ApplicationModule;
