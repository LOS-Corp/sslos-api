package com.laundry.store;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Bản chụp lịch của cửa hàng (giờ mở cửa, giờ có nhân viên, ngày nghỉ) để tính nhanh, không chạm DB.
 * Khung giờ không qua đêm (CHECK closes_at > opens_at).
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

    public boolean hasOpeningHours() {
        for (List<Window> windows : open.values()) {
            if (!windows.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Khoảng [start, end) nằm trọn trong một khung mở cửa của cùng một ngày và không chạm ngày nghỉ.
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

    /** Các khung mở cửa của một ngày (theo giờ cửa hàng), đã trừ ngày nghỉ ở mức "cả khung". */
    public List<Instant[]> openWindows(LocalDate day) {
        List<Instant[]> out = new ArrayList<>();
        for (Window w : open.getOrDefault(day.getDayOfWeek(), List.of())) {
            Instant from = day.atTime(w.getOpens()).atZone(zone).toInstant();
            Instant to = day.atTime(w.getCloses()).atZone(zone).toInstant();
            out.add(new Instant[]{from, to});
        }
        return out;
    }

    public boolean closed(Instant start, Instant end) {
        for (Closure c : closures) {
            if (c.getStartsAt().isBefore(end) && c.getEndsAt().isAfter(start)) {
                return true;
            }
        }
        return false;
    }

    /** Khung giờ mở cửa chứa t: [mở, đóng]; null nếu t nằm ngoài giờ mở cửa. */
    private Instant[] windowContaining(Instant t) {
        ZonedDateTime local = t.atZone(zone);
        LocalTime time = local.toLocalTime();
        for (Window w : open.getOrDefault(local.getDayOfWeek(), List.of())) {
            if (!time.isBefore(w.getOpens()) && time.isBefore(w.getCloses())) {
                LocalDate d = local.toLocalDate();
                Instant opens = d.atTime(w.getOpens()).atZone(zone).toInstant();
                Instant closes = d.atTime(w.getCloses()).atZone(zone).toInstant();
                return new Instant[]{opens, closes};
            }
        }
        return null;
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
