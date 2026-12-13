package com.laundry.order;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;

/**
 * Ảnh chụp các khoảng giữ máy đang active trong một cửa sổ thời gian, để tính lịch trống trong bộ nhớ.
 * Khoảng của đơn HOLD đã hết hạn giữ chỗ được coi như đã nhả (job sẽ nhả thật sau).
 */
public final class ScheduleSnapshot {

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class Busy {
        private final UUID reservationId;
        private final UUID machineId;
        private final Instant start;
        private final Instant end;
        private final UUID orderId;
        private final boolean advance;

        public Busy(UUID reservationId, UUID machineId, Instant start, Instant end, UUID orderId, boolean advance) {
            this.reservationId = reservationId;
            this.machineId = machineId;
            this.start = start;
            this.end = end;
            this.orderId = orderId;
            this.advance = advance;
        }

        boolean overlaps(Instant s, Instant e) {
            return start.isBefore(e) && end.isAfter(s);
        }
    }

    private final Map<UUID, List<Busy>> byMachine = new HashMap<>();

    public ScheduleSnapshot(Collection<Busy> busy) {
        for (Busy b : busy) {
            List<Busy> list = byMachine.get(b.getMachineId());
            if (list == null) {
                list = new ArrayList<>();
                byMachine.put(b.getMachineId(), list);
            }
            list.add(b);
        }
        // Mỗi máy: sắp các khoảng theo giờ bắt đầu.
        Comparator<Busy> byStart = new Comparator<Busy>() {
            @Override
            public int compare(Busy a, Busy b) {
                return a.getStart().compareTo(b.getStart());
            }
        };
        for (List<Busy> list : byMachine.values()) {
            Collections.sort(list, byStart);
        }
    }

    /** Các khoảng giữ của một máy theo giờ bắt đầu (danh sách mới), bỏ qua khoảng của {@code ignoreOrderId}. */
    public List<Busy> of(UUID machineId, UUID ignoreOrderId) {
        List<Busy> out = new ArrayList<>();
        for (Busy b : byMachine.getOrDefault(machineId, List.of())) {
            if (ignoreOrderId == null || !ignoreOrderId.equals(b.getOrderId())) out.add(b);
        }
        return out;
    }

    /** Máy trống trong [s, e), bỏ qua khoảng của {@code ignoreOrderId} (đổi giờ / chuyển máy chính đơn đó). */
    public boolean free(UUID machineId, Instant s, Instant e, UUID ignoreOrderId) {
        for (Busy b : byMachine.getOrDefault(machineId, List.of())) {
            if (ignoreOrderId != null && ignoreOrderId.equals(b.getOrderId())) {
                continue;
            }
            if (b.overlaps(s, e)) {
                return false;
            }
        }
        return true;
    }

    /** Lúc sớm nhất trong [from, latest] máy trống đủ {@code length}; null nếu không có. */
    public Instant earliestFree(UUID machineId, Instant from, Instant latest, java.time.Duration length) {
        List<Instant> candidates = new ArrayList<>();
        candidates.add(from);
        for (Busy b : byMachine.getOrDefault(machineId, List.of())) {
            if (b.getEnd().isAfter(from) && !b.getEnd().isAfter(latest)) {
                candidates.add(b.getEnd());
            }
        }
        Collections.sort(candidates);
        for (Instant c : candidates) {
            if (free(machineId, c, c.plus(length), null)) {
                return c;
            }
        }
        return null;
    }

    /** Khoảng giữ máy bắt đầu sau {@code t} gần nhất (lượt kế tiếp). */
    public Instant nextStartAfter(UUID machineId, Instant t, UUID ignoreOrderId) {
        Instant best = null;
        for (Busy b : byMachine.getOrDefault(machineId, List.of())) {
            if (ignoreOrderId != null && ignoreOrderId.equals(b.getOrderId())) {
                continue;
            }
            if (!b.getStart().isBefore(t) && (best == null || b.getStart().isBefore(best))) {
                best = b.getStart();
            }
        }
        return best;
    }

    /** Số máy (trong {@code machineIds}) đang có khoảng giữ của đơn đặt trước chạm vào [s, e). */
    public int advanceBusyMachines(Collection<UUID> machineIds, Instant s, Instant e, UUID ignoreOrderId) {
        Set<UUID> busy = new HashSet<>();
        for (UUID id : machineIds) {
            for (Busy b : byMachine.getOrDefault(id, List.of())) {
                if (b.isAdvance() && b.overlaps(s, e) && (ignoreOrderId == null || !ignoreOrderId.equals(b.getOrderId()))) {
                    busy.add(id);
                    break;
                }
            }
        }
        return busy.size();
    }
}
