package com.laundry.store;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Bản chụp lịch của cửa hàng (giờ mở cửa, giờ có nhân viên, ngày nghỉ) để tính nhanh, không chạm DB.
 * Mỗi khung nằm trong một ngày (CHECK closes_at > opens_at). Khung đóng lúc 23:59 nghĩa là mở tới nửa đêm,
 * và nếu ngày hôm sau có khung mở lúc 00:00 thì hai khung nối liền: bảy ngày 00:00–23:59 là mở liên tục 24/7,
 * ca giặt được phép chạy qua nửa đêm.
 */
public final class StoreCalendar {

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Window {
        private final LocalTime opens;
        private final LocalTime closes;

        public Window(LocalTime opens, LocalTime closes) {
            this.opens = opens;
            this.closes = closes;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Closure {
        private final Instant startsAt;
        private final Instant endsAt;

        public Closure(Instant startsAt, Instant endsAt) {
            this.startsAt = startsAt;
            this.endsAt = endsAt;
        }
    }

    /**
     * Giờ hết nghỉ thật: 23:59 là hết ngày, như giờ đóng cửa của khung (HT7-03); không thì phút cuối ngày vẫn nhận đặt chỗ.
     */
    public static Instant closureEnd(Instant endsAt, ZoneId zone) {
        ZonedDateTime local = endsAt.atZone(zone);
        return local.toLocalTime().isBefore(MIDNIGHT_CLOSE) ? endsAt : local.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant();
    }

    /**
     * "cả ngày 25/12", "từ ngày 25/12 đến hết ngày 27/12", hoặc "từ 08:00 25/12 đến 12:00 25/12". Hết đúng nửa đêm thì ghi 23:59 của
     * ngày trước đó, như chủ cửa hàng đã nhập (L5-08).
     */
    public static String describe(Closure c, ZoneId zone) {
        ZonedDateTime from = c.getStartsAt().atZone(zone);
        ZonedDateTime to = c.getEndsAt().atZone(zone);
        if (!from.toLocalTime().equals(LocalTime.MIDNIGHT) || !to.toLocalTime().equals(LocalTime.MIDNIGHT)) {
            boolean midnight = to.toLocalTime().equals(LocalTime.MIDNIGHT);
            return "từ " + CLOSURE_TIME.format(from) + " đến " + CLOSURE_TIME.format(midnight ? to.minusMinutes(1) : to);
        }
        ZonedDateTime last = to.minusDays(1);
        return from.toLocalDate().equals(last.toLocalDate()) ? "cả ngày " + DAY.format(from)
                : "từ ngày " + DAY.format(from) + " đến hết ngày " + DAY.format(last);
    }

    private static final DateTimeFormatter CLOSURE_TIME = DateTimeFormatter.ofPattern("HH:mm dd/MM");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM");

    /** Khung đóng từ giờ này trở đi được hiểu là đóng lúc nửa đêm (24:00). */
    static final LocalTime MIDNIGHT_CLOSE = LocalTime.of(23, 59);
    /** Số ngày tối đa nối khung liền nhau qua nửa đêm (đủ một tuần 24/7). */
    private static final int MAX_CHAINED_DAYS = 7;
    private final ZoneId zone;
    private final Map<DayOfWeek, List<Window>> open;
    private final Map<DayOfWeek, List<Window>> staffed;
    private final List<Closure> closures;

    public StoreCalendar(ZoneId zone, List<StoreHour> hours, List<Closure> closures) {
        this.zone = zone;
        this.open = group(hours, StoreHour.Kind.OPEN);
        this.staffed = group(hours, StoreHour.Kind.STAFFED);
        this.closures = List.copyOf(closures);
    }

    public ZoneId zone() {
        return zone;
    }

    public List<Closure> closures() {
        return closures;
    }

    public boolean hasOpeningHours() {
        for (List<Window> windows : open.values()) {
            if (!windows.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Khoảng [start, end) nằm trọn trong khung mở cửa chứa start (kể cả phần nối qua nửa đêm) và không chạm ngày nghỉ.
     * Dùng với end = lúc xong phần lấy đồ (§6.3).
     */
    public boolean fitsOpen(Instant start, Instant end) {
        Instant[] window = windowContaining(start);
        if (window == null || end.isAfter(window[1])) {
            return false;
        }
        return !closed(start, end);
    }

    /** Giờ đóng cửa của khung đang mở lúc {@code t}; rỗng khi đang đóng cửa. */
    public Instant closingAfter(Instant t) {
        if (closed(t, t.plusSeconds(1))) {
            return null;
        }
        Instant[] window = windowContaining(t);
        if (window == null) {
            return null;
        }
        return window[1];
    }

    public boolean isOpen(Instant t) {
        return closingAfter(t) != null;
    }

    /** Có nhân viên trực lúc {@code t}. */
    public boolean isStaffed(Instant t) {
        ZonedDateTime local = t.atZone(zone);
        LocalTime time = local.toLocalTime();
        List<Window> windows = staffed.getOrDefault(local.getDayOfWeek(), List.<Window>of());
        for (Window w : windows) {
            if (!time.isBefore(w.getOpens()) && time.isBefore(w.getCloses())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Các khung mở cửa của riêng một ngày (theo giờ cửa hàng), không nối sang ngày sau.
     * Khung đóng 23:59 kết thúc lúc nửa đêm. Ngày nghỉ không trừ ở đây.
     */
    public List<Instant[]> openWindows(LocalDate day) {
        List<Instant[]> out = new ArrayList<>();
        for (Window w : open.getOrDefault(day.getDayOfWeek(), List.of())) {
            Instant from = day.atTime(w.getOpens()).atZone(zone).toInstant();
            out.add(new Instant[]{from, closeOf(day, w)});
        }
        return out;
    }

    /** Lịch nghỉ chứa thời điểm t (startsAt ≤ t < endsAt); null nếu t không rơi vào lịch nghỉ nào. */
    public Closure closureAt(Instant t) {
        for (Closure c : closures) {
            if (!c.getStartsAt().isAfter(t) && c.getEndsAt().isAfter(t)) {
                return c;
            }
        }
        return null;
    }

    public boolean closed(Instant start, Instant end) {
        for (Closure c : closures) {
            if (c.getStartsAt().isBefore(end) && c.getEndsAt().isAfter(start)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Khung giờ mở cửa chứa t: [mở, đóng]; null nếu t nằm ngoài giờ mở cửa.
     * Khung mở tới nửa đêm được nối với khung 00:00 của ngày hôm sau (tối đa {@link #MAX_CHAINED_DAYS} ngày).
     */
    private Instant[] windowContaining(Instant t) {
        ZonedDateTime local = t.atZone(zone);
        LocalTime time = local.toLocalTime();
        LocalDate d = local.toLocalDate();
        for (Window w : open.getOrDefault(local.getDayOfWeek(), List.of())) {
            if (!time.isBefore(w.getOpens()) && (untilMidnight(w) || time.isBefore(w.getCloses()))) {
                Instant opens = d.atTime(w.getOpens()).atZone(zone).toInstant();
                return new Instant[]{opens, chainedClose(d, w)};
            }
        }
        return null;
    }

    /** Giờ đóng của khung, nối tiếp qua các ngày có khung mở lúc 00:00. */
    private Instant chainedClose(LocalDate day, Window w) {
        LocalDate d = day;
        Window current = w;
        for (int i = 0; i < MAX_CHAINED_DAYS && untilMidnight(current); i++) {
            Window next = opensAtMidnight(d.plusDays(1));
            if (next == null) {
                break;
            }
            d = d.plusDays(1);
            current = next;
        }
        return closeOf(d, current);
    }

    private Window opensAtMidnight(LocalDate day) {
        for (Window w : open.getOrDefault(day.getDayOfWeek(), List.of())) {
            if (w.getOpens().equals(LocalTime.MIDNIGHT)) {
                return w;
            }
        }
        return null;
    }

    /** Giờ đóng thật của khung trong ngày {@code day}: 23:59 trở đi là nửa đêm (đầu ngày hôm sau). */
    private Instant closeOf(LocalDate day, Window w) {
        if (untilMidnight(w)) {
            return day.plusDays(1).atStartOfDay(zone).toInstant();
        }
        return day.atTime(w.getCloses()).atZone(zone).toInstant();
    }

    static boolean untilMidnight(Window w) {
        return !w.getCloses().isBefore(MIDNIGHT_CLOSE);
    }

    private static Map<DayOfWeek, List<Window>> group(List<StoreHour> hours, StoreHour.Kind kind) {
        Map<DayOfWeek, List<Window>> map = new EnumMap<>(DayOfWeek.class);
        for (StoreHour h : hours) {
            if (h.getKind() != kind) {
                continue;
            }
            DayOfWeek day = DayOfWeek.of(h.getDayOfWeek());
            List<Window> windows = map.get(day);
            if (windows == null) {
                windows = new ArrayList<>();
                map.put(day, windows);
            }
            windows.add(new Window(h.getOpensAt(), h.getClosesAt()));
        }
        return map;
    }
}
