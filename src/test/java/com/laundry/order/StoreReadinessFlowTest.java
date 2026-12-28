package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * BR-27 trên PostgreSQL thật: đặt máy tự phục vụ (đặt trước trên app và đặt ngay ở kiosk) chỉ được khi cửa hàng có giờ mở cửa, có
 * dịch vụ đang bật, có máy đã đặt giá và có máy online. Thiếu một điều kiện thì trả STORE_NOT_READY, nêu đúng điều kiện thiếu, và
 * không để lại đơn hay chỗ giữ máy. Các test luồng khác bỏ qua bước kiểm này nên không phủ được.
 */
class StoreReadinessFlowTest extends OrderFlowTestBase {

    @Autowired
    StoreService store;

    private StoreSettings settings;
    private UUID kiosk;

    /** Đủ cả bốn điều kiện, và chỉ nhờ máy của test: máy có sẵn trong DB không online. */
    @BeforeEach
    void readyStore() {
        jdbc.update("update devices set online = false where online");
        jdbc.update("insert into devices (id, device_type, public_key, key_fingerprint, link_state, machine_id, online)"
                + " values ('ESP-0000000000B7', 'WASHER', 'k', 'f', 'BOUND', ?, true)", w1.getId());
        jdbc.update("delete from store_hours");
        for (int d = 1; d <= 7; d++) {
            jdbc.update("insert into store_hours (kind, day_of_week, opens_at, closes_at) values ('OPEN', ?, '00:00', '23:59')", d);
        }
        settings = store.settings();
        services(true, false);
        settings.setAdvanceQuotaPercent(100);
        settings.setMaxAdvanceBookingHours(48);
        w1.setCycleMinutes(1);
        machines.saveAndFlush(w1);
        kiosk = UUID.randomUUID();
        jdbc.update("insert into kiosks (id, code, name) values (?, ?, 'Kiosk test')", kiosk, "K" + kiosk.toString().substring(0, 8));
    }

    enum Channel { APP, KIOSK }

    private Order book(Channel channel) {
        if (channel == Channel.KIOSK) return booking.createWalkIn(kiosk, Order.Service.WASH, w1.getId(), null, "0901234567").getOrder();
        Instant start = Instant.now().truncatedTo(ChronoUnit.HOURS).plus(Duration.ofHours(3));
        return booking.createAdvance(customer, Order.Service.WASH, start, w1.getId(), null);
    }

    /** Tự phục vụ (giặt, sấy, giặt sấy) và giặt hộ. */
    private void services(boolean selfService, boolean laundry) {
        settings.setWashEnabled(selfService);
        settings.setDryEnabled(selfService);
        settings.setWashDryEnabled(selfService);
        settings.setLaundryServiceEnabled(laundry);
    }

    private void assertRefused(Channel channel, ErrorCode code, String missing) {
        BusinessException e = catchThrowableOfType(BusinessException.class, () -> book(channel));
        assertThat(e).as("phải bị từ chối").isNotNull();
        assertThat(e.code()).isEqualTo(code);
        if (missing != null) assertThat(e.details()).containsEntry("checks", List.of(missing));
        assertRows(0);
    }

    private void assertRows(int expected) {
        orders.flush();
        assertThat(jdbc.queryForObject("select count(*) from orders where customer_id = ? or kiosk_id = ?", Integer.class,
                customer, kiosk)).as("đơn").isEqualTo(expected);
        assertThat(jdbc.queryForObject("select count(*) from machine_reservations where machine_id = ?", Integer.class, w1.getId()))
                .as("chỗ giữ máy").isEqualTo(expected);
    }

    @ParameterizedTest
    @EnumSource(Channel.class)
    void aReadyStoreAcceptsTheBooking(Channel channel) {
        Order o = book(channel);
        assertThat(o.getStatus()).isEqualTo(Order.Status.HOLD);
        assertRows(1);
    }

    @ParameterizedTest
    @EnumSource(Channel.class)
    void withoutOpeningHoursTheBookingIsRefused(Channel channel) {
        jdbc.update("delete from store_hours where kind = 'OPEN'");
        assertRefused(channel, ErrorCode.STORE_NOT_READY, "Chưa đặt giờ mở cửa");
    }

    @ParameterizedTest
    @EnumSource(Channel.class)
    void withEveryServiceOffTheBookingIsRefused(Channel channel) {
        services(false, false);
        assertRefused(channel, ErrorCode.STORE_NOT_READY, "Chưa bật dịch vụ nào");
    }

    @ParameterizedTest
    @EnumSource(Channel.class)
    void withoutAPricedMachineTheBookingIsRefused(Channel channel) {
        jdbc.update("update machines set price_vnd = null where price_vnd is not null");
        assertRefused(channel, ErrorCode.STORE_NOT_READY, "Chưa có máy nào có giá");
    }

    @ParameterizedTest
    @EnumSource(Channel.class)
    void withoutAnOnlineMachineTheBookingIsRefused(Channel channel) {
        jdbc.update("update devices set online = false where machine_id = ?", w1.getId());
        assertRefused(channel, ErrorCode.STORE_NOT_READY, "Chưa có máy nào online");
    }

    /** Bước kiểm sẵn sàng tính cả giặt hộ là một dịch vụ: chỉ bật giặt hộ thì đặt máy vẫn bị chặn, nhưng bằng mã SERVICE_DISABLED. */
    @ParameterizedTest
    @EnumSource(Channel.class)
    void withOnlyLaundryOnTheBookingIsRefusedAsADisabledService(Channel channel) {
        services(false, true);
        assertRefused(channel, ErrorCode.SERVICE_DISABLED, null);
    }
}
