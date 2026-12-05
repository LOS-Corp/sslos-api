package com.laundry.order;

import com.laundry.user.User;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Khách hiện ở màn Đơn hàng: tên tài khoản nếu đơn gắn tài khoản, không thì "khách vãng lai" với số nhập ở kiosk. */
class OrderCustomerViewTest {

    @Test
    void accountOrderShowsAccountNameAndPhone() {
        User user = new User();
        user.setFullName("Nguyễn Văn A");
        user.setPhone("+84901234567");
        Order o = new Order();
        o.setCustomerId(user.getId());
        Map<UUID, User> people = new HashMap<>();
        people.put(user.getId(), user);

        OrderViews.CustomerView view = OrderViews.customerOf(o, people);

        assertThat(view.isRegistered()).isTrue();
        assertThat(view.getName()).isEqualTo("Nguyễn Văn A");
        assertThat(view.getPhone()).isEqualTo("+84901234567");
    }

    @Test
    void accountWithoutPhoneFallsBackToKioskPhone() {
        User user = new User();
        user.setFullName("Trần B");
        Order o = new Order();
        o.setCustomerId(user.getId());
        o.setGuestPhone("+84907654321");
        Map<UUID, User> people = new HashMap<>();
        people.put(user.getId(), user);

        OrderViews.CustomerView view = OrderViews.customerOf(o, people);

        assertThat(view.isRegistered()).isTrue();
        assertThat(view.getPhone()).isEqualTo("+84907654321");
    }

    @Test
    void walkInOrderIsGuestWithKioskPhone() {
        Order o = new Order();
        o.setGuestPhone("+84907654321");

        OrderViews.CustomerView view = OrderViews.customerOf(o, new HashMap<UUID, User>());

        assertThat(view.isRegistered()).isFalse();
        assertThat(view.getName()).isNull();
        assertThat(view.getPhone()).isEqualTo("+84907654321");
    }
}
