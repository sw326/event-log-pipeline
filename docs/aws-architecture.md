# AWS 아키텍처 — 프로덕션 규모 확장안

본 과제는 단일 머신 기준 docker-compose 파이프라인이다. 실제 라이브클래스 규모(여러 강사 사이트 × 수만 동시 방문자)로 확장할 때의 설계를 정리한다.

---

## 아키텍처 다이어그램

```mermaid
flowchart LR
    Client["Clients<br/>브라우저 · 모바일 앱"]

    subgraph Ingest["수집 레이어"]
        APIGW["API Gateway<br/>HTTPS 엔드포인트"]
        IngestL["Lambda<br/>검증 · UUID 부여"]
    end

    KDS["Kinesis Data Streams<br/>순서 보장 버퍼 · 샤드 확장"]

    subgraph Cold["분석 레이어 (Cold)"]
        KFH["Kinesis Firehose<br/>배치 변환"]
        S3["S3 (Parquet)<br/>파티션: site_id / 일자"]
        Athena["Athena<br/>ad-hoc SQL"]
        QS["QuickSight<br/>BI 대시보드"]
    end

    subgraph Hot["실시간 레이어 (Hot)"]
        ProcessL["Lambda<br/>실시간 집계 · 필터"]
        RDS["RDS PostgreSQL<br/>Multi-AZ · 최근 N일 보관"]
        Grafana["Grafana on ECS Fargate<br/>실시간 모니터링"]
    end

    subgraph Ops["운영"]
        CW["CloudWatch Logs · Metrics"]
        SNS["SNS<br/>알림"]
        SM["Secrets Manager<br/>DB 비밀번호"]
    end

    Client -->|HTTPS| APIGW
    APIGW --> IngestL
    IngestL --> KDS
    KDS --> KFH
    KDS --> ProcessL
    KFH --> S3
    S3 --> Athena
    Athena --> QS
    ProcessL --> RDS
    RDS --> Grafana
    IngestL -.메트릭.-> CW
    ProcessL -.메트릭.-> CW
    CW -->|임계값 초과| SNS
    SM -.IAM.-> ProcessL
    SM -.IAM.-> RDS
```

---

## 데이터 플로우

1. 클라이언트가 이벤트를 **API Gateway** 로 HTTPS POST
2. **Lambda (수집)** 에서 스키마 검증 + UUID 부여 (본 과제의 `event_uuid` 와 동일 역할)
3. **Kinesis Data Streams** 에 put_records. 순서는 같은 `site_id` 파티션 키 기준으로 보장
4. Kinesis 가 두 갈래로 fan-out:
   - **Firehose** 가 5분 또는 128MB 버퍼 단위로 Parquet 변환 후 **S3** 적재 (Cold)
   - **Lambda (실시간 처리)** 가 최근 집계를 **RDS PostgreSQL** 에 INSERT (Hot)
5. **Athena** 는 S3 에 쌓인 Parquet 를 ANSI SQL 로 직접 쿼리 (본 과제의 `queries.sql` 분석 쿼리가 거의 그대로 유효)
6. **QuickSight** 는 Athena 결과로 BI 대시보드. **Grafana** 는 RDS 를 데이터소스로 실시간 모니터링

---

## 서비스 선택 이유

| 서비스 | 대안 | 선택 근거 |
|--------|------|-----------|
| **API Gateway + Lambda** | EC2/ECS 로 HTTP 서버 | 초기 트래픽 낮을 때 서버리스가 압도적으로 저렴, 자동 확장 |
| **Kinesis Data Streams** | MSK (Managed Kafka), SQS | 순서 보장 + 다중 소비자 fan-out 필요. SQS 는 순서 약함, MSK 는 운영 복잡도 높음 |
| **Firehose → S3 Parquet** | Kinesis → Lambda → S3 직적재 | Firehose 는 버퍼링·포맷 변환·파티셔닝을 관리형으로 제공. 코드 최소 |
| **Athena** | Redshift | 이벤트 로그는 쿼리 빈도 불규칙 → 서버리스 Athena 가 비용 효율. Redshift 는 상시 warm 클러스터 비용 |
| **RDS PostgreSQL** | DynamoDB | 본 과제 스키마·쿼리 그대로 재사용 (스키마 portability). Multi-AZ 로 HA |
| **QuickSight (Cold) + Grafana (Hot)** | 둘 중 하나 | 역할 분리: 비즈니스 분석은 QuickSight, 운영 모니터링은 Grafana. 본 과제에서 검증된 대시보드 그대로 이식 |

---

## Hot / Cold 분리 근거

| 구간 | 저장소 | 보존 기간 | 용도 |
|------|--------|-----------|------|
| **Hot** | RDS PostgreSQL | 최근 30일 | 실시간 대시보드 · 알림 · Grafana funnel |
| **Cold** | S3 (Parquet) | 영구 | BI · ad-hoc 분석 · 배치 리포트 |

**비용 이점**
- RDS 디스크는 S3 대비 10배 이상 비쌈. 전 기간을 RDS 로 두면 비용 폭증
- S3 Intelligent-Tiering 또는 Glacier Deep Archive 로 옛날 데이터는 더 저렴하게
- Athena 는 쿼리당 스캔 비용이라 파티션 프루닝(`WHERE site_id = ? AND dt = ?`) 이 중요. 그래서 S3 파티션을 `site_id / 일자` 로 설계

---

## 설계 고민점

### 1. 스키마 portability
본 과제의 PostgreSQL 스키마(공통 컬럼 + payload JSONB)는 **Athena 에서도 거의 그대로 유효**. Athena 는 struct / map 타입으로 JSONB 와 유사하게 매핑 가능. 마이그레이션 비용이 낮은 것이 이 설계의 핵심 이점.

### 2. 멱등성
본 과제와 동일하게 `event_uuid` 를 클라이언트가 부여하고, RDS 와 S3 모두 UUID 기반 중복 제거. Kinesis 는 at-least-once 배달이라 중복 가능성이 있으므로 **UUID 기반 dedupe 은 필수**.

### 3. 장애 대응
- **RDS Multi-AZ**: failover 자동. RPO ≈ 0, RTO 1-2분
- **Kinesis 샤드 복제**: AWS 내부적으로 3 AZ 복제
- **Firehose 재시도**: S3 적재 실패 시 자동 재시도 + DLQ
- **Lambda 오류 처리**: DLQ (SQS) 로 실패 이벤트 격리 → 수동 재처리

### 4. 비용 통제
- Kinesis 샤드 수는 트래픽 기반 AutoScaling (Application Auto Scaling)
- RDS 는 예약 인스턴스 (Reserved Instance) 1년 약정으로 40% 할인
- S3 Lifecycle: 30일 후 Standard-IA, 90일 후 Glacier

### 5. 보안
- **VPC**: RDS / ECS 는 Private Subnet. API Gateway 와 Lambda 만 Public
- **Secrets Manager**: DB 비밀번호 · 외부 API 키. Lambda 는 IAM Role 로 접근
- **IAM 최소 권한**: Firehose 의 S3 write 는 특정 prefix 에만, Lambda 의 RDS 접근은 특정 테이블만

### 6. 확장 지점 (추후)
- 실시간 이상 탐지 → Kinesis → **Managed Service for Apache Flink** (구 KDA) 추가
- ML 기반 이탈 예측 → S3 → SageMaker 파이프라인
- 데이터 카탈로그 → **Glue Data Catalog** 로 스키마 중앙 관리

---

## 본 과제와의 연결

| 과제 구현 | AWS 확장 시 대응 |
|-----------|------------------|
| `generator` (Java) | 실제 프로덕션은 클라이언트가 직접 API Gateway 에 put. 생성기는 부하 테스트 도구로 역할 전환 |
| `events` 테이블 (Postgres) | RDS (Hot, 최근 30일) + S3 Parquet (Cold, 영구) |
| `event_uuid` UNIQUE + ON CONFLICT | 동일 패턴. RDS 는 UNIQUE 제약, S3 는 Glue/Athena 레벨 dedupe |
| `init.sql` 인덱스 `(site_id, occurred_at)` | RDS 동일 / S3 는 파티션 키 `site_id / dt` 로 대응 |
| 7개 분석 쿼리 | Athena 에서 `$__timeFilter` 같은 매크로만 걷어내면 그대로 동작 |
| docker-compose 3-service | ECS Fargate 3-service (Grafana 포함) + 관리형 데이터 레이어 |
| Grafana provisioning | 그대로 ECS 배포. datasource 만 RDS endpoint 로 교체 |

**즉 본 과제는 "작지만 실제 프로덕션 설계 원칙을 그대로 따른 축소판"** — 스키마·쿼리·대시보드 모두 AWS 환경으로 1:1 이식 가능.
