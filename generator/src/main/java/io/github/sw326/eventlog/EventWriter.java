package io.github.sw326.eventlog;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sw326.eventlog.model.Event;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.ZoneOffset;

/**
 * 이벤트를 DB 에 저장.
 * 멱등성 보장: event_uuid UNIQUE + ON CONFLICT DO NOTHING.
 * 비정규화(snapshot) 스키마에서 중복 insert 는 집계 왜곡으로 직결되므로
 * 클라이언트 부여 UUID 를 키로 DB 레벨 중복 거절.
 */
public class EventWriter {

    private static final String INSERT_SQL = """
            INSERT INTO events (
                event_uuid, event_type, user_id, site_id, class_id,
                occurred_at, received_at, payload
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            ON CONFLICT (event_uuid) DO NOTHING
            """;

    private final DataSource dataSource;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public EventWriter(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /**
     * @return true 저장됨, false 중복으로 거절됨 (ON CONFLICT DO NOTHING)
     */
    public boolean write(Event event) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(INSERT_SQL)) {

            stmt.setObject(1, event.eventUuid());
            stmt.setString(2, event.type().dbValue());
            setLongOrNull(stmt, 3, event.userId());
            stmt.setLong(4, event.siteId());
            setLongOrNull(stmt, 5, event.classId());
            stmt.setObject(6, event.occurredAt().atOffset(ZoneOffset.UTC));
            stmt.setObject(7, event.receivedAt().atOffset(ZoneOffset.UTC));
            stmt.setString(8, objectMapper.writeValueAsString(event.payload()));

            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            // DB 일시 장애 / 연결 끊김 등. 루프 즉사 방지 위해 로그 후 false 반환.
            // 호출자가 실패 카운트로 집계. 영구 이슈면 로그 누적으로 감지 가능.
            System.err.println("DB write failed for " + event.eventUuid() + ": " + e.getMessage());
            return false;
        } catch (JsonProcessingException e) {
            // payload 직렬화 실패는 코드 버그 (Event 생성 시 null 검증 통과한 이상 발생 불가 케이스).
            // 삼키면 버그가 조용히 묻히므로 명시적으로 터뜨림.
            throw new IllegalStateException("Payload serialization failed: " + event.eventUuid(), e);
        }
    }

    private static void setLongOrNull(PreparedStatement stmt, int idx, Long value) throws SQLException {
        if (value == null) {
            stmt.setNull(idx, Types.BIGINT);
        } else {
            stmt.setLong(idx, value);
        }
    }
}
