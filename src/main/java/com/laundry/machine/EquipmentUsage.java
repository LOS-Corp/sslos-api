package com.laundry.machine;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Máy / tủ đang vướng gì (khách, mẻ giặt hộ, đơn đã đặt, đồ trong ngăn) trước khi gỡ hoặc đổi thiết bị, đổi trạng thái,
 * đặt lại Wi-Fi. Vướng thì DEVICE_STATE, câu báo nói rõ vướng gì để người dùng biết phải làm gì trước.
 */
@Component
@RequiredArgsConstructor
public class EquipmentUsage {

    private static final int MAX_CODES = 10;

    private final JdbcTemplate jdbc;

    /** Khách đang chờ bấm START, đang chạy hoặc chờ lấy đồ; hoặc mẻ giặt hộ đang mở. */
    public void requireNoCustomer(UUID machineId) {
        requireNoLeg(machineId, "'ACTIVATED', 'RUNNING', 'AWAITING_UNLOAD'",
                " đang có khách (chờ bấm START, đang chạy hoặc chờ lấy đồ). Đợi xong lượt rồi thử lại.");
        requireNoLaundryRun(machineId);
    }

    /** Như {@link #requireNoCustomer}, và không còn đơn đã đặt trên máy. */
    public void requireNoCustomerOrBooking(UUID machineId) {
        requireNoCustomer(machineId);
        List<String> booked = jdbc.queryForList("select distinct o.code from order_legs l join orders o on o.id = l.order_id\n"
                + "where l.machine_id = ? and l.status = 'SCHEDULED' order by o.code", String.class, machineId);
        if (!booked.isEmpty()) {
            throw new BusinessException(ErrorCode.DEVICE_STATE, "Máy " + code(machineId) + " còn đơn đã đặt: " + join(booked)
                    + ". Đợi xong hoặc chuyển các đơn này sang máy khác rồi thử lại.", Map.of("orders", booked));
        }
    }

    /** Báo lỗi / ngừng máy: chỉ chặn khi máy đang chạy hoặc đang chờ START; đơn đã đặt thì hệ thống tự chuyển máy. */
    public void requireNotRunning(UUID machineId) {
        requireNoLeg(machineId, "'ACTIVATED', 'RUNNING'",
                " đang có khách (chờ bấm START hoặc đang chạy). Dừng hoặc đợi xong lượt rồi thử lại.");
        requireNoLaundryRun(machineId);
    }

    /** Tủ không còn ngăn nào đang giữ cho đơn (có đồ hoặc chờ khách gửi đồ). */
    public void requireLockerEmpty(UUID lockerId) {
        List<Integer> held = jdbc.queryForList("select distinct c.compartment_no from locker_assignments a\n"
                + "join locker_compartments c on c.id = a.compartment_id\n"
                + "where c.locker_id = ? and a.active order by c.compartment_no", Integer.class, lockerId);
        if (held.isEmpty()) return;
        List<String> names = jdbc.queryForList("select code from lockers where id = ?", String.class, lockerId);
        StringBuilder list = new StringBuilder();
        for (Integer no : held) {
            if (list.length() > 0) list.append(", ");
            list.append(no);
        }
        throw refused("Tủ " + (names.isEmpty() ? "?" : names.get(0)) + " còn ngăn đang giữ đồ hoặc giữ chỗ cho khách: ngăn "
                + list + ". Lấy đồ ra hoặc đợi khách nhận đồ rồi thử lại.");
    }

    private void requireNoLeg(UUID machineId, String statuses, String message) {
        Integer n = jdbc.queryForObject("select count(*) from order_legs where machine_id = ? and status in (" + statuses + ")",
                Integer.class, machineId);
        if (n != null && n > 0) throw refused("Máy " + code(machineId) + message);
    }

    private void requireNoLaundryRun(UUID machineId) {
        List<String> laundry = jdbc.queryForList("select distinct o.code from laundry_machine_runs r\n"
                + "join orders o on o.id = r.order_id\n"
                + "where r.machine_id = ? and r.status in ('AUTHORIZED', 'RUNNING') order by o.code", String.class, machineId);
        if (!laundry.isEmpty()) {
            throw refused("Máy " + code(machineId) + " đang dùng cho đơn giặt hộ " + join(laundry)
                    + ". Đợi xong hoặc hủy lượt chạy máy đó rồi thử lại.");
        }
    }

    private String code(UUID machineId) {
        List<String> found = jdbc.queryForList("select code from machines where id = ?", String.class, machineId);
        return found.isEmpty() ? "?" : found.get(0);
    }

    /** Danh sách mã đơn trong câu báo, tối đa {@value #MAX_CODES} mã. */
    public static String join(List<String> codes) {
        if (codes.size() <= MAX_CODES) return String.join(", ", codes);
        return String.join(", ", codes.subList(0, MAX_CODES)) + " và " + (codes.size() - MAX_CODES) + " đơn khác";
    }

    private static BusinessException refused(String message) {
        return new BusinessException(ErrorCode.DEVICE_STATE, message);
    }
}
