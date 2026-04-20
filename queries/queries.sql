-- ============================================================
-- event-log-pipeline 분석 쿼리 모음 (Q1-Q7)
--
-- 실행 방법:
--   docker compose exec postgres psql -U postgres -d events -f /queries/queries.sql
--   또는 각 쿼리를 psql 에 개별 실행
--
-- 시간 범위: 최근 7일 (기본). 다른 범위가 필요하면 INTERVAL 값 조정.
-- ============================================================


-- ============================================================
-- Q1. 이벤트 타입별 횟수 (요구사항 필수)
--   목적: 어떤 이벤트가 얼마나 많이 발생했는지 확인
--   기대 분포: page_view 70% / class_view 20% / payment_completed 5% / error 5%
-- ============================================================
\echo '--- Q1. 이벤트 타입별 횟수 (최근 7일) ---'

SELECT event_type,
       COUNT(*) AS cnt
FROM events
WHERE occurred_at >= NOW() - INTERVAL '7 days'
GROUP BY event_type
ORDER BY cnt DESC;


-- ============================================================
-- Q2. 유저별 Top 활성도 (요구사항 필수)
--   목적: 가장 활발한 상위 10명 식별
--   비고: 비로그인 이벤트(page_view NULL)는 집계 대상 제외
-- ============================================================
\echo ''
\echo '--- Q2. Top 10 활성 유저 (최근 7일) ---'

SELECT user_id,
       COUNT(*) AS event_count
FROM events
WHERE user_id IS NOT NULL
  AND occurred_at >= NOW() - INTERVAL '7 days'
GROUP BY user_id
ORDER BY event_count DESC
LIMIT 10;


-- ============================================================
-- Q3. 시간대별 이벤트 추이 (요구사항 필수)
--   목적: 시계열로 본 이벤트 패턴. 피크 시간대·이상 징후 탐지
--   시각화: Grafana 의 Time series 패널에서 메인으로 사용
-- ============================================================
\echo ''
\echo '--- Q3. 시간대별 이벤트 추이 (최근 24시간, 타입별) ---'

SELECT date_trunc('hour', occurred_at) AS hour,
       event_type,
       COUNT(*)                         AS cnt
FROM events
WHERE occurred_at >= NOW() - INTERVAL '24 hours'
GROUP BY hour, event_type
ORDER BY hour, event_type;


-- ============================================================
-- Q4. 에러 이벤트 비율 (요구사항 필수)
--   목적: 전체 대비 에러 비중. 서비스 품질 지표
--   기대: 전체의 ~5% (생성기 기본 분포)
-- ============================================================
\echo ''
\echo '--- Q4. 에러 이벤트 비율 (최근 7일) ---'

SELECT ROUND(
         100.0 * COUNT(*) FILTER (WHERE event_type = 'error')::numeric
         / NULLIF(COUNT(*), 0),
         2
       ) AS error_rate_pct,
       COUNT(*) FILTER (WHERE event_type = 'error') AS error_cnt,
       COUNT(*)                                      AS total_cnt
FROM events
WHERE occurred_at >= NOW() - INTERVAL '7 days';


-- ============================================================
-- Q5. 사이트별 Funnel 전환율 (엣지 — 멀티테넌트 + funnel)
--   목적: 사이트별로 page_view → class_view → payment 전환율 측정
--   근거: 라이브클래스는 호스팅형 플랫폼이라 사이트별 성과 분석이 핵심
--   쿼리 기법: CTE + FILTER 로 단일 스캔에서 여러 집계 동시 수행
-- ============================================================
\echo ''
\echo '--- Q5. 사이트별 Funnel 전환율 (최근 7일) ---'

WITH funnel AS (
  SELECT site_id,
         COUNT(*) FILTER (WHERE event_type = 'page_view')          AS pv,
         COUNT(*) FILTER (WHERE event_type = 'class_view')         AS cv,
         COUNT(*) FILTER (WHERE event_type = 'payment_completed')  AS pay
  FROM events
  WHERE occurred_at >= NOW() - INTERVAL '7 days'
  GROUP BY site_id
)
SELECT site_id,
       pv, cv, pay,
       ROUND(100.0 * cv  / NULLIF(pv, 0), 2) AS pv_to_cv_pct,
       ROUND(100.0 * pay / NULLIF(cv, 0), 2) AS cv_to_pay_pct
FROM funnel
ORDER BY pay DESC;


-- ============================================================
-- Q6. 쿠폰 할인 효과 (엣지 — JSONB 추출 + 비즈니스 질문)
--   목적: 쿠폰 유무에 따른 주문 건수 · 평균 금액 · 평균 할인액
--   쿼리 기법: payload JSONB 에서 coupon_code, amount, original_price 추출
-- ============================================================
\echo ''
\echo '--- Q6. 쿠폰 할인 효과 (최근 7일) ---'

SELECT CASE
         WHEN payload->>'coupon_code' IS NOT NULL THEN 'with_coupon'
         ELSE 'no_coupon'
       END AS coupon_used,
       COUNT(*)                                                 AS orders,
       ROUND(AVG((payload->>'amount')::numeric), 0)             AS avg_amount,
       ROUND(AVG(
               (payload->>'original_price')::numeric
               - (payload->>'amount')::numeric
             ), 0)                                              AS avg_discount
FROM events
WHERE event_type = 'payment_completed'
  AND occurred_at >= NOW() - INTERVAL '7 days'
GROUP BY coupon_used
ORDER BY coupon_used;


-- ============================================================
-- Q7. occurred_at vs received_at 지연 분포 (엣지 — 운영 건전성)
--   목적: 이벤트가 실시간으로 들어오는지, 지연되는지, 벌크 업로드 되는지 분포 확인
--   기대: normal 90% / delayed 8% / bulk 2% (생성기의 지연 시뮬 분포와 일치)
--   해석: bulk 가 비정상적으로 많으면 클라이언트 오프라인 또는 집계 지연 의심
-- ============================================================
\echo ''
\echo '--- Q7. 지연 분포 (occurred_at vs received_at, 최근 7일) ---'

WITH t AS (
  SELECT CASE
           WHEN received_at - occurred_at < INTERVAL '5 seconds' THEN 'normal'
           WHEN received_at - occurred_at < INTERVAL '1 hour'    THEN 'delayed'
           ELSE 'bulk'
         END AS delay_category,
         COUNT(*)                                                           AS cnt,
         ROUND(AVG(EXTRACT(EPOCH FROM (received_at - occurred_at)))::numeric, 2)
           AS avg_lag_seconds
  FROM events
  WHERE occurred_at >= NOW() - INTERVAL '7 days'
  GROUP BY 1
)
SELECT delay_category, cnt, avg_lag_seconds FROM t
ORDER BY CASE delay_category
           WHEN 'normal'  THEN 1
           WHEN 'delayed' THEN 2
           WHEN 'bulk'    THEN 3
         END;
