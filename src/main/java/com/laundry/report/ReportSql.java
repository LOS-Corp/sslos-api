package com.laundry.report;

/** Truy vấn dùng chung của các báo cáo chủ cửa hàng. */
public final class ReportSql {

    /**
     * Mọi lượt máy đã chạy: lượt khách tự giặt (order_legs) và mẻ giặt hộ (laundry_machine_runs). Mẻ giặt hộ tính tiền theo
     * kg nên giá trị lượt là 0 ({@code assisted}); mẻ hỏng giữa chừng đếm như lượt bị ngắt; mẻ giặt hộ không bao giờ do khách tự dừng.
     */
    public static final String RUNS = "(select id, machine_id, machine_type, status, started_at, finished_at, expected_end_at,\n"
            + "    cycle_minutes + extra_minutes as cycle_minutes, price_amount, stopped_by_customer, false as assisted from order_legs where started_at is not null\n"
            + " union all select id, machine_id, case step when 'WASHING' then 'WASHER' else 'DRYER' end,\n"
            + "    case status when 'FAILED' then 'INTERRUPTED' else status end, started_at, finished_at, expected_end_at,\n"
            + "    cycle_minutes, 0, false, true from laundry_machine_runs where started_at is not null) runs";

    /**
     * Một cách đếm cho mọi trang (HT7-06). Lượt = máy đã bấm chạy, gồm cả lượt bỏ dở và mẻ giặt hộ; tiền chỉ tính lượt không bỏ
     * dở; phút chạy tới lúc dừng, hoặc tới bây giờ nếu đang chạy.
     */
    public static final String STOPPED_EARLY = "runs.status in ('INTERRUPTED', 'CANCELLED')";
    public static final String RUN_VALUE = "case when runs.status in ('RUNNING', 'AWAITING_UNLOAD', 'DONE') then runs.price_amount else 0 end";
    public static final String RUN_SECONDS =
            "greatest(0, extract(epoch from (coalesce(runs.finished_at, least(runs.expected_end_at, now())) - runs.started_at)))";

    private ReportSql() {
    }
}
