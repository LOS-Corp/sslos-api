package com.laundry.report;

/** Truy vấn dùng chung của các báo cáo chủ cửa hàng. */
final class ReportSql {

    /**
     * Mọi lượt máy đã chạy: lượt khách tự giặt (order_legs) và mẻ giặt hộ (laundry_machine_runs). Mẻ giặt hộ tính tiền theo
     * kg nên giá trị lượt là 0; mẻ hỏng giữa chừng đếm như lượt bị ngắt; mẻ giặt hộ không bao giờ do khách tự dừng.
     */
    static final String RUNS = "(select id, machine_id, machine_type, status, started_at, finished_at, expected_end_at,\n"
            + "    cycle_minutes + extra_minutes as cycle_minutes, price_amount, stopped_by_customer from order_legs where started_at is not null\n"
            + " union all select id, machine_id, case step when 'WASHING' then 'WASHER' else 'DRYER' end,\n"
            + "    case status when 'FAILED' then 'INTERRUPTED' else status end, started_at, finished_at, expected_end_at,\n"
            + "    cycle_minutes, 0, false from laundry_machine_runs where started_at is not null) runs";

    private ReportSql() {
    }
}
