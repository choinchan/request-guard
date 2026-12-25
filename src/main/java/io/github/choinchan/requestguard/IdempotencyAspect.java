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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 *
 * <p>로그의 {@code record} 는 보관소 기본 키(해시)의 앞 12자다. 클라이언트가 보낸 키, 사용자, 요청·응답 본문,
 * 예외 메시지는 남기지 않는다.
 */
@Aspect
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class IdempotencyAspect {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyAspect.class);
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
        String name = method.getDeclaringClass().getSimpleName() + "." + method.getName();

        String header = request.getHeader(props.getHeader());
        if (header == null || header.isBlank()) {
            if (props.getMissingKey() == RequestGuardProperties.MissingKey.ALLOW) {
                return pjp.proceed();
            }
            log.info("idempotency refused method={} status=400 reason=KEY_MISSING", name);
            throw status(400, props.getHeader() + " header is required");
        }
        if (header.length() > 128 || !KEY_SHAPE.matcher(header).matches()) {
            log.info("idempotency refused method={} status=400 reason=KEY_MALFORMED length={}", name, header.length());
            throw status(400, props.getHeader() + " must be 1-128 characters of [A-Za-z0-9._:~=+-]");
        }

        String key = sha256(scopeResolver.scope(request) + '\0' + method.toGenericString() + '\0' + header);
        String fingerprint = sha256(argsAsJson(pjp.getArgs()));
        String owner = UUID.randomUUID().toString();
        long now = clock.millis();

        String record = shortKey(key);
        IdempotencyStore.Outcome outcome;
        try {
            outcome = store.begin(key, fingerprint, owner, now, now + props.getLockTimeout().toMillis());
        } catch (RuntimeException e) {
            log.error("idempotency store unavailable method={} record={}: work did not run", name, record,
                    MessageWithheld.of(e));
            throw e;
        }
        switch (outcome.kind()) {
            case MISMATCH:
                log.warn("idempotency refused method={} record={} status=422 reason=DIFFERENT_BODY", name, record);
                throw status(422, "Idempotency key was already used with a different request body");
            case IN_PROGRESS:
                log.info("idempotency refused method={} record={} status=409 reason=IN_PROGRESS", name, record);
                throw status(409, "A request with this key is still being processed");
            case REPLAY:
                return replay(outcome.response(), method.getGenericReturnType(), method.getReturnType(), name, record);
            case STARTED:
            default:
                break;
        }

        Object result;
        long start = System.nanoTime();
        try {
            result = pjp.proceed();
        } catch (Throwable failure) {
            boolean released = releaseQuietly(key, owner, failure);
            log.warn("idempotency work failed method={} record={} tookMs={} error={} retryAllowed={}", name, record,
                    tookMs(start), failure.getClass().getName(), released ? "now" : "after " + props.getLockTimeout());
            throw failure;
        }
        long tookMs = tookMs(start);
        if (tookMs > props.getLockTimeout().toMillis()) {
            log.warn("idempotency work outlived its lock method={} record={} tookMs={} lockTimeoutMs={}:"
                            + " a repeat in between runs the work again, raise request-guard.lock-timeout",
                    name, record, tookMs, props.getLockTimeout().toMillis());
        }
        // 업무는 이미 끝났다. 여기서 보관소가 실패하면 다시 실행되지 않도록 release 하지 않고 잠금 만료를 기다린다.
        complete(key, owner, encode(result, name, record), name, clock.millis() + props.getTtl().toMillis());
        return result;
    }

    /** 응답이 커서 보관소가 거절하면(MySQL TEXT 는 64KB) 응답 없이 "처리는 됐음"만이라도 남긴다. */
    private void complete(String key, String owner, String response, String name, long expiresAt) {
        try {
            store.complete(key, owner, response, expiresAt);
        } catch (RuntimeException failure) {
            if (response == null) {
                logNotRecorded(key, name, failure);
                throw failure;
            }
            try {
                store.complete(key, owner, null, expiresAt);
                log.warn("idempotency response not kept method={} record={} reason=STORE_REFUSED bytes={}:"
                                + " repeats get 409", name, shortKey(key),
                        response.getBytes(StandardCharsets.UTF_8).length, MessageWithheld.of(failure));
            } catch (RuntimeException again) {
                failure.addSuppressed(again);
                logNotRecorded(key, name, failure);
                throw failure;
            }
        }
    }

    private void logNotRecorded(String key, String name, RuntimeException failure) {
        log.error("idempotency result not recorded method={} record={}: work is DONE but a repeat after {}"
                        + " runs it again", name, shortKey(key), props.getLockTimeout(), MessageWithheld.of(failure));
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

    private Object replay(String json, java.lang.reflect.Type type, Class<?> raw, String name, String record) {
        if (json == null) {
            log.info("idempotency refused method={} record={} status=409 reason=DONE_WITHOUT_RESPONSE", name, record);
            throw status(409, "This request was already processed; its response was too large to keep");
        }
        if (raw == void.class || raw == Void.class) {
            log.info("idempotency replayed method={} record={}", name, record);
            return null;
        }
        try {
            JavaType javaType = mapper.getTypeFactory().constructType(type);
            Object restored = mapper.readValue(json, javaType);
            log.info("idempotency replayed method={} record={}", name, record);
            return restored;
        } catch (JsonProcessingException e) {
            log.error("idempotency stored response unreadable method={} record={} type={} error={}", name, record,
                    raw.getName(), e.getClass().getName());
            throw new IllegalStateException("could not restore the stored response", e);
        }
    }

    /** 보관할 글자열. 보관할 수 없으면 null: 처리 완료만 기록되고, 다시 온 요청은 409 를 받는다. */
    private String encode(Object result, String name, String record) {
        if (result != null && cannotBeStored(result.getClass())) {
            // 선언은 Object 인데 실제로는 ResponseEntity 등
            logNotKept(name, record, "UNSUPPORTED_TYPE " + result.getClass().getName());
            return null;
        }
        try {
            String json = mapper.writeValueAsString(result);
            int bytes = json.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > props.getMaxResponseBytes()) {
                logNotKept(name, record, "TOO_LARGE bytes=" + bytes + " limit=" + props.getMaxResponseBytes());
                return null;
            }
            return json;
        } catch (JsonProcessingException e) {
            logNotKept(name, record, "NOT_SERIALIZABLE " + e.getClass().getName());
            return null;
        }
    }

    private static void logNotKept(String name, String record, String reason) {
        log.warn("idempotency response not kept method={} record={} reason={}: repeats get 409", name, record, reason);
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

    private boolean releaseQuietly(String key, String owner, Throwable failure) {
        try {
            store.release(key, owner);
            return true;
        } catch (RuntimeException releaseFailure) {
            failure.addSuppressed(releaseFailure); // 원래 예외를 가리지 않는다. 잠금은 만료로 풀린다.
            log.warn("idempotency lock not released record={}", shortKey(key), MessageWithheld.of(releaseFailure));
            return false;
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

    private static long tookMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /** 보관소 기본 키의 앞부분. 표에서 {@code idem_key LIKE '앞부분%'} 로 찾는다. */
    static String shortKey(String key) {
        return key.length() <= 12 ? key : key.substring(0, 12);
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
