package io.github.sw326.eventlog;

import io.github.sw326.eventlog.model.Event;
import io.github.sw326.eventlog.model.EventType;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

public class EventGenerator {

    private final Config config;
    private final Random random;
    private Event lastEvent;

    public EventGenerator(Config config, Random random) {
        this.config = config;
        this.random = random;
    }

    /**
     * 이벤트 한 건 생성.
     * 2% 확률로 직전 이벤트 그대로 재반환 — 멱등성(event_uuid UNIQUE + ON CONFLICT)
     * 동작을 검증하기 위한 동일 UUID 재전송 시뮬레이션. DB 가 자동 거절.
     * 실제 네트워크 재시도라면 received_at 이 갱신되지만, 여기서는 UNIQUE 제약에
     * 의한 중복 거절만 관찰하는 것이 목적이라 원본 객체를 그대로 반환.
     */
    public Event next() {
        if (lastEvent != null && random.nextDouble() < 0.02) {
            return lastEvent;
        }
        Event fresh = build();
        lastEvent = fresh;
        return fresh;
    }

    /**
     * 백필용: 지정된 과거 시각에 발생한 이벤트 생성.
     * received_at 은 실시간 루프와 동일한 90/8/2 지연 분포를 적용 (단 미래 시각은 now 로 캡).
     * 모두 received=now 로 박으면 Q7 지연 분포가 백필량에 좌우돼 'bulk' 로 쏠림.
     */
    public Event backfill(Instant occurredAt) {
        EventType type = pickType();
        Long userId = pickUserId(type);
        Long classId = pickClassId(type);
        long siteId = 1 + random.nextInt(config.siteCount());
        Map<String, Object> payload = buildPayload(type);
        Instant received = pickBackfillReceivedAt(occurredAt);
        return new Event(UUID.randomUUID(), type, userId, siteId,
                classId, occurredAt, received, payload);
    }

    // 주의: 백필 시간 창(BACKFILL_HOURS, 기본 48h)보다 벌크 지연(1-7일)이 크면
    // 벌크 케이스의 상당수가 "now 로 캡" 되어 실측 lag 이 줄어듦 → Q7 에서 bulk 대신
    // delayed 로 분류될 수 있음. 벌크 2% 의 온전한 관측은 실시간 루프에서 이뤄짐.
    private Instant pickBackfillReceivedAt(Instant occurred) {
        Instant now = Instant.now();
        double r = random.nextDouble();
        Duration delay;
        if (r < 0.90) {
            delay = Duration.ofMillis(random.nextInt(2000));            // 정상 0-2초
        } else if (r < 0.98) {
            delay = Duration.ofMinutes(10 + random.nextInt(50));        // 지연 10-60분
        } else {
            delay = Duration.ofDays(1 + random.nextInt(6));             // 벌크 1-7일
        }
        Instant tentative = occurred.plus(delay);
        return tentative.isAfter(now) ? now : tentative;
    }

    private Event build() {
        EventType type = pickType();
        EventTimes times = pickTimes();
        Long userId = pickUserId(type);
        Long classId = pickClassId(type);
        long siteId = 1 + random.nextInt(config.siteCount());
        Map<String, Object> payload = buildPayload(type);
        return new Event(UUID.randomUUID(), type, userId, siteId,
                classId, times.occurred(), times.received(), payload);
    }

    // 타입별 분포 — funnel 이 자연스럽게 형성되도록
    private EventType pickType() {
        double r = random.nextDouble();
        if (r < 0.70)
            return EventType.PAGE_VIEW; // 70%
        if (r < 0.90)
            return EventType.CLASS_VIEW; // 20%
        if (r < 0.95)
            return EventType.PAYMENT_COMPLETED; // 5%
        return EventType.ERROR; // 5%
    }

    // 시점 분포 — received_at 엣지 시뮬
    // 정상(90%): 발생 최근 0~5초, 수신은 발생 직후 0~2초 (실시간 트래픽)
    // 지연(8%) : 발생 10~60분 전, 수신은 지금 (네트워크 지연 후 도달)
    // 벌크(2%) : 발생 1~7일 전,  수신은 지금 (오프라인 후 일괄 업로드)
    private EventTimes pickTimes() {
        Instant now = Instant.now();
        double r = random.nextDouble();
        if (r < 0.90) {
            Instant occurred = now.minusMillis(random.nextInt(5000));
            Instant received = occurred.plusMillis(random.nextInt(2000));
            return new EventTimes(occurred, received);
        }
        if (r < 0.98) {
            Instant occurred = now.minus(Duration.ofMinutes(10 + random.nextInt(50)));
            return new EventTimes(occurred, now);
        }
        Instant occurred = now.minus(Duration.ofDays(1 + random.nextInt(6)));
        return new EventTimes(occurred, now);
    }

    private record EventTimes(Instant occurred, Instant received) {}

    private Long pickUserId(EventType type) {
        // page_view 의 30% 는 비로그인 (user_id NULL)
        if (type == EventType.PAGE_VIEW && random.nextDouble() < 0.30) {
            return null;
        }
        return 1L + random.nextInt(config.userCount());
    }

    private Long pickClassId(EventType type) {
        // class_view / payment_completed 에만 class_id 부여
        if (type != EventType.CLASS_VIEW && type != EventType.PAYMENT_COMPLETED) {
            return null;
        }
        return 1L + random.nextInt(config.classCount());
    }

    private Map<String, Object> buildPayload(EventType type) {
        return switch (type) {
            case PAGE_VIEW -> pageViewPayload();
            case CLASS_VIEW -> classViewPayload();
            case PAYMENT_COMPLETED -> paymentPayload();
            case ERROR -> errorPayload();
        };
    }

    // ---- payload 빌더들 ----

    private static final String[] PAGE_PATHS = { "/", "/classes",
            "/classes/123", "/about", "/search" };
    private static final String[] REFERRERS = { "https://google.com",
            "https://naver.com", null, "https://instagram.com" };
    private static final String[] DEVICES = { "mobile", "desktop",
            "tablet" };

    private Map<String, Object> pageViewPayload() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("page_path",
                PAGE_PATHS[random.nextInt(PAGE_PATHS.length)]);
        String ref = REFERRERS[random.nextInt(REFERRERS.length)];
        if (ref != null)
            p.put("referrer", ref);
        p.put("device_type", DEVICES[random.nextInt(DEVICES.length)]);
        p.put("session_id", "sess_" +
                UUID.randomUUID().toString().substring(0, 8));
        return p;
    }

    private static final String[] CATEGORIES = { "programming", "design",
            "business", "marketing", "language" };

    private Map<String, Object> classViewPayload() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("class_category",
                CATEGORIES[random.nextInt(CATEGORIES.length)]);
        p.put("class_price", 10000 + random.nextInt(190) * 1000);
        // 10,000 ~ 199,000
        return p;
    }

    private static final String[] METHODS = { "card", "kakaopay", "toss",
            "bank" };
    private static final String[] COUPONS = { null, null, null,
            "WELCOME10", "SUMMER20" }; // 40% null

    private Map<String, Object> paymentPayload() {
        int originalPrice = 10000 + random.nextInt(190) * 1000;
        String coupon = COUPONS[random.nextInt(COUPONS.length)];
        int amount = (coupon == null) ? originalPrice : (int) (originalPrice * 0.9);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("amount", amount);
        p.put("currency", "KRW");
        p.put("payment_method", METHODS[random.nextInt(METHODS.length)]);
        if (coupon != null)
            p.put("coupon_code", coupon);
        p.put("original_price", originalPrice);
        return p;
    }

    private static final String[] ERROR_CODES = { "E_PAYMENT_FAILED",
            "E_NETWORK", "E_AUTH", "E_VALIDATION", "E_INTERNAL" };
    private static final int[] HTTP_STATUSES = { 400, 401, 402, 500,
            502 };
    private static final String[] ERROR_PATHS = { "/classes/123",
            "/classes/99/checkout", "/api/payment" };

    private Map<String, Object> errorPayload() {
        Map<String, Object> p = new LinkedHashMap<>();
        String code = ERROR_CODES[random.nextInt(ERROR_CODES.length)];
        p.put("error_code", code);
        p.put("error_message", code + " occurred");
        p.put("http_status",
                HTTP_STATUSES[random.nextInt(HTTP_STATUSES.length)]);
        p.put("page_path",
                ERROR_PATHS[random.nextInt(ERROR_PATHS.length)]);
        return p;
    }
}