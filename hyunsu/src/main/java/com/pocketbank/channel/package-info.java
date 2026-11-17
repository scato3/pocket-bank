/**
 * 채널계 (channel) — 고객 접점. 앱·웹이 호출하는 REST API, 요청 검증, 멱등키, 인증.
 *
 * <ul>
 *   <li>계정계 · 대외계를 부를 수 있다. 단, 각 모듈의 공개 API(루트 패키지의 public 타입)로만
 *   <li>잔액을 직접 바꾸지 않는다. 돈의 변경은 항상 계정계에 요청한다
 * </ul>
 */
// allowedDependencies: 채널계가 의존해도 되는 모듈 목록. 목록에 없는 모듈을 쓰면 ModularityTest 가 실패한다
@ApplicationModule(
        displayName = "채널계 (channel)",
        allowedDependencies = {"account", "external"})
package com.pocketbank.channel;

import org.springframework.modulith.ApplicationModule;
