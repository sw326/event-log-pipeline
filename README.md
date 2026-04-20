# event-log-pipeline

라이브클래스 플랫폼/데이터 엔지니어링 과제. 이벤트 생성기 → PostgreSQL → Grafana 로 이어지는 작은 파이프라인. 단순 스크립트가 아니라 라이브클래스처럼 **멀티테넌트 호스팅 플랫폼** 의 분석 인프라 축소판을 가정하고 설계.

**핵심**: `docker compose up -d --build` 한 번으로 DB 스키마 · 생성기 · Grafana 대시보드까지 전부 기동.

---

## 요구사항 커버리지

| # | 요구사항 | 위치 |
|---|---------|------|
| 1 | 이벤트 생성기 (Java, 2종 이상) | `generator/` — 4종 (page_view / class_view / payment_completed / error) |
| 2 | 필드 구분 저장 | `db/init.sql` — 공통 컬럼 + payload JSONB 하이브리드 (스키마 섹션 참고) |
| 3 | 분석 쿼리 2개 이상 | `queries/queries.sql` — Q1-Q7 (필수 4 + 엣지 3) |
| 4 | `docker compose up` 자동화 | `docker-compose.yml` — healthcheck + init.sql / provisioning 자동 로드 |
| 5 | 시각화 | `docs/dashboard.png` + `grafana/provisioning/` |
| 선택 B | AWS 아키텍처 | `docs/aws-architecture.md` — Mermaid 다이어그램 + Hot/Cold 분리 설계 |

---

## 실행 방법

```bash
# 1. 전체 기동
docker compose up -d --build

# 2. 진행 상황 확인 (백필 24,000건 적재 후 실시간 20 eps 루프)
docker compose logs -f generator
# [backfill] done inserted=24000 skipped=0
# [realtime] started at 20 eps

# 3. Grafana 접속 (로그인 없이 바로 대시보드)
# http://localhost:3000 → Dashboards → Event Log Pipeline

# 4. 분석 쿼리 7개 실행
docker compose exec postgres psql -U postgres -d events -f /queries/queries.sql
# Windows Git Bash 사용 시: MSYS_NO_PATHCONV=1 prefix 필요
#   MSYS_NO_PATHCONV=1 docker compose exec ...

# 5. 정리
docker compose down -v     # 볼륨까지 삭제 (초기화)
```

**환경변수** (docker-compose.yml 에서 override)

| 변수 | 기본값 | 설명 |
|------|-------|------|
| `EVENTS_PER_SECOND` | 20 | 실시간 루프 초당 이벤트 |
| `SITE_COUNT` | 5 | 멀티테넌트 사이트 수 |
| `USER_COUNT` | 200 | 유저 풀 크기 |
| `CLASS_COUNT` | 50 | 클래스 풀 크기 |
| `BACKFILL_HOURS` | 48 | 시작 시 선 적재 과거 시간 |
| `BACKFILL_EVENTS_PER_HOUR` | 500 | 백필 밀도 |

---

## 아키텍처

```
┌────────────────────┐   INSERT    ┌───────────────────┐   SELECT    ┌──────────────┐
│ generator (Java)   │ ──────────▶ │ postgres 16       │ ◀────────── │ grafana      │
│                    │             │                   │             │              │
│ 백필 24,000건 선적재│             │ events 테이블      │             │ 7개 패널      │
│ 실시간 20 eps 루프  │             │  + JSONB payload  │             │ (프로비저닝)   │
│                    │             │  + 복합 인덱스 3개 │             │              │
└────────────────────┘             └───────────────────┘             └──────────────┘
         3개 컨테이너, docker-compose 로 orchestration, healthcheck 로 DB 준비 대기
```

---

## 스키마

```sql
events (
  event_id     BIGSERIAL     PRIMARY KEY,     -- 내부 순번
  event_uuid   UUID          UNIQUE NOT NULL, -- 클라이언트 부여, 멱등성 키
  event_type   VARCHAR(32)   NOT NULL CHECK (event_type IN (...)),
  user_id      BIGINT,                        -- nullable (비로그인 page_view)
  site_id      BIGINT        NOT NULL,        -- 멀티테넌트
  class_id     BIGINT,                        -- nullable (class_view/payment만)
  occurred_at  TIMESTAMPTZ   NOT NULL,        -- 실제 발생 시각
  received_at  TIMESTAMPTZ   NOT NULL,        -- 서버 수신 시각
  payload      JSONB         NOT NULL         -- 타입별 특화 속성
)
```

**공통 컬럼 + payload JSONB 하이브리드.** Snowplow / GA4 BigQuery export / Segment tracks 테이블이 모두 같은 패턴. 요구사항 "JSON 통째로 저장 X, 필드 구분" 을 이 해석으로 풀이 — 핵심 필터/집계 축(event_type, user_id, site_id, class_id, occurred_at)은 컬럼 승격, 타입별 가변 속성만 payload JSONB.

**인덱스 3개** (쿼리 패턴 역설계)
- `(site_id, occurred_at DESC)` — 사이트별 시간 범위 조회 (funnel 쿼리 핵심)
- `(event_type, occurred_at DESC)` — 타입별 집계
- `(user_id) WHERE user_id IS NOT NULL` — 부분 인덱스로 크기 절약

---

## 이벤트 타입 4종과 분포

| 타입 | 비율 | AARRR 단계 | payload 주요 필드 |
|------|------|------------|-------------------|
| `page_view` | 70% | Acquisition | page_path, referrer, device_type, session_id |
| `class_view` | 20% | Engagement | class_category, class_price |
| `payment_completed` | 5% | Revenue | amount, currency, payment_method, coupon_code, original_price |
| `error` | 5% | Quality | error_code, error_message, http_status, page_path |

균등 분포 대신 현실 funnel 형태로 의도 설계. Q5 (funnel 전환율) 가 의미 있는 숫자를 내도록 유도.

---

## 분석 쿼리 (queries/queries.sql)

| # | 쿼리 | 요구 | 엣지 |
|---|------|------|------|
| Q1 | 이벤트 타입별 횟수 | ✓ 필수 | |
| Q2 | Top 10 활성 유저 | ✓ 필수 | |
| Q3 | 시간대별 이벤트 추이 (타입별) | ✓ 필수 | Grafana Time series 메인 |
| Q4 | 에러 비율 | ✓ 필수 | |
| Q5 | 사이트별 funnel 전환율 | | 멀티테넌트 + CTE + FILTER |
| Q6 | 쿠폰 할인 효과 | | JSONB 추출 (`payload->>'coupon_code'`) |
| Q7 | occurred_at vs received_at 지연 분포 | | 운영 건전성 지표 |

### Grafana 대시보드 스크린샷

![dashboard](docs/dashboard.png)

- **Q3 시간대별 추이**: 백필 48시간치 + 실시간 누적. 이벤트 타입별로 자연스러운 추이
- **Q4 에러 비율 5.02%**: 생성기 의도 분포 5% 와 일치
- **Q7 지연 분포**: normal ≈ 90% / delayed ≈ 8% / bulk ≈ 2% — 지연 시뮬레이션 분포 검증

---

## 구현 중 고민한 점

### 스키마 해석
`events(id, data JSONB)` 로 모든 필드를 JSON 한 덩어리에 넣으면 쿼리·인덱스 불가. 핵심 필터/집계 축은 컬럼으로 승격, 타입별 가변 속성만 payload JSONB 로 유지. Snowplow canonical event model 과 동일 패턴.

### 멀티테넌트 구조
라이브클래스는 개별 강사가 자기 사이트를 호스팅하는 구조. 여러 `site_id` 가 공존하므로 스키마 필수 키로 포함. 의식하지 않으면 Q5 같은 사이트별 funnel 분석 불가. 요구사항 명시는 없으나 서비스 구조에서 도출.

### occurred_at / received_at
클라이언트 발생 시각과 서버 수신 시각은 실무에서 일치하지 않음. 모바일 오프라인 상태에서 누적된 이벤트가 한꺼번에 업로드되면 수일 차. 분석은 "언제 일어났나", 운영 대시보드는 "언제 들어왔나" 기준이라 두 시각 모두 저장. 생성기 지연 분포: 정상 90% / 지연 8% / 벌크 2%. Q7 이 분포 검증.

초기에 `received = occurred + delay` 로 짰다가 벌크 케이스에서 `received_at` 이 미래로 찍히는 문제 발생. 벌크는 "과거 발생, 현재 수신" 이므로 `occurred = now - 1~7일, received = now` 로 재정의.

### 멱등성
payload 에 `class_price` 같은 스냅샷을 넣는 순간 이벤트가 곧 집계 단위. 중복 insert = 집계 왜곡 직결. 클라이언트가 `event_uuid` 부여, DB 는 UNIQUE 제약 + `ON CONFLICT (event_uuid) DO NOTHING`. 네트워크 재시도로 같은 UUID 가 들어와도 자동 거절.

### 프레임워크 선택
이벤트 생성기는 배치 루프라 톰캣·DI 불필요. Spring Boot 의 서블릿 컨테이너·오토컨피그 비용이 이 과제 목적엔 기여하지 않음. Plain Java + HikariCP 조합으로 이미지 크기·기동 시간 모두 절약. 연결 풀(HikariCP) 은 실무 패턴 유지.

### DB 부팅 타이밍
`depends_on` 만으로는 "컨테이너 시작" 만 보장, "DB 쿼리 준비" 는 별개. 세 층 안전망:
1. postgres healthcheck (`pg_isready`)
2. generator 의 `depends_on: condition: service_healthy`
3. Main.java 의 `connectWithRetry(30회, 2초)` — healthcheck 경계 케이스 대비

### 시각화 도구 선택
Grafana 채택. 주요 이점:
- provisioning 파일(datasource + dashboard JSON) 자동 로드 → 브라우저 접속 즉시 대시보드 표시
- 대시보드 JSON 이 git 에 커밋 가능 → 인프라 as code, 변경 이력 추적
- 시계열·heatmap 등 시간 축 시각화 강점 (Q3·Q7 과 잘 매칭)

구현 중 **Grafana 11 에서 PostgreSQL 데이터소스의 `database` 필드가 `jsonData.database` 로 이동** 한 변경사항 때문에 `No data` 오류 한참 발생. 구 스펙으로 쓰면 "no default database" 에러 반환. 새 스펙 적용 + 볼륨 리셋으로 해결.

### 백필 모드
실시간 루프만으로는 `occurred_at` 이 최근 몇 초에 몰림. 시간대별 추이 그래프가 수직선. 시작 시 과거 48시간치 24,000건 선 적재로 해결. 백필 `received_at` 도 실시간 분포(90/8/2) 따르게 조정 → Q7 지연 쿼리에 자연스럽게 섞임.

---

## 한계와 감수한 것

- **테스트 전략**. 단위 테스트 대신 Q1(타입 분포) / Q7(지연 분포) 쿼리로 실분포 사후 검증. 생성기가 의도대로 동작하는지를 DB 에 쌓인 실제 데이터로 확인. 과제 스코프에서는 이쪽이 단위 테스트보다 실효적이라 판단
- **20 eps 스코프**. 10배 이상 확장 시 배치 INSERT + HikariCP `cachePrepStmts=true` 필요. 현재 트래픽에서는 YAGNI
- **DB 비밀번호 하드코딩** (`postgres`). 로컬 docker-compose 편의 목적. 운영은 Secrets Manager 경유 가정
- **멱등성 시뮬 한계**. 2% 재전송은 단일 프로세스 중복 수준. 분산 환경 race condition 은 UNIQUE + UUID 설계로 대응

---

## 프로덕션 확장 — AWS 아키텍처

단일 머신 docker-compose 기준을 실제 라이브클래스 규모로 확장할 때 설계는 `docs/aws-architecture.md` 에 별도 정리. 핵심은 **현재 스키마와 쿼리가 그대로 이식 가능**.

- RDS PostgreSQL (Hot, 최근 30일) + S3 Parquet (Cold, 영구)
- Kinesis + Firehose 로 수집 · 버퍼링
- Athena 가 S3 를 ANSI SQL 로 직접 쿼리 (현재 쿼리 거의 그대로 유효)
- QuickSight (BI) + Grafana (운영 모니터링) 역할 분리

---

## 프로젝트 구조

```
event-log-pipeline/
├── README.md
├── docker-compose.yml
├── db/
│   └── init.sql                  # 스키마 + 인덱스, 컨테이너 첫 기동 시 자동 실행
├── queries/
│   └── queries.sql               # Q1-Q7 분석 쿼리 (주석 포함)
├── generator/
│   ├── Dockerfile                # 멀티스테이지 (gradle build → jre-alpine)
│   ├── build.gradle
│   ├── settings.gradle
│   └── src/main/java/io/github/sw326/eventlog/
│       ├── Main.java             # 엔트리 — 연결 재시도 + 백필 + 실시간 루프
│       ├── Config.java           # 환경변수 로더 (record + fromEnv)
│       ├── DbPool.java           # HikariCP 래퍼 (AutoCloseable)
│       ├── EventGenerator.java   # 분포 기반 이벤트 생성
│       ├── EventWriter.java      # JDBC INSERT + ON CONFLICT DO NOTHING
│       └── model/
│           ├── Event.java        # record, 불변 DTO
│           └── EventType.java    # enum (DB 문자열 매핑)
├── grafana/
│   └── provisioning/
│       ├── datasources/postgres.yaml
│       └── dashboards/
│           ├── dashboard.yaml
│           └── events-dashboard.json
└── docs/
    ├── requirements.md
    └── aws-architecture.md       # 프로덕션 확장 설계
```

---

## 기술 스택

Java 21 · PostgreSQL 16 · Grafana 11 · HikariCP · Jackson · Gradle · Docker Compose

---

## References

- Snowplow Canonical Event Model — https://docs.snowplow.io/docs/fundamentals/canonical-event/
- GA4 BigQuery Export Schema — https://support.google.com/analytics/answer/7029846
- Segment `tracks` Table Spec — https://segment.com/docs/connections/storage/warehouses/schema/#tracks
- Amplitude Event & Property Naming — https://amplitude.com/docs/data/amplitude-data-management/event-and-property-naming
- AARRR Framework (Dave McClure, Pirate Metrics) — https://www.startuparchive.org/p/dave-mcclure-explains-the-aarrr-startup-metrics-framework
- PostgreSQL JSONB Indexing — https://www.postgresql.org/docs/current/datatype-json.html#JSON-INDEXING
- Grafana Provisioning — https://grafana.com/docs/grafana/latest/administration/provisioning/
