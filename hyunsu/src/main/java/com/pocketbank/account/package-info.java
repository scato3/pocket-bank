/**
 * 계정계 (account) — 계좌 · 잔액 · 원장. 돈의 "정답"을 가진 모듈.
 *
 * <ul>
 *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (예: AccountApi)
 *   <li>하위 패키지(domain 등)는 모듈 내부. 다른 모듈이 직접 쓰면 ModularityTest 가 실패한다
 *   <li>다른 모듈(channel · external)에 의존하지 않는다. 계정계는 누가 부르는지 몰라야 한다
 * </ul>
 */
// @ApplicationModule: Spring Modulith 에게 "이 패키지는 하나의 모듈"이라고 알린다. displayName 은 문서·에러 메시지에 쓰인다
@ApplicationModule(displayName = "계정계 (account)")
package com.pocketbank.account;

import org.springframework.modulith.ApplicationModule;
