# request-guard

A small Spring Boot auto-configuration library that keeps a double-clicked or retried POST from running twice.
Put `@Idempotent` on a method, send an `Idempotency-Key` header, and the business code runs once; repeats get the stored result.
It was written to practise the problem, not extracted from a production system.

AI 코딩 도구(Claude, Codex)와 함께 만들었습니다.

## 어떤 문제를 푸나

화면에서 "저장" 단추를 두 번 누르거나, 응답이 늦어 클라이언트·프록시가 같은 요청을 다시 보내면 서버는 같은 주문·결제·송장을 두 번 만들 수 있습니다.
"이미 있는 번호면 거절"을 업무 코드마다 직접 짜면 빠지는 곳이 생기고, 동시에 들어온 두 요청은 확인과 저장 사이에서 둘 다 통과하기 쉽습니다.

이 라이브러리는 요청 머리글의 **멱등 키**(같은 의도의 요청이면 같은 값)를 보고 그 문제를 메서드 한 곳에서 막습니다.

## 쓰는 법

아직 Maven Central 에 올리지 않았습니다. 받아서 설치한 뒤 의존성에 넣습니다.

```bash
git clone <이 저장소> && cd request-guard && mvn -B install
```

```xml
<dependency>
  <groupId>io.github.choinchan</groupId>
  <artifactId>request-guard</artifactId>
  <version>0.1.0</version>
</dependency>
```

서블릿 기반 Spring Boot 앱에서 메서드에 애너테이션을 붙입니다(전체 예: `examples/OrderController.java`).

```java
@PostMapping("/orders")
@Idempotent
Receipt place(@RequestBody OrderRequest request) { ... }
```

클라이언트는 "같은 의도"의 요청마다 같은 키를 보냅니다(보통 화면을 열 때 UUID 를 한 번 만들어 재시도에 재사용).

```
POST /orders
Idempotency-Key: 7b2f6c1e-9d1c-4e0a-8f53-1c0d2a7f9b11
```

설정은 모두 선택입니다(`examples/application.yml`). 주요 항목: `request-guard.header`, `missing-key`(REJECT|ALLOW), `ttl`(기본 24h), `lock-timeout`(기본 60s), `max-response-bytes`(기본 256KB), `store`(MEMORY|JDBC, 기본 MEMORY), `jdbc-table`, `initialize-schema`.
`IdempotencyStore`·`java.time.Clock`·`ScopeResolver` 빈을 직접 등록하면 기본 구현 대신 그것을 씁니다.

필요한 것: Java 21, Spring Boot 4.2.1 계열(AOP 자동 설정 포함 `spring-boot-starter-aspectj` 를 이 라이브러리가 끌어옵니다), 서블릿 API. JDBC 보관소는 `store: JDBC` 로 켜고 `DataSource` 가 하나 있어야 합니다.

## 상황마다 이렇게 됩니다

같은 키는 "사용자 구분값(기본: 로그인 이름) + 메서드 + 키 값"을 합쳐 해시한 것으로 비교합니다.

- **처음 보는 키**: 처리하고 반환값을 JSON 으로 보관합니다.
- **같은 키, 같은 내용, 처리 끝남**: 처리하지 않고 보관한 반환값을 그대로 돌려줍니다. 내용이 같은지는 인자 JSON 의 SHA-256 으로 봅니다.
- **같은 키, 다른 내용**: 422
- **같은 키, 아직 처리 중**: 409
- **같은 키, 응답이 너무 커서 보관 못 함**: 409. 처리는 됐고 업무 코드는 다시 돌지 않습니다(`max-response-bytes`).
- **키 머리글 없음**: `missing-key=REJECT` 면 400, `ALLOW` 면 보호 없이 처리합니다.
- **키 모양이 잘못됨**: 400 (128자 초과, 허용 문자 밖)
- **업무 코드가 예외를 던짐**: 기록을 지워 같은 키로 다시 할 수 있습니다. 예외는 그대로 전달합니다.
- **보관 시간(`ttl`)이 지남**: 새 요청으로 처리합니다.
- **처리 중 서버가 죽음**: `lock-timeout` 이 지나면 다른 시도가 이어받습니다.
- **키는 같고 사용자가 다름**: 섞이지 않고 각자 처리합니다.

## 로그

slf4j 로 남깁니다. `record=` 는 보관소 기본 키(해시)의 앞 12자라서, JDBC 표에서 `idem_key LIKE '앞12자%'` 로 그 기록을 찾을 수 있습니다.

| 수준 | 문장 | 뜻 |
|---|---|---|
| ERROR | `result not recorded` | 업무는 **끝났는데** 완료를 못 적음. 잠금 시간이 지난 뒤 다시 보내면 또 돕니다 |
| ERROR | `store unavailable` | 보관소 오류. 업무는 **돌지 않음** |
| ERROR | `stored response unreadable` | 보관한 응답을 되살리지 못함(반환 형식을 바꿔 배포했을 때 등) |
| WARN | `work outlived its lock`, `result dropped` | 업무가 `lock-timeout` 보다 오래 걸림. 두 번째 줄까지 있으면 다른 시도가 이미 이어받았거나 기록이 지워진 것 |
| INFO | `expired record cleared` | 만료된 기록을 지우고 업무를 다시 돌림. `ttl` 이 지났거나, 앞 시도가 느리거나 죽은 것 |
| WARN | `response not kept` | 응답을 보관하지 못함. 뒤에 오는 409 의 까닭 |
| WARN | `work failed` | 업무 예외. `retryAllowed` 가 같은 키로 언제 다시 되는지 |
| WARN / INFO | `refused` 422 / 400·409, `replayed` | 거절한 까닭(`reason=`)과 저장된 응답을 다시 준 것 |

클라이언트가 보낸 키, 사용자, 요청·응답 본문, 예외 메시지는 남기지 않습니다. 업무 예외는 그대로 다시 던지므로 스택은 앱이 남겨야 합니다. 시작할 때 어느 보관소를 쓰는지 한 줄 남깁니다(메모리면 서버 여러 대·재시작을 막지 못한다고 적음).

## 이렇게 정한 이유

- **업무 번호에 고유 제약만 걸기(주문번호 등)**: 가장 확실하지만 "같은 요청을 다시 보냈다"와 "다른 요청이 우연히 같은 값"을 구별하지 못하고, 이미 처리된 응답을 돌려줄 수도 없습니다. 이 방식은 키와 요청 내용을 함께 봐서 둘을 구분하고(422), 같은 응답을 돌려줍니다.
- **서블릿 필터에서 응답 본문을 통째로 캐시**: 모든 엔드포인트에 적용되고 본문 바이트를 그대로 재생할 수 있지만, 메서드 단위로 켜고 끌 수 없고 처리 도중 예외로 키를 풀어 주는 판단도 어렵습니다. 여기서는 메서드에 붙이는 애너테이션(AOP)으로 범위를 좁혔고, 대신 상태 코드·응답 머리글은 보관하지 않고 반환값만 보관합니다.
- **Redis `SETNX` 같은 외부 저장소**: 서버가 여러 대일 때 좋은 선택이지만 운영 부품이 늘어납니다. 보관소를 인터페이스로 두어 필요하면 직접 구현해 꽂을 수 있게 하고, 서버가 여러 대면 새 부품 없이 이미 있는 DB 를 쓰도록 `store: JDBC` 를 두었습니다(동시에 들어온 INSERT 중 하나만 기본 키 제약을 통과).

## 못 하는 것, 약한 곳

- **설정하지 않으면 메모리에 보관합니다.** 서버를 다시 켜거나 여러 대로 돌리면 같은 요청을 막지 못합니다. 이때는 `store: JDBC` 가 필요합니다.
- `ResponseEntity`(`HttpEntity`)와 비동기 반환(`CompletableFuture`, `Callable`, `DeferredResult`, `WebAsyncTask`)은 지원하지 않습니다(시작할 때가 아니라 호출 때 `IllegalStateException`). 상태 코드·머리글은 재현하지 않습니다. 반환 형식을 `Object` 로 적고 실제로는 `ResponseEntity` 나 비동기 값을 돌려주면 처리 완료만 기록되어, 다시 보낸 요청은 409 를 받습니다(비동기 일이 나중에 실패해도 그렇습니다). 스트리밍 반환(`StreamingResponseBody`, `SseEmitter`)과 Reactor 형식은 막아 주지 않으니 쓰지 마세요.
- 서블릿 기반만 됩니다(WebFlux 아님). 같은 객체 안에서 자기 메서드를 부르는 호출은 AOP 를 거치지 않아 보호되지 않습니다.
- 기본 사용자 구분값은 로그인 이름입니다. 로그인이 없으면 모든 요청이 같은 구분값을 쓰므로, 서로 다른 클라이언트가 같은 키를 우연히 쓰면 섞입니다. 이때는 `ScopeResolver` 를 직접 등록해야 합니다.
- **업무가 `lock-timeout`(기본 60초)보다 오래 걸리면 두 번 돌 수 있습니다.** 서버가 죽은 것과 느린 것을 구별하지 못해, 시간이 지나면 다음 시도가 이어받습니다. `lock-timeout` 은 가장 느린 업무보다 길게 잡아야 합니다.
- 보관소가 큰 응답을 거절하면(MySQL 의 `TEXT` 는 64KB) 응답 없이 처리 완료만 남기고, 다시 보낸 요청은 409 를 받습니다.
- 업무 코드가 끝난 뒤 그 완료 기록까지 실패하면(DB 장애 등) 그 키는 `lock-timeout` 동안 409 로 막히고, 그 뒤 같은 키로 다시 보내면 업무가 한 번 더 돕니다. 절대로 두 번 되면 안 되는 일은 업무 표의 고유 제약도 함께 두어야 합니다.
- 인자 비교는 JSON(속성·Map 키 정렬)을 해시한 것입니다. JSON 으로 표현되지 않는 인자는 쓸 수 없고, 순서가 의미 없는 컬렉션(Set 등)은 같은 내용이라도 다르게 보일 수 있습니다.
- 만료된 기록은 키별로 다시 쓸 때만 지워집니다. JDBC 표 전체 정리는 `JdbcIdempotencyStore#purgeExpired` 를 스케줄러에서 불러야 합니다(메모리 판은 가끔 스스로 정리).
- JDBC 보관소는 문장마다 자동 커밋입니다. 업무 트랜잭션 안에서 부르지 않도록 AOP 우선순위를 높게 잡았습니다. 표 만들기(`initialize-schema`)는 H2 로만 확인했고, PostgreSQL·MySQL 은 문장이 맞을 것으로 보지만 실행해 보지 않았습니다.
- 처음 반환값을 JSON 그대로 `ttl`(기본 24시간) 동안 보관합니다. 반환값에 개인정보가 있으면 그 표도 같은 수준으로 보호하거나 `ttl` 을 줄여야 합니다.

## 테스트

`mvn -B verify` (Java 21). 총 57개.

- 보관소 계약 8개를 메모리·H2(JDBC) 두 구현에 같이 돌림: 시작/처리 중/내용 불일치, 완료 뒤 재생, 응답 없는 완료, 소유자만 해제, 완료 기록은 해제로 안 지워짐, 만료된 잠금 이어받기와 늦은 옛 시도 무시, 만료, 24개 스레드 동시 시작 중 하나만 성공.
- 요청 처리 15개를 두 구현에 같이 돌림: 같은 요청 한 번만 처리, 다른 내용 422, 다른 키, 다른 사용자 같은 키, **32개 스레드가 같은 요청을 동시에 보내도 업무 코드가 정확히 한 번**, 예외 뒤 재시도, 만료, 큰 응답(200KB 재생)과 한도 초과, 키 없음·잘못된 키, ResponseEntity·비동기 반환 거절, 보관소가 큰 응답을 거절할 때.
- 실제 HTTP 서버를 띄워 보는 4개: 같은 요청의 본문이 같고 한 번만 처리, 422, 400, 처리 중 409 와 `lock-timeout` 을 넘긴 업무가 두 번 도는 한계.
- 로그 6개: 거절·재생·실패·기록 실패·보관 못 한 응답·잠금을 넘긴 업무가 구분되는지, 키·사용자·본문·예외 메시지가 없는지.
- 실제 Boot 자동 설정 경로(imports 파일 → AOP → JDBC 보관소)가 이어지는지 보는 테스트 1개.
