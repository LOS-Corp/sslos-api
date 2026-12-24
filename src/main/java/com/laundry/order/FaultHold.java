package com.laundry.order;

import java.time.Duration;
import java.time.Instant;

/**
 * Bo của máy tự báo lỗi mà không có máy thay (L4-07): lượt còn cách giờ bắt đầu hơn {@link #MINUTES} phút được giữ cho cửa hàng kịp
 * sửa; tới mốc đó máy chưa hoạt động lại thì đổi máy hoặc hủy và gửi yêu cầu hoàn tiền. Đơn chưa trả tiền thì không giữ. Câu cho khách và nhân viên nằm cả ở đây.
 */
public final class FaultHold {

    /** Mốc chót: bấy nhiêu phút trước khi khoảng giữ máy của lượt bắt đầu. Nơi duy nhất đặt con số này. */
    static final int MINUTES = 30;

    /** Đơn được giữ vì máy của lượt báo lỗi / máy đó đã hoạt động lại; data có legNo và machineId. */
    static final String HELD = "MACHINE_FAULT_HOLD";
    static final String OVER = "MACHINE_FAULT_OVER";

    private FaultHold() {
    }

    static Instant until(Instant startsAt) {
        return startsAt.minus(Duration.ofMinutes(MINUTES));
    }

    /** Tin báo khách lúc bắt đầu giữ. {@code washRan}: máy giặt của đơn giặt + sấy đã chạy nên chỉ còn lượt sấy bị ảnh hưởng. */
    static String notice(Order o, boolean dryer, boolean washRan, Instant until, Instant now) {
        String at = CheckInService.when(until, now);
        if (!dryer) {
            return "Đơn " + o.getCode() + " vẫn được giữ, cửa hàng đang kiểm tra máy. Nếu tới " + at + " (" + MINUTES + " phút trước giờ"
                    + " bắt đầu) máy chưa hoạt động lại và không có máy khác trống, đơn được hủy, không tính vi phạm, và hệ thống tự gửi"
                    + " yêu cầu hoàn tiền cho cửa hàng.";
        }
        return "Lượt sấy của đơn " + o.getCode() + " vẫn được giữ, cửa hàng đang kiểm tra máy sấy. Nếu tới " + at
                + " máy sấy chưa hoạt động lại và không có máy sấy khác trống, chỉ lượt sấy bị hủy và hệ thống tự gửi yêu"
                + " cầu hoàn tiền lượt sấy cho cửa hàng."
                + (washRan ? "" : " Nếu lúc đó bạn chưa bắt đầu giặt thì cả đơn được hủy, không tính vi phạm, và yêu cầu hoàn tiền là cho"
                + " cả đơn.");
    }

    /** Câu hiện ở đơn, trang tra đơn, app và kiosk trong lúc giữ. */
    static String note(String machineCode, boolean dryerOnly, Instant until, Instant now) {
        return "Máy " + machineCode + " đang gặp sự cố, cửa hàng đang kiểm tra. " + (dryerOnly ? "Lượt sấy" : "Đơn")
                + " vẫn được giữ. Nếu tới " + CheckInService.when(until, now) + " máy chưa hoạt động lại, "
                + (dryerOnly ? "lượt sấy" : "đơn") + " sẽ được đổi máy, hoặc hủy và gửi yêu cầu hoàn tiền cho cửa hàng.";
    }

    /** Tin báo khách khi đơn mới giữ chỗ, chưa trả tiền: không giữ chờ sửa máy, lượt giữ chỗ hủy ngay. */
    static String unpaidNotice(Order o, String machineCode) {
        return "Lượt giữ chỗ của đơn " + o.getCode() + " đã hủy vì máy " + machineCode + " gặp sự cố và không có máy khác trống. Bạn"
                + " chưa bị trừ tiền.";
    }

    /** Vì sao chưa đổi giờ được, cùng câu với web khách và app. */
    static String rescheduleBlocked(String machineCode) {
        return "Máy " + machineCode + " đang gặp sự cố nên chưa đổi giờ được. Máy hoạt động lại là đổi được.";
    }

    /** Câu cho nhân viên và chủ cửa hàng, có dấu chấm cuối. */
    static String staffNote(int orders, Instant nearest, Instant now) {
        return "Còn " + orders + " đơn đặt trước đang được giữ. Sửa máy, chạy self-test và đưa vào hoạt động trước "
                + CheckInService.when(nearest, now) + " để giữ đơn gần nhất.";
    }
}
