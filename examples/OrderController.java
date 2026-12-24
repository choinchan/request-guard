import io.github.choinchan.requestguard.Idempotent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

// 컴파일 대상이 아닌 사용 예. 클라이언트는 요청마다 "Idempotency-Key: 새로 만든 UUID" 머리글을 보낸다.
@RestController
class OrderController {

    record OrderRequest(String item, int qty) {}
    record Receipt(String id, String item, int qty) {}

    @PostMapping("/orders")
    @Idempotent
    Receipt place(@RequestBody OrderRequest request) {
        // 같은 키·같은 내용으로 다시 들어오면 이 본문은 실행되지 않고, 처음 반환한 Receipt 가 그대로 나간다.
        return new Receipt(java.util.UUID.randomUUID().toString(), request.item(), request.qty());
    }
}
