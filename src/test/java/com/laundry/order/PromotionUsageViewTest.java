package com.laundry.order;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** UAT B7b: lượt giữ cho đơn chờ thanh toán tách khỏi lượt đã dùng, nhưng vẫn tính vào giới hạn số lượt. */
class PromotionUsageViewTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    @Test
    void heldUseIsShownApartButStillCountsAgainstTheLimit() {
        Instant now = Instant.parse("2026-12-10T00:00:00Z");
        Promotion p = new Promotion();
        p.setCode("UATOWN5K");
        p.setName("UAT");
        p.setDiscountType(Promotion.DiscountType.AMOUNT);
        p.setAmountVnd(5000L);
        p.setStartsAt(now.minus(1, ChronoUnit.DAYS));
        p.setEndsAt(now.plus(10, ChronoUnit.DAYS));
        p.setMaxUses(1);

        PromotionService.PromotionView held = PromotionService.view(p, 0, 1, 0, ZONE, now);
        assertThat(held.getUsedCount()).isZero();
        assertThat(held.getHeldCount()).isEqualTo(1);
        assertThat(held.getDiscountVnd()).isZero();
        assertThat(held.getState()).isEqualTo(PromotionService.State.EXHAUSTED);

        PromotionService.PromotionView free = PromotionService.view(p, 0, 0, 0, ZONE, now);
        assertThat(free.getState()).isEqualTo(PromotionService.State.RUNNING);
    }
}
