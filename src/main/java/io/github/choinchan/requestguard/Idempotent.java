package io.github.choinchan.requestguard;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 컨트롤러(또는 Spring 빈) 메서드에 붙이면, 요청 머리글의 멱등 키(기본 {@code Idempotency-Key})로
 * 같은 요청이 두 번 처리되는 것을 막는다. 규칙은 README 의 동작 표를 본다.
 *
 * <p>반환 형식은 JSON 으로 저장·복원할 수 있는 값이어야 한다. {@code ResponseEntity} 는 지원하지 않는다.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Idempotent {
}
