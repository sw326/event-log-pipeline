package io.github.sw326.eventlog;

public record Config(
    String dbUrl,
    String dbUser,
    String dbPassword,
    int eventsPerSecond,
    int siteCount,
    int userCount,
    int classCount,
    int backfillHours,            // 시작 시 과거 N시간치 이벤트 선 적재 (시각화용)
    int backfillEventsPerHour     // 백필 밀도
) {
    public static Config fromEnv() {
        return new Config(
            env("DB_URL", "jdbc:postgresql://postgres:5432/events"),
            env("DB_USER", "postgres"),
            env("DB_PASSWORD", "postgres"),
            Integer.parseInt(env("EVENTS_PER_SECOND", "20")),
            Integer.parseInt(env("SITE_COUNT", "5")),
            Integer.parseInt(env("USER_COUNT", "200")),
            Integer.parseInt(env("CLASS_COUNT", "50")),
            Integer.parseInt(env("BACKFILL_HOURS", "48")),
            Integer.parseInt(env("BACKFILL_EVENTS_PER_HOUR", "500"))
        );
    }

    private static String env(String key, String defaultValue) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? defaultValue : value;
    }
}