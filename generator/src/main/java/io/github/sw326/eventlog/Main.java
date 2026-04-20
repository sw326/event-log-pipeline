package io.github.sw326.eventlog;

import io.github.sw326.eventlog.model.Event;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 이벤트 생성기 엔트리.
 * 1) Config 로드
 * 2) DB 연결 (postgres 부팅 지연 대비 startup retry)
 * 3) 백필 — 과거 N시간치 이벤트 선 적재 (시각화 시간 축 채우기)
 * 4) 실시간 루프 — 초당 eps 건 생성
 * 5) SIGTERM 수신 시 graceful shutdown
 */
public class Main {

    public static void main(String[] args) throws Exception {
        Config config = Config.fromEnv();
        System.out.println("[startup] eps=" + config.eventsPerSecond()
                + " sites=" + config.siteCount()
                + " users=" + config.userCount()
                + " classes=" + config.classCount()
                + " backfillHours=" + config.backfillHours());

        AtomicBoolean running = new AtomicBoolean(true);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("[shutdown] signal received, stopping loop");
            running.set(false);
        }));

        try (DbPool pool = connectWithRetry(config, 30, Duration.ofSeconds(2))) {
            Random random = new Random();
            EventGenerator generator = new EventGenerator(config, random);
            EventWriter writer = new EventWriter(pool.dataSource());

            runBackfill(config, generator, writer, random);
            runRealtime(config, generator, writer, running);
        }
    }

    /**
     * postgres 가 아직 안 뜬 상태 대비 시작 시 재시도.
     * docker-compose 의 healthcheck + depends_on 이 1차 방어지만, 여유 마진으로 여기서도 재시도.
     */
    private static DbPool connectWithRetry(Config config, int maxAttempts, Duration delay) throws InterruptedException {
        for (int i = 1; i <= maxAttempts; i++) {
            DbPool pool = null;
            try {
                pool = new DbPool(config);
                try (Connection c = pool.dataSource().getConnection()) {
                    if (c.isValid(2)) {
                        System.out.println("[startup] DB connected on attempt " + i);
                        return pool;
                    }
                }
                pool.close();
            } catch (Exception e) {
                if (pool != null) pool.close();
                System.err.println("[startup] DB connect attempt " + i + " failed: " + e.getMessage());
            }
            if (i < maxAttempts) Thread.sleep(delay.toMillis());
        }
        throw new IllegalStateException("DB connection failed after " + maxAttempts + " attempts");
    }

    /**
     * 시작 시 과거 N 시간치 이벤트를 선 적재.
     * 실시간 루프만 돌면 시간대별 추이 그래프가 수직선이 되므로 시각화 용도.
     * backfillHours <= 0 이면 스킵.
     */
    private static void runBackfill(Config config, EventGenerator generator, EventWriter writer, Random random) {
        int hours = config.backfillHours();
        if (hours <= 0) return;

        int total = hours * config.backfillEventsPerHour();
        System.out.println("[backfill] generating " + total + " events over past " + hours + "h");

        Instant end = Instant.now();
        Instant start = end.minus(Duration.ofHours(hours));
        long rangeMs = end.toEpochMilli() - start.toEpochMilli();

        long inserted = 0;
        long skipped = 0;
        for (int i = 0; i < total; i++) {
            Instant occurredAt = start.plusMillis((long) (random.nextDouble() * rangeMs));
            Event event = generator.backfill(occurredAt);
            if (writer.write(event)) inserted++;
            else skipped++;
        }
        System.out.println("[backfill] done inserted=" + inserted + " skipped=" + skipped);
    }

    /**
     * 실시간 루프. SIGTERM 수신 시 running=false 로 graceful 종료.
     * skipped 는 중복 거절(ON CONFLICT) + DB 일시 장애 합산.
     */
    private static void runRealtime(Config config, EventGenerator generator, EventWriter writer,
                                    AtomicBoolean running) throws InterruptedException {
        long intervalMs = Math.max(1, 1000L / config.eventsPerSecond());
        AtomicLong inserted = new AtomicLong();
        AtomicLong skipped = new AtomicLong();
        Instant lastLog = Instant.now();

        System.out.println("[realtime] started at " + config.eventsPerSecond() + " eps");
        while (running.get()) {
            Event event = generator.next();
            if (writer.write(event)) inserted.incrementAndGet();
            else skipped.incrementAndGet();

            if (Duration.between(lastLog, Instant.now()).toSeconds() >= 60) {
                System.out.println("[realtime] inserted=" + inserted + " skipped=" + skipped);
                lastLog = Instant.now();
            }

            Thread.sleep(intervalMs);
        }
        System.out.println("[realtime] stopped inserted=" + inserted + " skipped=" + skipped);
    }
}
