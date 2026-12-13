package com.laundry.order;

import com.laundry.machine.Machine;
import com.laundry.report.ReportController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** G41: báo cáo đếm cả mẻ giặt hộ, không chỉ lượt khách tự giặt. */
class LaundryRunsReportTest extends OrderFlowTestBase {

    @Autowired
    ReportController reports;

    private void laundryRun(Order o, String step, Machine m, String status, int minutesAgo, int ranMinutes) {
        Instant started = Instant.now().minusSeconds(60L * minutesAgo);
        jdbc.update("insert into laundry_machine_runs (order_id, step, machine_id, authorization_id, status, cycle_minutes,"
                        + " authorized_until, started_at, expected_end_at, finished_at) values (?, ?, ?, ?, ?, 30, ?, ?, ?, ?)",
                o.getId(), step, m.getId(), UUID.randomUUID(), status, Timestamp.from(started), Timestamp.from(started),
                Timestamp.from(started.plusSeconds(1800)), Timestamp.from(started.plusSeconds(60L * ranMinutes)));
    }

    private ReportController.MachineRow row(ReportController.RevenueReport r, Machine m) {
        return r.getByMachine().stream().filter(x -> x.getCode().equals(m.getCode())).findFirst().orElseThrow();
    }

    @Test
    void laundryRunsCountTowardsRunsAndMinutesButCarryNoListPrice() {
        ReportController.RevenueReport before = reports.revenue(null, null);

        Order self = order(Order.Service.WASH, in(-40));
        OrderLeg l = leg(self, 1, w1, OrderLeg.Status.DONE, -50, 30);
        l.setStartedAt(in(-50));
        l.setFinishedAt(in(-30));
        legs.saveAndFlush(l);
        Order o = order(Order.Service.LAUNDRY, null);
        jdbc.update("insert into laundry_jobs (order_id, stage, drop_off_deadline_at, price_per_kg, minimum_amount)"
                + " values (?, 'PROCESSING', now(), 20000, 60000)", o.getId());
        laundryRun(o, "WASHING", w1, "DONE", 120, 30);
        laundryRun(o, "DRYING", d1, "FAILED", 60, 10);

        ReportController.RevenueReport r = reports.revenue(null, null);
        assertThat(r.getTotals().getWashRuns() - before.getTotals().getWashRuns()).isEqualTo(2);
        assertThat(r.getTotals().getDryRuns() - before.getTotals().getDryRuns()).isEqualTo(1);
        assertThat(row(r, w1).getRuns()).isEqualTo(2);
        assertThat(row(r, w1).getRunMinutes()).isEqualTo(50);
        assertThat(row(r, w1).getRevenueVnd()).isEqualTo(l.getPriceAmount());
        assertThat(row(r, d1).getRuns()).isEqualTo(1);
        assertThat(row(r, d1).getInterrupted()).isEqualTo(1);
        assertThat(row(r, d1).getRevenueVnd()).isZero();
        long days = r.getDaily().stream().mapToLong(ReportController.DayRow::getRuns).sum();
        long hours = r.getByHour().stream().mapToLong(ReportController.HourRow::getRuns).sum();
        assertThat(days).isEqualTo(r.getTotals().getRuns());
        assertThat(hours).isEqualTo(r.getTotals().getRuns());
    }
}
