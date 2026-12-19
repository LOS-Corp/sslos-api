package com.laundry.report;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Chủ cửa hàng: gợi ý vận hành bằng thống kê (quyền OWNER do rule /api/owner/** trong SecurityConfig). */
@RestController
@RequiredArgsConstructor
@Tag(name = "Chủ cửa hàng · Báo cáo")
public class InsightController {

    private final InsightService insights;

    @GetMapping("/api/owner/reports/insights")
    @Operation(summary = "Gợi ý vận hành: hiệu suất thường lệ theo thứ × giờ, khung cao / thấp điểm, tiến độ bảo trì,"
            + " lượt chạy bất thường (thống kê 8 tuần gần nhất)")
    public InsightService.Insights insights() {
        return insights.insights();
    }
}
