package com.laundry.common.error;

import com.laundry.machine.Machine;
import com.laundry.machine.MachineDtos;
import com.laundry.order.KioskController;
import com.laundry.order.Order;
import com.laundry.order.OrderControllers;
import com.laundry.order.Promotion;
import com.laundry.order.PromotionService;
import com.laundry.order.TrackController;
import com.laundry.wallet.WalletControllers;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.TreeSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Dữ liệu đầu vào không hợp lệ ở các API chính bị từ chối trước khi vào service (400): đặt chỗ, dùng ngay tại
 * Kiosk, tra cứu đơn, rút ví, tạo máy, tạo mã khuyến mãi. Mỗi nhóm có giá trị đúng biên, ngay dưới biên và thiếu.
 */
class RequestValidationTest {

    static ValidatorFactory factory;
    static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static Set<String> invalidFields(Object body) {
        Set<String> fields = new TreeSet<>();
        for (ConstraintViolation<Object> v : validator.validate(body)) {
            fields.add(v.getPropertyPath().toString());
        }
        return fields;
    }

    @Test
    void bookingNeedsAServiceAndNoStartTimeMeansNow() {
        assertThat(invalidFields(new OrderControllers.CustomerOrderController.CreateBody(
                Order.Service.WASH, Instant.now(), UUID.randomUUID(), null))).isEmpty();
        assertThat(invalidFields(new OrderControllers.CustomerOrderController.CreateBody(null, null, null, null)))
                .containsExactly("service");
    }

    @Test
    void walkInAtKioskNeedsAPhoneOfAtMost16Characters() {
        assertThat(invalidFields(new KioskController.WalkInBody(Order.Service.WASH, UUID.randomUUID(), null,
                "0901234567", null))).isEmpty();
        assertThat(invalidFields(new KioskController.WalkInBody(Order.Service.WASH, UUID.randomUUID(), null, " ", List.of())))
                .containsExactly("phone");
        // UAT B8a: số nước ngoài gõ trên kiosk dài tới 17 ký tự (00 + 15 số), như bước giặt hộ (tối đa 20).
        assertThat(invalidFields(new KioskController.WalkInBody(Order.Service.WASH, null, null,
                "00" + "6".repeat(15), null))).isEmpty();
        assertThat(invalidFields(new KioskController.WalkInBody(Order.Service.WASH, null, null,
                "1".repeat(21), null))).containsExactly("phone");
        assertThat(invalidFields(new KioskController.WalkInBody(null, null, null, "0901234567", null)))
                .containsExactly("service");
    }

    @Test
    void publicOrderLookupNeedsCodeAndPhone() {
        assertThat(invalidFields(new TrackController.LookupRequest("SS-0001", "0901234567"))).isEmpty();
        assertThat(invalidFields(new TrackController.LookupRequest("", ""))).containsExactly("code", "phone");
        assertThat(invalidFields(new TrackController.LookupRequest("x".repeat(33), "0901234567")))
                .containsExactly("code");
    }

    @Test
    void withdrawalBankFieldsAreRequired() {
        assertThat(invalidFields(new WalletControllers.WithdrawBody(10_000L, null, "970436", "VCB", "0123456789",
                "NGUYEN VAN A"))).isEmpty();
        assertThat(invalidFields(new WalletControllers.WithdrawBody(null, true, "970436", "VCB", "0123456789",
                "NGUYEN VAN A"))).isEmpty();
        assertThat(invalidFields(new WalletControllers.WithdrawBody(50_000L, null, "", null, "", "")))
                .containsExactly("accountName", "accountNumber", "bankBin");
        assertThat(invalidFields(new WalletControllers.WithdrawBody(50_000L, null, "12345678901", null, "1".repeat(31),
                "A"))).containsExactly("accountNumber", "bankBin");
    }

    /** VK-05: tên chủ tài khoản theo quy tắc họ tên, nhận tên in hoa không dấu như trên thẻ. */
    @Test
    void withdrawalAccountNameIsAName() {
        for (String ok : new String[]{"NGUYEN VAN A", "Nguyễn Văn Ánh", "O'NEIL J.", "CONG TY 36"}) {
            assertThat(invalidFields(new WalletControllers.WithdrawBody(50_000L, null, "970436", null, "0123456789", ok))).as(ok).isEmpty();
        }
        for (String wrong : new String[]{"12 34", "@@@", "-A", "NGUYEN <b>"}) {
            assertThat(invalidFields(new WalletControllers.WithdrawBody(50_000L, null, "970436", null, "0123456789", wrong))).as(wrong)
                    .containsExactly("accountName");
        }
    }

    @Test
    void machineCodeCapacityAndCycleAreBounded() {
        assertThat(invalidFields(new MachineDtos.CreateMachine("W-01", Machine.Type.WASHER, new BigDecimal("1.0"),
                1, false, 0, "Máy giặt 1"))).isEmpty();
        assertThat(invalidFields(new MachineDtos.CreateMachine("W-01", Machine.Type.WASHER, new BigDecimal("99.9"),
                240, false, 0, null))).isEmpty();
        assertThat(invalidFields(new MachineDtos.CreateMachine("w 01", Machine.Type.WASHER, new BigDecimal("0.9"),
                0, false, 0, null))).containsExactly("capacityKg", "code", "cycleMinutes");
        assertThat(invalidFields(new MachineDtos.CreateMachine("W01", null, new BigDecimal("100.0"), 241, false, 0,
                "x".repeat(61)))).containsExactly("capacityKg", "cycleMinutes", "displayName", "type");
    }

    @Test
    void promotionTermsRejectMissingNameDatesAndOutOfRangeLimits() {
        LocalDate d = LocalDate.of(2026, 12, 1);
        assertThat(invalidFields(new PromotionService.Terms("Giảm 10%", Promotion.DiscountType.PERCENT, null, 10,
                20_000L, 0, d, d.plusDays(30), 1, 1))).isEmpty();
        assertThat(invalidFields(new PromotionService.Terms("", null, null, null, null, -1, null, null, 0, 0)))
                .containsExactly("endDate", "maxUses", "minOrderVnd", "name", "perCustomerLimit", "startDate",
                        "type");
        assertThat(invalidFields(new PromotionService.Terms("A", Promotion.DiscountType.AMOUNT, 5_000L, null, null,
                0, d, d, null, 101))).containsExactly("perCustomerLimit");
    }
}
