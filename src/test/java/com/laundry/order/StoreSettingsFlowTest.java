package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.store.StoreDtos;
import com.laundry.store.StoreService;
import jakarta.persistence.EntityManager;
import jakarta.validation.Validator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** G39, G76: ngày nghỉ và sửa cấu hình trên PostgreSQL thật. */
class StoreSettingsFlowTest extends OrderFlowTestBase {

    @Autowired
    StoreService storeService;
    @Autowired
    Validator validator;
    @Autowired
    EntityManager em;

    @BeforeEach
    void owner() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(customer, "owner@t.local", Set.of(Role.OWNER)), null, List.of()));
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    /** Đơn giặt hộ hẹn gửi sau {@code from} phút, hạn gửi {@code to} phút. */
    private Order laundry(String stage, int from, int to) {
        Order o = order(Order.Service.LAUNDRY, null);
        o.setStatus(Order.Status.CONFIRMED);
        o.setScheduledStartAt(in(from));
        orders.saveAndFlush(o);
        jdbc.update("insert into laundry_jobs (order_id, stage, drop_off_deadline_at, price_per_kg, minimum_amount)"
                + " values (?, ?, ?, 20000, 60000)", o.getId(), stage, java.sql.Timestamp.from(in(to)));
        return o;
    }

    // ---- G39 ----

    @Test
    void aClosureOverAPaidLaundryDropOffIsRefusedWithTheOrderCode() {
        Order o = laundry("AWAITING_DROP_OFF", 300, 360);
        em.flush();
        BusinessException e = catchThrowableOfType(BusinessException.class,
                () -> storeService.addClosure(in(330), in(900), "Nghỉ lễ"));
        assertThat(e.code()).isEqualTo(ErrorCode.CONFIG_BREAKS_ORDERS);
        assertThat(e.getMessage()).contains(o.getCode());
        assertThat(e.details()).isEqualTo(Map.of("orders", List.of(o.getCode())));
    }

    @Test
    void aClosureOutsideTheDropOffWindowOrAfterTheClothesArrivedIsAccepted() {
        laundry("AWAITING_DROP_OFF", 300, 360);
        laundry("RECEIVED", 500, 560);
        em.flush();
        assertThat(storeService.addClosure(in(360), in(900), "Nghỉ lễ").getId()).isNotNull();
    }

    // ---- G66, G69 ----

    @Test
    void thePublicViewCarriesTheAmountsTheDepositIsRoundedWith() {
        assertThat(storeService.publicView().getDepositRoundingVnd()).isEqualTo(storeService.settings().getDepositRoundingVnd());
        assertThat(storeService.publicView().getMinPaymentVnd()).isEqualTo(2_000);
        assertThat(StoreService.MIN_PAYMENT_VND).isEqualTo(VoucherService.MIN_PAYABLE_VND);
    }

    @Test
    void aZeroDepositIsNotAccepted() {
        assertThat(validator.validateValue(StoreDtos.UpdateSettings.class, "depositPercent", 0)).isNotEmpty();
        assertThat(validator.validateValue(StoreDtos.UpdateSettings.class, "depositPercent", 1)).isEmpty();
    }
}
