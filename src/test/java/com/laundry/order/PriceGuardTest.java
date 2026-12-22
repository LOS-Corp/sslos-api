package com.laundry.order;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * N5: mã khuyến mãi theo số tiền có trần 1.000.000 đ và không giảm quá tổng đơn (UAT OWN-07); khách giữ máy với tổng
 * đã cũ thì bị từ chối PRICE_CHANGED (UAT CUP-02), không gửi tổng (mobile, kiosk) thì không kiểm.
 */
class PriceGuardTest {

    static final Instant NOW = Instant.parse("2026-12-16T03:00:00Z");

    private static Promotion amount(long vnd) {
        Promotion p = new Promotion();
        p.setCode("GIAM");
        p.setDiscountType(Promotion.DiscountType.AMOUNT);
        p.setAmountVnd(vnd);
        return p;
    }

    @Test
    void amountPromotionNeverDiscountsMoreThanTheOrderTotal() {
        assertThat(PromotionService.rawDiscount(amount(50_000), 30_000)).isEqualTo(30_000);
        assertThat(PromotionService.rawDiscount(amount(50_000), 80_000)).isEqualTo(50_000);
        assertThat(PromotionService.rawDiscount(amount(50_000), 0)).isZero();
    }

    private final PromotionRepository repo = mock(PromotionRepository.class);

    private PromotionService promotions() {
        StoreService store = mock(StoreService.class);
        StoreSettings settings = new StoreSettings();
        settings.setTimezone("Asia/Ho_Chi_Minh");
        when(store.settings()).thenReturn(settings);
        return new PromotionService(repo, mock(PromotionRedemptionRepository.class), mock(UserRepository.class), store,
                mock(AuditService.class), mock(JdbcTemplate.class), new QrCodes("secret"), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static PromotionService.CreateBody create(Promotion.DiscountType type, Long amount, Integer percent, Long max) {
        LocalDate today = LocalDate.of(2026, 12, 16);
        return new PromotionService.CreateBody("GIAMTHU", new PromotionService.Terms("Thử trần", type, amount, percent,
                max, 0, today, today.plusDays(7), null, 1), "Tạo mã");
    }

    @Test
    void amountPromotionAboveOneMillionIsRefused() {
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> promotions().create(create(Promotion.DiscountType.AMOUNT, 1_000_001L, null, null)));
        assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(e.getMessage()).isEqualTo("Số tiền giảm tối đa 1.000.000 đ");
        verify(repo, never()).saveAndFlush(any());
    }

    @Test
    void percentPromotionCapAboveOneMillionIsRefused() {
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> promotions().create(create(Promotion.DiscountType.PERCENT, null, 10, 1_000_001L)));
        assertThat(e.getMessage()).isEqualTo("Mức giảm tối đa không quá 1.000.000 đ");
        verify(repo, never()).saveAndFlush(any());
    }

    @Test
    void bookingWithAStaleTotalIsRefusedWithTheNewTotal() {
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> BookingService.requireExpectedTotal(90_000L, 100_000));
        assertThat(e.code()).isEqualTo(ErrorCode.PRICE_CHANGED);
        assertThat(e.code().status().value()).isEqualTo(409);
        assertThat(e.getMessage()).contains("100.000 đ");
        assertThat(e.details()).containsEntry("expected", 90_000L).containsEntry("actual", 100_000L);
    }

    @Test
    void bookingWithoutATotalOrWithTheSameTotalIsNotChecked() {
        assertThatCode(() -> BookingService.requireExpectedTotal(null, 100_000)).doesNotThrowAnyException();
        assertThatCode(() -> BookingService.requireExpectedTotal(100_000L, 100_000)).doesNotThrowAnyException();
    }

    @Test
    void createBodyReadsTheExpectedTotalAndOldClientsSendNone() {
        ObjectMapper json = JsonMapper.builder().build();
        OrderControllers.CustomerOrderController.CreateBody withTotal = json.readValue(
                "{\"service\":\"WASH\",\"washerId\":\"7d1f2c4e-1b9a-4c33-8f00-1234567890ab\",\"expectedTotalVnd\":90000}",
                OrderControllers.CustomerOrderController.CreateBody.class);
        assertThat(withTotal.getExpectedTotalVnd()).isEqualTo(90_000L);
        OrderControllers.CustomerOrderController.CreateBody old = json.readValue("{\"service\":\"WASH\"}",
                OrderControllers.CustomerOrderController.CreateBody.class);
        assertThat(old.getExpectedTotalVnd()).isNull();
        assertThat(old.getService()).isEqualTo(Order.Service.WASH);
    }
}
