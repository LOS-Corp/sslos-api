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

    @Test
    void foundItemsWaitUntilThePromisedPickupTimeEnds() {
        // UAT A3a: máy xong 01:04:44, lấy đồ 2 phút → khách còn tới 01:06:44; ghi nhận lúc 01:05:50 phải chờ.
        Instant done = Instant.parse("2026-12-09T18:04:44Z");
        Instant ends = done.plus(Duration.ofMinutes(2));
        assertThat(FoundItemService.pickupEndsAt(ends, Instant.parse("2026-12-09T18:05:50Z")))
                .isEqualTo(ends);
        assertThat(FoundItemService.pickupEndsAt(ends, ends)).isNull();
        // Khách đã check-out (lượt DONE, không còn hạn lấy đồ): ghi nhận được ngay.
        assertThat(FoundItemService.pickupEndsAt(null, Instant.parse("2026-12-09T18:05:00Z"))).isNull();
    }

    @Test
    void theWasherOfAComboWaitsForTheTransferDeadlineButNotIntoTheNextBooking() {
        Instant done = Instant.parse("2026-12-09T18:00:00Z");
        Instant own = done.plus(Duration.ofMinutes(10));
        assertThat(Timeline.unloadEnd(done, 10, null, null)).isEqualTo(own);
        assertThat(Timeline.unloadEnd(done, 10, done.plusSeconds(300), done.plusSeconds(900))).isEqualTo(own);
        assertThat(Timeline.unloadEnd(done, 10, done.plusSeconds(1500), done.plusSeconds(1800))).isEqualTo(done.plusSeconds(1500));
        assertThat(Timeline.unloadEnd(done, 10, done.plusSeconds(1500), done.plusSeconds(1200))).isEqualTo(done.plusSeconds(1200));
    }

    @Test
    void internalNotesAreKeptApartAndAppended() {
        // UAT A3b: mô tả cho khách chỉ gồm loại đồ và mô tả đồ; ghi chú nội bộ nằm ở cột note, trả đồ nối thêm chứ không ghi đè.
        assertThat(FoundItemService.describe(List.of(new FoundItemService.ItemCount(FoundItem.Category.CLOTHES, 1)), null))
                .isEqualTo("Quần áo (1)");
        assertThat(FoundItemService.appendNote("khách chưa check-out", " Người nhà nhận ")).isEqualTo("khách chưa check-out\nNgười nhà nhận");
        assertThat(FoundItemService.appendNote(null, "a")).isEqualTo("a");
        assertThat(FoundItemService.appendNote("giữ nguyên", "  ")).isEqualTo("giữ nguyên");
        assertThat(FoundItemService.appendNote("x".repeat(400), "y".repeat(200))).hasSize(500).endsWith("y".repeat(200));
    }

    @Test
    void anUnownedItemNeedsTheReceiverBeforeItIsHandedOver() {
        // UAT ST1-11: đồ chưa rõ chủ không có đơn để đối chiếu, phải ghi người nhận.
        FoundItem unowned = item(5, 0);
        assertThatThrownBy(() -> FoundItemService.requireReceiver(unowned, "  "))
                .hasMessage(FoundItemService.RECEIVER_REQUIRED);
        assertThatThrownBy(() -> FoundItemService.requireReceiver(unowned, null))
                .hasMessage(FoundItemService.RECEIVER_REQUIRED);
        FoundItemService.requireReceiver(unowned, "Chị Lan 0901234567");
        FoundItem owned = item(5, 0);
        owned.setOrderId(java.util.UUID.randomUUID());
        FoundItemService.requireReceiver(owned, null);
    }
}
