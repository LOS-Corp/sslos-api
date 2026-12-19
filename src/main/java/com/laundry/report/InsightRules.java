package com.laundry.report;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Quy tắc thống kê của "Gợi ý vận hành" (không phải mô hình AI). Lớp thuần: không truy cập CSDL, không phụ thuộc Spring;
 * mọi phương thức nhận dữ liệu đã tải và trả kết quả, mỗi gợi ý kèm con số đứng sau nó.
 */
public final class InsightRules {

    /** Số tuần lịch sử dùng để thống kê. */
    public static final int HISTORY_WEEKS = 8;
    /** Số lượt kể từ lần bảo trì gần nhất thì nên bảo trì. */
    public static final int MAINTENANCE_RUNS = 200;
    /** Số ngày kể từ lần bảo trì gần nhất thì nên bảo trì. */
    public static final int MAINTENANCE_DAYS = 90;
    /** Số lượt bị gián đoạn trong 30 ngày thì nên kiểm tra. */
    public static final int MAINTENANCE_INTERRUPTIONS_30D = 2;
    /** Hiệu suất dưới mức này (% thời gian máy chạy) là giờ thấp điểm. */
    public static final double OFF_PEAK_UTILIZATION = 25.0;
    /** Hiệu suất từ mức này trở lên là giờ cao điểm. */
    public static final double PEAK_UTILIZATION = 60.0;
    /** Một khung cao / thấp điểm dài ít nhất chừng này giờ liên tiếp. */
    public static final int MIN_WINDOW_HOURS = 2;
    /** Cần ít nhất chừng này ngày lịch sử thì mới đưa ra khung giờ và bất thường. */
    public static final int MIN_HISTORY_DAYS = 14;
    /** Độ dài khung gợi ý bảo trì (giờ). */
    static final int MAINTENANCE_SLOT_HOURS = 2;

    private static final String HIGH = "HIGH";
    private static final String MEDIUM = "MEDIUM";

    private InsightRules() {
    }

    // ==================================================================================
    // Dữ liệu vào
    // ==================================================================================

    /** Một lượt máy đã bắt đầu (lượt khách tự giặt hoặc mẻ giặt hộ). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Run {
        private final UUID machineId;
        private final String status;
        private final Instant startedAt;
        private final Instant finishedAt;
        private final Instant expectedEndAt;
        private final int cycleMinutes;
        private final boolean stoppedByCustomer;

        public Run(UUID machineId, String status, Instant startedAt, Instant finishedAt, Instant expectedEndAt,
                   int cycleMinutes, boolean stoppedByCustomer) {
            this.machineId = machineId;
            this.status = status;
            this.startedAt = startedAt;
            this.finishedAt = finishedAt;
            this.expectedEndAt = expectedEndAt;
            this.cycleMinutes = cycleMinutes;
            this.stoppedByCustomer = stoppedByCustomer;
        }

        boolean interrupted() {
            return "INTERRUPTED".equals(status);
        }
    }

    /** Một khung giờ mở cửa trong tuần (dayOfWeek 1 = thứ Hai). Đóng 23:59 nghĩa là mở tới nửa đêm. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class OpenSlot {
        private final int dayOfWeek;
        private final LocalTime opensAt;
        private final LocalTime closesAt;

        public OpenSlot(int dayOfWeek, LocalTime opensAt, LocalTime closesAt) {
            this.dayOfWeek = dayOfWeek;
            this.opensAt = opensAt;
            this.closesAt = closesAt;
        }
    }

    /** Thông tin một máy đã tải sẵn: lần bảo trì gần nhất, số lượt kể từ đó, số lượt gián đoạn 30 ngày. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineFacts {
        private final UUID machineId;
        private final String code;
        private final String displayName;
        private final String machineType;
        private final String adminStatus;
        private final Instant commissionedAt;
        private final Instant createdAt;
        private final Instant lastMaintenanceAt;
        private final long runsSinceMaintenance;
        private final long interruptions30d;

        public MachineFacts(UUID machineId, String code, String displayName, String machineType, String adminStatus,
                            Instant commissionedAt, Instant createdAt, Instant lastMaintenanceAt,
                            long runsSinceMaintenance, long interruptions30d) {
            this.machineId = machineId;
            this.code = code;
            this.displayName = displayName;
            this.machineType = machineType;
            this.adminStatus = adminStatus;
            this.commissionedAt = commissionedAt;
            this.createdAt = createdAt;
            this.lastMaintenanceAt = lastMaintenanceAt;
            this.runsSinceMaintenance = runsSinceMaintenance;
            this.interruptions30d = interruptions30d;
        }
    }

    // ==================================================================================
    // Kết quả
    // ==================================================================================

    /** Khung giờ cao / thấp điểm lặp lại hằng tuần: dayOfWeek 1–7 (thứ Hai = 1), giờ [from, to). */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Window {
        private final int dayOfWeek;
        private final int from;
        private final int to;
        private final double averageUtilizationPercent;
        /** Chỉ khung thấp điểm. */
        private final Integer suggestedDiscountPercent;
        private final String reason;

        public Window(int dayOfWeek, int from, int to, double averageUtilizationPercent,
                      Integer suggestedDiscountPercent, String reason) {
            this.dayOfWeek = dayOfWeek;
            this.from = from;
            this.to = to;
            this.averageUtilizationPercent = averageUtilizationPercent;
            this.suggestedDiscountPercent = suggestedDiscountPercent;
            this.reason = reason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MaintenanceSuggestion {
        private final UUID machineId;
        private final String code;
        private final String displayName;
        private final String machineType;
        private final String adminStatus;
        private final Instant lastMaintenanceAt;
        private final long runsSinceMaintenance;
        private final long daysSinceMaintenance;
        private final long interruptions30d;
        private final boolean due;
        private final int progressPercent;
        private final String reason;
        private final Instant suggestedStart;
        private final Instant suggestedEnd;

        public MaintenanceSuggestion(UUID machineId, String code, String displayName, String machineType,
                                     String adminStatus, Instant lastMaintenanceAt, long runsSinceMaintenance,
                                     long daysSinceMaintenance, long interruptions30d, boolean due, int progressPercent,
                                     String reason, Instant suggestedStart, Instant suggestedEnd) {
            this.machineId = machineId;
            this.code = code;
            this.displayName = displayName;
            this.machineType = machineType;
            this.adminStatus = adminStatus;
            this.lastMaintenanceAt = lastMaintenanceAt;
            this.runsSinceMaintenance = runsSinceMaintenance;
            this.daysSinceMaintenance = daysSinceMaintenance;
            this.interruptions30d = interruptions30d;
            this.due = due;
            this.progressPercent = progressPercent;
            this.reason = reason;
            this.suggestedStart = suggestedStart;
            this.suggestedEnd = suggestedEnd;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Anomaly {
        private final String kind;
        private final UUID machineId;
        private final String code;
        private final String displayName;
        private final String severity;
        private final String detail;
        private final Instant at;

        public Anomaly(String kind, UUID machineId, String code, String displayName, String severity, String detail,
                       Instant at) {
            this.kind = kind;
            this.machineId = machineId;
            this.code = code;
            this.displayName = displayName;
            this.severity = severity;
            this.detail = detail;
            this.at = at;
        }
    }

    // ==================================================================================
    // Giờ mở cửa
    // ==================================================================================

    /** Giờ nào (0–23) của từng thứ (1–7) có mở cửa: ô giờ giao với một khung OPEN. */
    public static Map<Integer, boolean[]> openHours(List<OpenSlot> slots) {
        Map<Integer, boolean[]> open = new HashMap<>();
        for (OpenSlot slot : slots) {
            boolean[] hours = open.get(slot.getDayOfWeek());
            if (hours == null) {
                hours = new boolean[24];
                open.put(slot.getDayOfWeek(), hours);
            }
            boolean untilMidnight = !slot.getClosesAt().isBefore(LocalTime.of(23, 59));
            for (int h = 0; h < 24; h++) {
                LocalTime slotStart = LocalTime.of(h, 0);
                LocalTime slotEnd = h == 23 ? LocalTime.MAX : LocalTime.of(h + 1, 0);
                if (slot.getOpensAt().isBefore(slotEnd) && (untilMidnight || slot.getClosesAt().isAfter(slotStart))) {
                    hours[h] = true;
                }
            }
        }
        return open;
    }

    private static boolean[] hoursOf(Map<Integer, boolean[]> openHours, int dayOfWeek) {
        boolean[] hours = openHours.get(dayOfWeek);
        return hours == null ? new boolean[24] : hours;
    }

    // ==================================================================================
    // Hiệu suất theo thứ × giờ
    // ==================================================================================

    /**
     * % thời gian máy chạy trung bình theo thứ (hàng 0 = thứ Hai) và giờ (cột 0–23) trong [from, now). Phút chạy của mỗi
     * lượt (bắt đầu → kết thúc, hoặc giờ dự kiến xong nếu chưa xong, cắt ở {@code now}) được chia vào các ô giờ nó chiếm;
     * mẫu số = số máy × 60 phút × số lần ô giờ đó đã xuất hiện trong khoảng lịch sử.
     */
    public static double[][] utilization(List<Run> runs, int machines, Instant from, Instant now, ZoneId tz) {
        double[][] minutes = new double[7][24];
        double[][] util = new double[7][24];
        if (!now.isAfter(from)) {
            return util;
        }
        for (Run run : runs) {
            if (run.getStartedAt() == null) {
                continue;
            }
            Instant start = run.getStartedAt().isBefore(from) ? from : run.getStartedAt();
            Instant end = run.getFinishedAt() != null ? run.getFinishedAt()
                    : run.getExpectedEndAt() != null ? run.getExpectedEndAt() : run.getStartedAt();
            if (end.isAfter(now)) {
                end = now;
            }
            ZonedDateTime cursor = start.atZone(tz);
            while (cursor.toInstant().isBefore(end)) {
                ZonedDateTime hourEnd = cursor.truncatedTo(ChronoUnit.HOURS).plusHours(1);
                Instant segmentEnd = hourEnd.toInstant().isBefore(end) ? hourEnd.toInstant() : end;
                double m = Duration.between(cursor.toInstant(), segmentEnd).getSeconds() / 60.0;
                minutes[cursor.getDayOfWeek().getValue() - 1][cursor.getHour()] += m;
                cursor = hourEnd;
            }
        }
        int[][] occurrences = new int[7][24];
        ZonedDateTime slot = from.atZone(tz).truncatedTo(ChronoUnit.HOURS);
        while (slot.toInstant().isBefore(now)) {
            occurrences[slot.getDayOfWeek().getValue() - 1][slot.getHour()]++;
            slot = slot.plusHours(1);
        }
        int machineCount = Math.max(1, machines);
        for (int d = 0; d < 7; d++) {
            for (int h = 0; h < 24; h++) {
                double capacity = machineCount * 60.0 * occurrences[d][h];
                util[d][h] = capacity <= 0 ? 0 : Math.min(100, minutes[d][h] * 100 / capacity);
            }
        }
        return util;
    }

    // ==================================================================================
    // Khung cao điểm / thấp điểm
    // ==================================================================================

    /**
     * Các khung ≥ {@link #MIN_WINDOW_HOURS} giờ liên tiếp trong giờ mở cửa có hiệu suất &lt; {@link #OFF_PEAK_UTILIZATION}
     * (thấp điểm) hoặc ≥ {@link #PEAK_UTILIZATION} (cao điểm). Thấp điểm xếp theo hiệu suất tăng dần, cao điểm giảm dần.
     */
    public static List<Window> windows(double[][] util, Map<Integer, boolean[]> openHours, boolean offPeak) {
        List<Window> out = new ArrayList<>();
        for (int dow = 1; dow <= 7; dow++) {
            boolean[] open = hoursOf(openHours, dow);
            double[] row = util[dow - 1];
            int h = 0;
            while (h < 24) {
                if (!open[h] || !inWindow(row[h], offPeak)) {
                    h++;
                    continue;
                }
                int start = h;
                double sum = 0;
                while (h < 24 && open[h] && inWindow(row[h], offPeak)) {
                    sum += row[h];
                    h++;
                }
                int length = h - start;
                if (length < MIN_WINDOW_HOURS) {
                    continue;
                }
                double avg = round1(sum / length);
                if (offPeak) {
                    int discount = discountFor(avg);
                    out.add(new Window(dow, start, h, avg, discount, "Máy chỉ chạy khoảng " + percentText(avg)
                            + " thời gian trong khung này; gợi ý giảm " + discount + "% để kéo khách sang giờ vắng"));
                } else {
                    out.add(new Window(dow, start, h, avg, null, "Máy chạy khoảng " + percentText(avg)
                            + " thời gian trong khung này; khách dễ phải chờ máy"));
                }
            }
        }
        Collections.sort(out, new Comparator<Window>() {
            @Override
            public int compare(Window first, Window second) {
                int byUtil = Double.compare(first.getAverageUtilizationPercent(), second.getAverageUtilizationPercent());
                return offPeak ? byUtil : -byUtil;
            }
        });
        return out;
    }

    private static boolean inWindow(double value, boolean offPeak) {
        return offPeak ? value < OFF_PEAK_UTILIZATION : value >= PEAK_UTILIZATION;
    }

    /** 20% khi máy gần như đứng yên (&lt; 5%), 15% khi &lt; 15%, còn lại 10%. */
    static int discountFor(double averageUtilization) {
        if (averageUtilization < 5) {
            return 20;
        }
        if (averageUtilization < 15) {
            return 15;
        }
        return 10;
    }

    /**
     * Khung {@link #MAINTENANCE_SLOT_HOURS} giờ liên tiếp trong giờ mở cửa, trong 7 ngày tới (bắt đầu sau bây giờ ít nhất 1
     * giờ), có hiệu suất thường lệ thấp nhất; hòa thì lấy khung sớm hơn. Không có giờ mở cửa thì trả null.
     */
    public static Instant[] quietestWindow(double[][] util, Map<Integer, boolean[]> openHours, Instant now, ZoneId tz) {
        int hours = MAINTENANCE_SLOT_HOURS;
        LocalDate today = LocalDate.ofInstant(now, tz);
        Instant earliest = now.plus(Duration.ofHours(1));
        Instant best = null;
        double bestScore = Double.MAX_VALUE;
        for (int d = 0; d <= 7; d++) {
            LocalDate date = today.plusDays(d);
            int dow = date.getDayOfWeek().getValue();
            boolean[] open = hoursOf(openHours, dow);
            for (int h = 0; h + hours <= 24; h++) {
                boolean ok = true;
                double score = 0;
                for (int k = 0; k < hours; k++) {
                    ok &= open[h + k];
                    score += util[dow - 1][h + k];
                }
                Instant start = date.atTime(h, 0).atZone(tz).toInstant();
                if (!ok || start.isBefore(earliest) || !start.isBefore(now.plus(Duration.ofDays(7)))) {
                    continue;
                }
                if (score < bestScore) {
                    bestScore = score;
                    best = start;
                }
            }
        }
        return best == null ? null : new Instant[]{best, best.plus(Duration.ofHours(hours))};
    }

    // ==================================================================================
    // Bảo trì
    // ==================================================================================

    /**
     * Tiến độ bảo trì của mọi máy ACTIVE / ERROR. Nên bảo trì khi chạm một trong ba ngưỡng: {@link #MAINTENANCE_RUNS} lượt
     * hoặc {@link #MAINTENANCE_DAYS} ngày kể từ lần bảo trì gần nhất (chưa bảo trì lần nào thì tính từ ngày đưa vào sử
     * dụng / ngày tạo), hoặc {@link #MAINTENANCE_INTERRUPTIONS_30D} lượt gián đoạn trong 30 ngày. Máy nên bảo trì xếp
     * trước, rồi theo tiến độ giảm dần.
     */
    public static List<MaintenanceSuggestion> maintenance(List<MachineFacts> facts, Instant now, Instant[] slot) {
        List<MaintenanceSuggestion> out = new ArrayList<>();
        for (MachineFacts m : facts) {
            if (!"ACTIVE".equals(m.getAdminStatus()) && !"ERROR".equals(m.getAdminStatus())) {
                continue;
            }
            Instant since = m.getLastMaintenanceAt() != null ? m.getLastMaintenanceAt()
                    : m.getCommissionedAt() != null ? m.getCommissionedAt() : m.getCreatedAt();
            long days = since == null ? 0 : Math.max(0, Duration.between(since, now).toDays());
            long runs = m.getRunsSinceMaintenance();
            long interruptions = m.getInterruptions30d();
            String from = m.getLastMaintenanceAt() != null ? "kể từ lần bảo trì gần nhất" : "kể từ khi đưa vào sử dụng";
            List<String> reasons = new ArrayList<>();
            if (runs >= MAINTENANCE_RUNS) {
                reasons.add(runs + " lượt " + from + " (ngưỡng " + MAINTENANCE_RUNS + ")");
            }
            if (days >= MAINTENANCE_DAYS) {
                reasons.add(days + " ngày " + from + " (ngưỡng " + MAINTENANCE_DAYS + ")");
            }
            if (interruptions >= MAINTENANCE_INTERRUPTIONS_30D) {
                reasons.add(interruptions + " lượt bị gián đoạn trong 30 ngày (ngưỡng "
                        + MAINTENANCE_INTERRUPTIONS_30D + ")");
            }
            boolean due = !reasons.isEmpty();
            int progress = (int) Math.round(Math.max(runs / (double) MAINTENANCE_RUNS,
                    days / (double) MAINTENANCE_DAYS) * 100);
            out.add(new MaintenanceSuggestion(m.getMachineId(), m.getCode(), m.getDisplayName(), m.getMachineType(),
                    m.getAdminStatus(), m.getLastMaintenanceAt(), runs, days, interruptions, due, progress,
                    due ? String.join("; ", reasons) : "Chưa tới ngưỡng",
                    slot == null ? null : slot[0], slot == null ? null : slot[1]));
        }
        Collections.sort(out, new Comparator<MaintenanceSuggestion>() {
            @Override
            public int compare(MaintenanceSuggestion first, MaintenanceSuggestion second) {
                if (first.isDue() != second.isDue()) {
                    return first.isDue() ? -1 : 1;
                }
                int byProgress = Integer.compare(second.getProgressPercent(), first.getProgressPercent());
                return byProgress != 0 ? byProgress : nullSafe(first.getCode()).compareTo(nullSafe(second.getCode()));
            }
        });
        return out;
    }

    // ==================================================================================
    // Bất thường
    // ==================================================================================

    /**
     * Ba loại bất thường:
     * <ul>
     *   <li>RUN_DURATION: ≥ 2 lượt trong 14 ngày chạy lâu hơn 1,5 lần hoặc ngắn hơn một nửa thời gian chương trình (bỏ
     *       lượt khách tự dừng); HIGH khi tổng ≥ 5.</li>
     *   <li>INTERRUPTION_RATE: ≥ 2 lượt gián đoạn trong 30 ngày và chiếm ≥ 20% số lượt.</li>
     *   <li>DAILY_COUNT: số lượt hôm qua của máy lệch |z| ≥ 3 so với 28 ngày trước đó của chính máy, hoặc máy thường có
     *       ≥ 3 lượt/ngày mà hôm qua 0 lượt trong khi cửa hàng vẫn có lượt.</li>
     * </ul>
     * Mức HIGH xếp trước, rồi theo mã máy.
     */
    public static List<Anomaly> anomalies(List<Run> runs, List<MachineFacts> machines, Instant now, ZoneId tz) {
        Map<UUID, MachineFacts> byId = new LinkedHashMap<>();
        for (MachineFacts m : machines) {
            byId.put(m.getMachineId(), m);
        }
        List<Anomaly> out = new ArrayList<>();
        runDuration(runs, byId, now, out);
        interruptionRate(runs, byId, now, out);
        dailyCount(runs, byId, now, tz, out);
        Collections.sort(out, new Comparator<Anomaly>() {
            @Override
            public int compare(Anomaly first, Anomaly second) {
                int firstRank = HIGH.equals(first.getSeverity()) ? 0 : 1;
                int secondRank = HIGH.equals(second.getSeverity()) ? 0 : 1;
                if (firstRank != secondRank) {
                    return Integer.compare(firstRank, secondRank);
                }
                return nullSafe(first.getCode()).compareTo(nullSafe(second.getCode()));
            }
        });
        return out;
    }

    private static void runDuration(List<Run> runs, Map<UUID, MachineFacts> machines, Instant now, List<Anomaly> out) {
        Instant since = now.minus(Duration.ofDays(14));
        Map<UUID, long[]> counts = new LinkedHashMap<>();   // dài, ngắn
        Map<UUID, Instant> last = new HashMap<>();
        for (Run run : runs) {
            if (run.getStartedAt() == null || run.getStartedAt().isBefore(since) || run.getFinishedAt() == null
                    || run.isStoppedByCustomer() || run.getCycleMinutes() <= 0) {
                continue;
            }
            double actual = Duration.between(run.getStartedAt(), run.getFinishedAt()).getSeconds() / 60.0;
            double planned = run.getCycleMinutes();
            boolean isLong = actual > planned * 1.5;
            boolean isShort = actual < planned * 0.5;
            if (!isLong && !isShort) {
                continue;
            }
            long[] c = counts.get(run.getMachineId());
            if (c == null) {
                c = new long[2];
                counts.put(run.getMachineId(), c);
            }
            c[isLong ? 0 : 1]++;
            Instant previous = last.get(run.getMachineId());
            if (previous == null || run.getFinishedAt().isAfter(previous)) {
                last.put(run.getMachineId(), run.getFinishedAt());
            }
        }
        for (Map.Entry<UUID, long[]> e : counts.entrySet()) {
            long longRuns = e.getValue()[0];
            long shortRuns = e.getValue()[1];
            if (longRuns < 2 && shortRuns < 2) {
                continue;
            }
            List<String> parts = new ArrayList<>();
            if (longRuns > 0) {
                parts.add(longRuns + " lượt chạy lâu hơn 1,5 lần thời gian chương trình");
            }
            if (shortRuns > 0) {
                parts.add(shortRuns + " lượt kết thúc sớm hơn một nửa thời gian chương trình");
            }
            out.add(anomaly("RUN_DURATION", e.getKey(), machines, longRuns + shortRuns >= 5 ? HIGH : MEDIUM,
                    String.join("; ", parts) + " trong 14 ngày", last.get(e.getKey())));
        }
    }

    private static void interruptionRate(List<Run> runs, Map<UUID, MachineFacts> machines, Instant now,
                                         List<Anomaly> out) {
        Instant since = now.minus(Duration.ofDays(30));
        Map<UUID, long[]> counts = new LinkedHashMap<>();   // gián đoạn, tổng
        Map<UUID, Instant> last = new HashMap<>();
        for (Run run : runs) {
            if (run.getStartedAt() == null || run.getStartedAt().isBefore(since)) {
                continue;
            }
            long[] c = counts.get(run.getMachineId());
            if (c == null) {
                c = new long[2];
                counts.put(run.getMachineId(), c);
            }
            c[1]++;
            if (run.interrupted()) {
                c[0]++;
                Instant at = run.getFinishedAt() != null ? run.getFinishedAt() : run.getStartedAt();
                Instant previous = last.get(run.getMachineId());
                if (previous == null || at.isAfter(previous)) {
                    last.put(run.getMachineId(), at);
                }
            }
        }
        for (Map.Entry<UUID, long[]> e : counts.entrySet()) {
            long interrupted = e.getValue()[0];
            long total = e.getValue()[1];
            if (interrupted >= 2 && interrupted * 5 >= total) {
                out.add(anomaly("INTERRUPTION_RATE", e.getKey(), machines, HIGH, interrupted + "/" + total
                        + " lượt bị gián đoạn trong 30 ngày (" + percentText(round1(interrupted * 100.0 / total)) + ")",
                        last.get(e.getKey())));
            }
        }
    }

    private static void dailyCount(List<Run> runs, Map<UUID, MachineFacts> machines, Instant now, ZoneId tz,
                                   List<Anomaly> out) {
        LocalDate yesterday = LocalDate.ofInstant(now, tz).minusDays(1);
        LocalDate first = yesterday.minusDays(28);
        Instant windowStart = first.atStartOfDay(tz).toInstant();
        Map<UUID, long[]> perDay = new HashMap<>();   // 28 ngày trước + hôm qua (chỉ số 28)
        long storeYesterday = 0;
        for (Run run : runs) {
            if (run.getStartedAt() == null) {
                continue;
            }
            LocalDate day = LocalDate.ofInstant(run.getStartedAt(), tz);
            if (day.isBefore(first) || day.isAfter(yesterday)) {
                continue;
            }
            int index = (int) ChronoUnit.DAYS.between(first, day);
            if (index == 28) {
                storeYesterday++;
            }
            long[] days = perDay.get(run.getMachineId());
            if (days == null) {
                days = new long[29];
                perDay.put(run.getMachineId(), days);
            }
            days[index]++;
        }
        Instant at = yesterday.atStartOfDay(tz).toInstant();
        for (MachineFacts m : machines.values()) {
            if (!"ACTIVE".equals(m.getAdminStatus()) || m.getCreatedAt() == null
                    || !m.getCreatedAt().isBefore(windowStart)) {
                continue;
            }
            long[] days = perDay.get(m.getMachineId());
            if (days == null) {
                days = new long[29];
            }
            double sum = 0;
            double sumSq = 0;
            for (int i = 0; i < 28; i++) {
                sum += days[i];
                sumSq += (double) days[i] * days[i];
            }
            double mean = sum / 28;
            double sd = Math.sqrt(Math.max(0, sumSq / 28 - mean * mean));
            long y = days[28];
            if (y == 0 && mean >= 3 && storeYesterday > 0) {
                out.add(anomaly("DAILY_COUNT", m.getMachineId(), machines, HIGH, "Hôm qua không chạy lượt nào (trung bình "
                        + numberText(round1(mean)) + " lượt/ngày trong 28 ngày trước) trong khi cửa hàng vẫn có "
                        + storeYesterday + " lượt: kiểm tra máy có lỗi chưa báo", at));
            } else if (sd > 0 && Math.abs(y - mean) / sd >= 3) {
                out.add(anomaly("DAILY_COUNT", m.getMachineId(), machines, MEDIUM, "Hôm qua " + y
                        + " lượt, lệch xa trung bình " + numberText(round1(mean)) + " lượt/ngày (độ lệch chuẩn "
                        + numberText(round1(sd)) + ") trong 28 ngày trước", at));
            }
        }
    }

    private static Anomaly anomaly(String kind, UUID machineId, Map<UUID, MachineFacts> machines, String severity,
                                   String detail, Instant at) {
        MachineFacts m = machines.get(machineId);
        return new Anomaly(kind, machineId, m == null ? null : m.getCode(), m == null ? null : m.getDisplayName(),
                severity, detail, at);
    }

    // ==================================================================================
    // Tiện ích
    // ==================================================================================

    /** Làm tròn 1 chữ số thập phân (dùng cho bản đồ nhiệt). */
    public static double[][] round1(double[][] matrix) {
        double[][] out = new double[matrix.length][];
        for (int i = 0; i < matrix.length; i++) {
            out[i] = new double[matrix[i].length];
            for (int j = 0; j < matrix[i].length; j++) {
                out[i][j] = round1(matrix[i][j]);
            }
        }
        return out;
    }

    static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    /** "12,5%" theo cách viết số tiếng Việt. */
    private static String percentText(double v) {
        return numberText(v) + "%";
    }

    private static String numberText(double v) {
        if (v == Math.rint(v)) {
            return String.valueOf((long) v);
        }
        return String.format(Locale.ROOT, "%.1f", v).replace('.', ',');
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }
}
