-- 라이브클래스 플랫폼 이벤트 로그 파이프라인
-- 하이브리드 스키마: 공통 필드는 명시적 컬럼, 타입별 특화 속성은 payload JSONB
-- (Snowplow, GA4, Segment 등 이벤트 로그 저장 표준 구조 참고)

CREATE TABLE IF NOT EXISTS events (
    event_id    BIGSERIAL     PRIMARY KEY,                            -- 내부 순번
    event_uuid  UUID          NOT NULL UNIQUE,                        -- 클라이언트 부여, 멱등성 키
    event_type  VARCHAR(32)   NOT NULL CHECK (event_type IN (
                                  'page_view', 'class_view', 'payment_completed', 'error'
                              )),
    user_id     BIGINT,                                               -- nullable (비로그인 page_view)
    site_id     BIGINT        NOT NULL,                               -- 멀티테넌트 (라이브클래스 호스팅 구조)
    class_id    BIGINT,                                               -- nullable (class_view/payment만)
    occurred_at TIMESTAMPTZ   NOT NULL,                               -- 실제 발생 시각 (분석 기준)
    received_at TIMESTAMPTZ   NOT NULL,                               -- 서버 수신 시각 (운영 기준)
    payload     JSONB         NOT NULL                                -- 타입별 특화 속성
);

-- 쿼리 패턴 기반 인덱스 (Q1-Q7 역설계)
CREATE INDEX IF NOT EXISTS idx_events_site_time
    ON events (site_id, occurred_at DESC);

CREATE INDEX IF NOT EXISTS idx_events_type_time
    ON events (event_type, occurred_at DESC);

CREATE INDEX IF NOT EXISTS idx_events_user
    ON events (user_id) WHERE user_id IS NOT NULL;
