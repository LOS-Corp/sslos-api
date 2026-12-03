package com.laundry.order;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FoundItemRulesTest {

    static final Instant FOUND = Instant.parse("2026-12-03T08:00:00Z");

    static FoundItem item(int days, int noticesSent) {
        FoundItem f = new FoundItem();
        f.setFoundAt(FOUND);
        f.setDisposeAfter(FOUND.plus(Duration.ofDays(days)));
        f.setNoticeCount(noticesSent);
        return f;
    }

    @Test
    void remindersAreSpreadEvenlyOverTheHoldingPeriod() {
        // Giữ 5 ngày, nhắc thêm 2 lần sau lần báo đầu: khoảng 1 ngày 16 giờ và 3 ngày 8 giờ sau khi nhặt.
        assertThat(FoundItemService.nextReminderAt(item(5, 1), 2))
                .isEqualTo(FOUND.plus(Duration.ofDays(5).dividedBy(3)));
        assertThat(FoundItemService.nextReminderAt(item(5, 2), 2))
                .isEqualTo(FOUND.plus(Duration.ofDays(5).multipliedBy(2).dividedBy(3)));
    }

    @Test
    void descriptionIsBuiltFromPickedCategoriesAndNote() {
        FoundItemService.ItemCount towel = new FoundItemService.ItemCount(FoundItem.Category.TOWEL, 2);
        FoundItemService.ItemCount clothes = new FoundItemService.ItemCount(FoundItem.Category.CLOTHES, 1);
        // Thứ tự cố định theo loại, gộp loại chọn trùng, ghi chú đứng sau.
        assertThat(FoundItemService.describe(List.of(towel, clothes, new FoundItemService.ItemCount(
                FoundItem.Category.TOWEL, 1)), "  áo khoác xanh ")).isEqualTo("Quần áo (1), Khăn (3) — áo khoác xanh");
        assertThat(FoundItemService.describe(List.of(clothes), null)).isEqualTo("Quần áo (1)");
        assertThat(FoundItemService.describe(null, "ví đen")).isEqualTo("ví đen");
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                FoundItemService.describe(List.of(), " ");
            }
        }).isInstanceOf(com.laundry.common.error.BusinessException.class);
    }

    @Test
    void lastReminderComesBeforeDisposal() {
        FoundItem f = item(14, 3);
        assertThat(FoundItemService.nextReminderAt(item(14, 3), 3)).isBefore(f.getDisposeAfter());
        assertThat(FoundItemService.nextReminderAt(item(1, 1), 1)).isEqualTo(FOUND.plus(Duration.ofHours(12)));
    }
}
