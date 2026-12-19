package com.laundry.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Quy tắc thống kê của "Gợi ý vận hành": ma trận hiệu suất, khung giờ, bảo trì, bất thường. */
class InsightRulesTest {

    private static final ZoneId TZ = ZoneId.of("Asia/Ho_Chi_Minh");
    /** Thứ Hai 14/12/2026 12:00 giờ cửa hàng. */
    private static final Instant NOW = at(LocalDate.of(2026, 12, 14), 12, 0);
    private static final UUID M1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID M2 = UUID.fromString("00000000-0000-0000-0000-000000000002");

    private static Instant at(LocalDate date, int hour, int minute) {
        return LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(TZ).toInstant();
    }

    private static InsightRules.Run done(UUID machine, Instant start, int actualMinutes, int cycleMinutes) {
        return new InsightRules.Run(machine, "DONE", start, start.plus(Duration.ofMinutes(actualMinutes)), null,
                cycleMinutes, false);
    }

    private static Map<Integer, boolean[]> openEveryDay(int from, int to) {
        List<InsightRules.OpenSlot> slots = new ArrayList<>();
        for (int d = 1; d <= 7; d++) {
            slots.add(new InsightRules.OpenSlot(d, LocalTime.of(from, 0), LocalTime.of(to, 0)));
        }
        return InsightRules.openHours(slots);
    }

    private static double[][] filled(double value) {
        double[][] util = new double[7][24];
        for (double[] row : util) {
            java.util.Arrays.fill(row, value);
        }
        return util;
    }

    private static InsightRules.MachineFacts facts(UUID id, String code, Instant lastMaintenance, Instant created,
                                                   long runs, long interruptions) {
        return new InsightRules.MachineFacts(id, code, "Máy " + code, "WASHER", "ACTIVE", null, created,
                lastMaintenance, runs, interruptions);
    }

    // ---- Hiệu suất ----

    @Test
    void utilizationSpreadsRunMinutesOverTheHoursTheyOccupy() {
        // Một tuần lịch sử (thứ Hai 07/12 12:00 → thứ Hai 14/12 12:00), 2 máy.
        Instant from = NOW.minus(Duration.ofDays(7));
        LocalDate tuesday = LocalDate.of(2026, 12, 8);
        List<InsightRules.Run> runs = List.of(
                done(M1, at(tuesday, 9, 30), 60, 60),     // 30 phút ô 9h, 30 phút ô 10h
                done(M2, at(tuesday, 9, 0), 60, 60));     // 60 phút ô 9h

        double[][] util = InsightRules.utilization(runs, 2, from, NOW, TZ);

        assertThat(util[1][9]).isEqualTo(75.0);   // 90 phút / (2 máy × 60 phút × 1 lần)
        assertThat(util[1][10]).isEqualTo(25.0);
        assertThat(util[1][11]).isZero();
        assertThat(util[0][9]).isZero();
    }

    @Test
    void unfinishedRunUsesExpectedEndCutAtNow() {
        Instant from = NOW.minus(Duration.ofDays(7));
        InsightRules.Run running = new InsightRules.Run(M1, "RUNNING", NOW.minus(Duration.ofMinutes(30)), null,
                NOW.plus(Duration.ofMinutes(30)), 60, false);

        double[][] util = InsightRules.utilization(List.of(running), 1, from, NOW, TZ);

        // Ô thứ Hai 11h: 30 phút trong 2 lần xuất hiện (07/12 không tính vì lịch sử bắt đầu 12:00; 14/12) → 1 lần.
        assertThat(util[0][11]).isEqualTo(50.0);
        assertThat(util[0][12]).isZero();
    }

    // ---- Khung giờ ----

    @Test
    void offPeakWindowsNeedTwoConsecutiveOpenHours() {
        Map<Integer, boolean[]> open = openEveryDay(8, 20);
        double[][] util = filled(40);
        util[1][6] = 0;   // T3 trước giờ mở cửa: không tính
        util[1][7] = 0;
        util[1][8] = 3;
        util[1][9] = 4;   // T3 08–10: 3,5% → giảm 20%
        util[2][14] = 10; // T4 chỉ 1 giờ: không đủ
        util[4][10] = 12;
        util[4][11] = 14; // T6 10–12: 13% → giảm 15%
        util[5][18] = 20;
        util[5][19] = 22; // T7 18–20: 21% → giảm 10%

        List<InsightRules.Window> windows = InsightRules.windows(util, open, true);

        assertThat(windows).extracting(InsightRules.Window::getDayOfWeek).containsExactly(2, 5, 6);
        InsightRules.Window first = windows.get(0);
        assertThat(first.getFrom()).isEqualTo(8);
        assertThat(first.getTo()).isEqualTo(10);
        assertThat(first.getAverageUtilizationPercent()).isEqualTo(3.5);
        assertThat(first.getSuggestedDiscountPercent()).isEqualTo(20);
        assertThat(first.getReason()).contains("3,5%").contains("20%");
        assertThat(windows.get(1).getSuggestedDiscountPercent()).isEqualTo(15);
        assertThat(windows.get(2).getSuggestedDiscountPercent()).isEqualTo(10);
    }

    @Test
    void peakWindowsAreBusyRunsSortedBusiestFirst() {
        Map<Integer, boolean[]> open = openEveryDay(8, 22);
        double[][] util = filled(30);
        util[5][18] = 70;
        util[5][19] = 80;
        util[5][20] = 60;   // T7 18–21: 70%
        util[0][9] = 90;    // T2 9h một giờ: không đủ
        util[6][10] = 95;
        util[6][11] = 85;   // CN 10–12: 90%

        List<InsightRules.Window> windows = InsightRules.windows(util, open, false);

        assertThat(windows).hasSize(2);
        assertThat(windows.get(0).getDayOfWeek()).isEqualTo(7);
        assertThat(windows.get(0).getAverageUtilizationPercent()).isEqualTo(90.0);
        assertThat(windows.get(1).getFrom()).isEqualTo(18);
        assertThat(windows.get(1).getTo()).isEqualTo(21);
        assertThat(windows.get(1).getSuggestedDiscountPercent()).isNull();
    }

    @Test
    void quietestWindowStaysInsideOpeningHours() {
        Map<Integer, boolean[]> open = openEveryDay(8, 20);
        double[][] util = filled(50);
        for (double[] row : util) {
            row[2] = 0;   // 02–04 giờ rất vắng nhưng cửa hàng đóng
            row[3] = 0;
        }
        util[2][15] = 5;  // T4 15–17 vắng nhất trong giờ mở cửa
        util[2][16] = 5;

        Instant[] slot = InsightRules.quietestWindow(util, open, NOW, TZ);

        assertThat(slot).isNotNull();
        assertThat(slot[0]).isEqualTo(at(LocalDate.of(2026, 12, 16), 15, 0));
        assertThat(slot[1]).isEqualTo(at(LocalDate.of(2026, 12, 16), 17, 0));
    }

    @Test
    void quietestWindowIsNullWithoutOpeningHours() {
        assertThat(InsightRules.quietestWindow(filled(0), Map.of(), NOW, TZ)).isNull();
    }

    // ---- Bảo trì ----

    @Test
    void maintenanceDueByRunCount() {
        Instant last = NOW.minus(Duration.ofDays(30));
        InsightRules.MaintenanceSuggestion s = InsightRules.maintenance(
                List.of(facts(M1, "W01", last, NOW.minus(Duration.ofDays(400)), 210, 0)), NOW, null).get(0);

        assertThat(s.isDue()).isTrue();
        assertThat(s.getRunsSinceMaintenance()).isEqualTo(210);
        assertThat(s.getDaysSinceMaintenance()).isEqualTo(30);
        assertThat(s.getProgressPercent()).isEqualTo(105);
        assertThat(s.getReason()).isEqualTo("210 lượt kể từ lần bảo trì gần nhất (ngưỡng 200)");
    }

    @Test
    void maintenanceDueByDaysCountsFromCreationWhenNeverMaintained() {
        InsightRules.MaintenanceSuggestion s = InsightRules.maintenance(
                List.of(facts(M1, "W01", null, NOW.minus(Duration.ofDays(95)), 20, 0)), NOW, null).get(0);

        assertThat(s.isDue()).isTrue();
        assertThat(s.getDaysSinceMaintenance()).isEqualTo(95);
        assertThat(s.getProgressPercent()).isEqualTo(106);   // 95/90
        assertThat(s.getReason()).isEqualTo("95 ngày kể từ khi đưa vào sử dụng (ngưỡng 90)");
    }

    @Test
    void maintenanceDueByInterruptionsAndNotDueBelowThresholds() {
        Instant[] slot = {NOW.plus(Duration.ofHours(3)), NOW.plus(Duration.ofHours(5))};
        Instant last = NOW.minus(Duration.ofDays(45));
        List<InsightRules.MaintenanceSuggestion> list = InsightRules.maintenance(List.of(
                facts(M1, "W01", last, null, 100, 0),
                facts(M2, "W02", last, null, 50, 2),
                new InsightRules.MachineFacts(UUID.randomUUID(), "W03", "Máy W03", "WASHER", "MAINTENANCE", null,
                        null, null, 999, 9)), NOW, slot);

        assertThat(list).hasSize(2);   // máy đang bảo trì không nằm trong danh sách
        InsightRules.MaintenanceSuggestion interrupted = list.get(0);
        assertThat(interrupted.getCode()).isEqualTo("W02");
        assertThat(interrupted.isDue()).isTrue();
        assertThat(interrupted.getReason()).isEqualTo("2 lượt bị gián đoạn trong 30 ngày (ngưỡng 2)");
        assertThat(interrupted.getSuggestedStart()).isEqualTo(slot[0]);
        InsightRules.MaintenanceSuggestion fine = list.get(1);
        assertThat(fine.isDue()).isFalse();
        assertThat(fine.getProgressPercent()).isEqualTo(50);   // max(100/200, 45/90)
        assertThat(fine.getReason()).isEqualTo("Chưa tới ngưỡng");
        assertThat(fine.getSuggestedEnd()).isEqualTo(slot[1]);
    }

    // ---- Bất thường ----

    private static List<InsightRules.MachineFacts> twoMachines() {
        Instant created = NOW.minus(Duration.ofDays(200));
        return List.of(facts(M1, "W01", null, created, 0, 0), facts(M2, "W02", null, created, 0, 0));
    }

    @Test
    void runDurationFlagsRepeatedLongOrShortRunsButNotCustomerStops() {
        List<InsightRules.Run> runs = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            runs.add(done(M1, NOW.minus(Duration.ofDays(i)), 100, 60));   // > 1,5 lần
        }
        runs.add(done(M1, NOW.minus(Duration.ofDays(4)), 20, 60));         // < 0,5 lần
        runs.add(done(M1, NOW.minus(Duration.ofDays(20)), 100, 60));       // ngoài 14 ngày
        runs.add(new InsightRules.Run(M2, "DONE", NOW.minus(Duration.ofDays(3)), NOW.minus(Duration.ofDays(3))
                .plus(Duration.ofMinutes(5)), null, 60, true));             // khách tự dừng
        runs.add(new InsightRules.Run(M2, "DONE", NOW.minus(Duration.ofDays(4)), NOW.minus(Duration.ofDays(4))
                .plus(Duration.ofMinutes(5)), null, 60, true));

        List<InsightRules.Anomaly> anomalies = InsightRules.anomalies(runs, twoMachines(), NOW, TZ);

        assertThat(anomalies).extracting(InsightRules.Anomaly::getKind).containsExactly("RUN_DURATION");
        InsightRules.Anomaly a = anomalies.get(0);
        assertThat(a.getCode()).isEqualTo("W01");
        assertThat(a.getSeverity()).isEqualTo("MEDIUM");
        assertThat(a.getDetail()).isEqualTo("3 lượt chạy lâu hơn 1,5 lần thời gian chương trình; "
                + "1 lượt kết thúc sớm hơn một nửa thời gian chương trình trong 14 ngày");
    }

    @Test
    void runDurationIsHighFromFiveRuns() {
        List<InsightRules.Run> runs = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            runs.add(done(M1, NOW.minus(Duration.ofDays(i)), 100, 60));
        }
        assertThat(InsightRules.anomalies(runs, twoMachines(), NOW, TZ).get(0).getSeverity()).isEqualTo("HIGH");
    }

    @Test
    void interruptionRateNeedsTwoInterruptionsAndTwentyPercent() {
        List<InsightRules.Run> runs = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            runs.add(done(M1, NOW.minus(Duration.ofDays(i)), 60, 60));
        }
        runs.add(new InsightRules.Run(M1, "INTERRUPTED", NOW.minus(Duration.ofDays(2)), null, null, 60, false));
        runs.add(new InsightRules.Run(M1, "INTERRUPTED", NOW.minus(Duration.ofDays(3)), null, null, 60, false));
        // M2: 2 gián đoạn trên 12 lượt (< 20%): không cảnh báo.
        for (int i = 1; i <= 10; i++) {
            runs.add(done(M2, NOW.minus(Duration.ofDays(i)), 60, 60));
        }
        runs.add(new InsightRules.Run(M2, "INTERRUPTED", NOW.minus(Duration.ofDays(2)), null, null, 60, false));
        runs.add(new InsightRules.Run(M2, "INTERRUPTED", NOW.minus(Duration.ofDays(3)), null, null, 60, false));

        List<InsightRules.Anomaly> anomalies = InsightRules.anomalies(runs, twoMachines(), NOW, TZ);

        assertThat(anomalies).hasSize(1);
        assertThat(anomalies.get(0).getKind()).isEqualTo("INTERRUPTION_RATE");
        assertThat(anomalies.get(0).getCode()).isEqualTo("W01");
        assertThat(anomalies.get(0).getDetail()).isEqualTo("2/10 lượt bị gián đoạn trong 30 ngày (20%)");
        assertThat(anomalies.get(0).getAt()).isEqualTo(NOW.minus(Duration.ofDays(2)));
    }

    @Test
    void dailyCountFlagsSilentMachineWhileTheStoreIsBusy() {
        LocalDate yesterday = LocalDate.of(2026, 12, 13);
        List<InsightRules.Run> runs = new ArrayList<>();
        for (int d = 1; d <= 28; d++) {
            for (int k = 0; k < 4; k++) {
                runs.add(done(M1, at(yesterday.minusDays(d), 8 + k * 2, 0), 60, 60));
            }
        }
        runs.add(done(M2, at(yesterday, 9, 0), 60, 60));   // cửa hàng vẫn có lượt hôm qua

        List<InsightRules.Anomaly> anomalies = InsightRules.anomalies(runs, twoMachines(), NOW, TZ);

        assertThat(anomalies).hasSize(1);
        InsightRules.Anomaly a = anomalies.get(0);
        assertThat(a.getKind()).isEqualTo("DAILY_COUNT");
        assertThat(a.getCode()).isEqualTo("W01");
        assertThat(a.getSeverity()).isEqualTo("HIGH");
        assertThat(a.getDetail()).startsWith("Hôm qua không chạy lượt nào (trung bình 4 lượt/ngày");
        assertThat(a.getAt()).isEqualTo(at(yesterday, 0, 0));
    }

    @Test
    void dailyCountFlagsSpikeButNotOrdinaryDay() {
        LocalDate yesterday = LocalDate.of(2026, 12, 13);
        List<InsightRules.Run> runs = new ArrayList<>();
        for (int d = 1; d <= 28; d++) {
            int count = d % 2 == 0 ? 2 : 3;   // 2–3 lượt/ngày
            for (int k = 0; k < count; k++) {
                runs.add(done(M1, at(yesterday.minusDays(d), 8 + k * 2, 0), 60, 60));
                runs.add(done(M2, at(yesterday.minusDays(d), 8 + k * 2, 0), 60, 60));
            }
        }
        for (int k = 0; k < 12; k++) {
            runs.add(done(M1, at(yesterday, 6 + k, 0), 50, 60));   // M1: 12 lượt hôm qua
        }
        for (int k = 0; k < 3; k++) {
            runs.add(done(M2, at(yesterday, 8 + k * 2, 0), 60, 60));   // M2: bình thường
        }

        List<InsightRules.Anomaly> anomalies = InsightRules.anomalies(runs, twoMachines(), NOW, TZ);

        assertThat(anomalies).hasSize(1);
        assertThat(anomalies.get(0).getCode()).isEqualTo("W01");
        assertThat(anomalies.get(0).getSeverity()).isEqualTo("MEDIUM");
        assertThat(anomalies.get(0).getDetail()).startsWith("Hôm qua 12 lượt, lệch xa trung bình 2,5 lượt/ngày");
    }

    @Test
    void noAnomaliesOnQuietOrdinaryHistory() {
        List<InsightRules.Run> runs = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            runs.add(done(M1, NOW.minus(Duration.ofDays(i)), 62, 60));
        }
        assertThat(InsightRules.anomalies(runs, twoMachines(), NOW, TZ)).isEmpty();
    }
}
