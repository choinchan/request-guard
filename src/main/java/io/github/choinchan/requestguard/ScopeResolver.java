package io.github.choinchan.requestguard;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 같은 멱등 키라도 "누구의 요청인지"가 다르면 서로 섞이지 않게 하는 구분값을 돌려준다.
 * 기본은 로그인한 사용자 이름이고, 로그인 정보가 없으면 모두 같은 구분값 "-" 을 쓴다.
 * 로그인 없는 API 라면 API 키·세션 ID 같은 값을 돌려주는 구현을 빈으로 등록한다.
 */
@FunctionalInterface
public interface ScopeResolver {

    String scope(HttpServletRequest request);

    static ScopeResolver byPrincipal() {
        return request -> request.getUserPrincipal() == null ? "-" : request.getUserPrincipal().getName();
    }
}
