package com.laundry.order;

import tools.jackson.databind.JsonNode;

import java.time.Instant;

/** Máy về "rảnh" mà không báo xong: đã xong thật, hay bị tắt / dừng giữa chừng (UAT G4; dùng chung tự phục vụ và giặt hộ). */
public final class DeviceRestart {

    private static final long NEAR_END_SECONDS = 60;

    private DeviceRestart() {
    }

    /** Bo bật lại sau khi lượt đã bắt đầu (theo {@code uptimeSeconds} bo gửi). */
    public static boolean since(JsonNode body, Instant startedAt, Instant now) {
        return startedAt != null && body.path("uptimeSeconds").isNumber()
                && now.minusSeconds(body.path("uptimeSeconds").asLong()).isAfter(startedAt);
    }

    /**
     * Còn dưới một phút thì coi như xong. Bo đã tắt rồi bật lại thì tính từ lần cuối nó còn báo đang chạy
     * ({@code lastReport}): mất điện lâu rồi có lại sau giờ dự kiến xong không có nghĩa là đã chạy xong.
     */
    public static boolean nearEnd(boolean restarted, Instant expectedEnd, Instant lastReport, Instant now) {
        if (expectedEnd == null) return !restarted;
        Instant seen = restarted && lastReport != null ? lastReport : now;
        return !expectedEnd.isAfter(seen.plusSeconds(NEAR_END_SECONDS));
    }
}
