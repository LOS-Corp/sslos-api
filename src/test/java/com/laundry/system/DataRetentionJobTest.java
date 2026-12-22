package com.laundry.system;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** TK-29: mốc thời gian và giờ chạy (câu lệnh chạy thật: {@link DataRetentionFlowTest}). */
class DataRetentionJobTest {

    static final Instant NOW = Instant.parse("2026-12-22T20:45:00Z");

    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final DataRetentionJob job = new DataRetentionJob(jdbc, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void eachTableHasItsOwnAge() {
        job.run();
        verify(jdbc).update("delete from login_events where occurred_at < now() - interval '180 days'");
        Timestamp sessions = Timestamp.from(Instant.parse("2026-11-22T20:45:00Z"));
        verify(jdbc).update(startsWith("delete from refresh_tokens"), eq(sessions), eq(sessions));
        verify(jdbc).update(startsWith("delete from notifications"), eq(Timestamp.from(Instant.parse("2026-09-23T20:45:00Z"))));
    }

    @Test
    void aFailingTableDoesNotStopTheOthers() {
        when(jdbc.update(contains("refresh_tokens"), any(), any())).thenThrow(new DataAccessResourceFailureException("x"));
        job.run();
        verify(jdbc).update(startsWith("delete from notifications"), any(Timestamp.class));
    }

    @Test
    void runsAtAQuarterToFourStoreTime() throws Exception {
        Scheduled s = DataRetentionJob.class.getMethod("run").getAnnotation(Scheduled.class);
        assertThat(CronExpression.parse(s.cron()).next(NOW.minusSeconds(60).atZone(ZoneId.of(s.zone()))).toInstant()).isEqualTo(NOW);
    }
}
