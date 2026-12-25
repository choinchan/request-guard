package io.github.choinchan.requestguard;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import java.util.regex.Pattern;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatusCode;
import org.springframework.validation.Errors;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.context.request.async.WebAsyncTask;
import org.springframework.web.server.ResponseStatusException;

/**
 * {@link Idempotent} 메서드를 감싼다. 업무 트랜잭션 바깥에서 돌도록 우선순위를 높게 잡았다
 * (보관소 기록이 업무 트랜잭션과 함께 되돌려지지 않게).
 */
@Aspect
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class IdempotencyAspect {

    private static final Pattern KEY_SHAPE = Pattern.compile("[A-Za-z0-9._:~=+-]{1,128}");

    private final IdempotencyStore store;
    private final RequestGuardProperties props;
    private final Clock clock;
    private final ScopeResolver scopeResolver;
    private final ObjectMapper mapper;

    public IdempotencyAspect(IdempotencyStore store, RequestGuardProperties props, Clock clock,
                             ScopeResolver scopeResolver, ObjectMapper mapper) {
        this.store = store;
        this.props = props;
        this.clock = clock;
        this.scopeResolver = scopeResolver;
        this.mapper = mapper;
    }

    /** 같은 내용이면 같은 글자열이 나오도록 속성·Map 순서를 고정한 매퍼. */
    public static ObjectMapper canonicalMapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        builder.findAndAddModules();
        builder.enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY);
        builder.enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        return builder.build();
    }

    @Around("@annotation(io.github.choinchan.requestguard.Idempotent)")
    public Object guard(ProceedingJoinPoint pjp) throws Throwable {
        var method = ((MethodSignature) pjp.getSignature()).getMethod();
        if (cannotBeStored(method.getReturnType())) {
            throw new IllegalStateException("@Idempotent does not support ResponseEntity or async return types: "
                    + method.toGenericString());
        }
        HttpServletRequest request = currentRequest();

        String header = request.getHeader(props.getHeader());
        if (header == null || header.isBlank()) {
            if (props.getMissingKey() == RequestGuardProperties.MissingKey.ALLOW) {
                return pjp.proceed();
            }
            throw status(400, props.getHeader() + " header is required");
        }
        if (header.length() > 128 || !KEY_SHAPE.matcher(header).matches()) {
            throw status(400, props.getHeader() + " must be 1-128 characters of [A-Za-z0-9._:~=+-]");
        }

        String key = sha256(scopeResolver.scope(request) + '\0' + method.toGenericString() + '\0' + header);
        String fingerprint = sha256(argsAsJson(pjp.getArgs()));
        String owner = UUID.randomUUID().toString();
        long now = clock.millis();

        IdempotencyStore.Outcome outcome =
                store.begin(key, fingerprint, owner, now, now + props.getLockTimeout().toMillis());
        switch (outcome.kind()) {
            case MISMATCH:
                throw status(422, "Idempotency key was already used with a different request body");
            case IN_PROGRESS:
                throw status(409, "A request with this key is still being processed");
            case REPLAY:
                return replay(outcome.response(), method.getGenericReturnType(), method.getReturnType());
            case STARTED:
            default:
                break;
        }

        Object result;
        try {
            result = pjp.proceed();
        } catch (Throwable failure) {
            releaseQuietly(key, owner, failure);
            throw failure;
        }
        // 업무는 이미 끝났다. 여기서 보관소가 실패하면 다시 실행되지 않도록 release 하지 않고 잠금 만료를 기다린다.
        complete(key, owner, encode(result), clock.millis() + props.getTtl().toMillis());
        return result;
    }

    /** 응답이 커서 보관소가 거절하면(MySQL TEXT 는 64KB) 응답 없이 "처리는 됐음"만이라도 남긴다. */
    private void complete(String key, String owner, String response, long expiresAt) {
        try {
            store.complete(key, owner, response, expiresAt);
        } catch (RuntimeException failure) {
            if (response == null) {
                throw failure;
            }
            try {
                store.complete(key, owner, null, expiresAt);
            } catch (RuntimeException again) {
                failure.addSuppressed(again);
                throw failure;
            }
        }
    }

    /** 상태 코드·머리글이 따로 있거나(HttpEntity) 결과가 나중에 정해지는(비동기) 형식은 값으로 보관할 수 없다. */
    private static boolean cannotBeStored(Class<?> type) {
        return HttpEntity.class.isAssignableFrom(type)
                || Future.class.isAssignableFrom(type)
                || CompletionStage.class.isAssignableFrom(type)
                || Callable.class.isAssignableFrom(type)
                || DeferredResult.class.isAssignableFrom(type)
                || WebAsyncTask.class.isAssignableFrom(type);
    }

    private Object replay(String json, java.lang.reflect.Type type, Class<?> raw) {
        if (json == null) {
            throw status(409, "This request was already processed; its response was too large to keep");
        }
        if (raw == void.class || raw == Void.class) {
            return null;
        }
        try {
            JavaType javaType = mapper.getTypeFactory().constructType(type);
            return mapper.readValue(json, javaType);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not restore the stored response", e);
        }
    }

    private String encode(Object result) {
        if (result != null && cannotBeStored(result.getClass())) {
            return null; // 선언은 Object 인데 실제로는 ResponseEntity 등: 처리 완료만 기록한다.
        }
        try {
            String json = mapper.writeValueAsString(result);
            return json.getBytes(StandardCharsets.UTF_8).length > props.getMaxResponseBytes() ? null : json;
        } catch (JsonProcessingException e) {
            return null; // 직렬화할 수 없는 응답: 처리 완료만 기록한다.
        }
    }

    private String argsAsJson(Object[] args) {
        List<Object> kept = new ArrayList<>();
        for (Object arg : args) {
            if (!(arg instanceof ServletRequest || arg instanceof ServletResponse
                    || arg instanceof Principal || arg instanceof Errors)) {
                kept.add(arg);
            }
        }
        try {
            return mapper.writeValueAsString(kept);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not serialize request arguments for @Idempotent", e);
        }
    }

    private void releaseQuietly(String key, String owner, Throwable failure) {
        try {
            store.release(key, owner);
        } catch (RuntimeException releaseFailure) {
            failure.addSuppressed(releaseFailure); // 원래 예외를 가리지 않는다. 잠금은 만료로 풀린다.
        }
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes instanceof ServletRequestAttributes servlet) {
            return servlet.getRequest();
        }
        throw new IllegalStateException("@Idempotent can only be used inside a servlet request");
    }

    private static ResponseStatusException status(int code, String reason) {
        return new ResponseStatusException(HttpStatusCode.valueOf(code), reason);
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
