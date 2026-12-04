package com.laundry.order;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Khách không tài khoản tra cứu đơn bằng mã đơn + số điện thoại; sai nhiều lần từ một địa chỉ thì tạm chặn. */
class TrackLookupTest {

    /** Đồng hồ chỉnh tay được để thử cửa sổ thời gian. */
    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-04T03:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    final OrderRepository orders = mock(OrderRepository.class);
    final UserRepository users = mock(UserRepository.class);
    final QrCodes qr = new QrCodes("test-secret-test-secret-test-secret-1234");
    final MutableClock clock = new MutableClock();
    final TrackLookup lookup = new TrackLookup(orders, users, qr, clock);

    private Order walkIn(String code, String phone) {
        Order o = new Order();
        o.setCode(code);
        o.setGuestPhone(phone);
        when(orders.findByCode(code)).thenReturn(Optional.of(o));
        return o;
    }

    private void assertError(ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(code);
    }

    @Test
    void walkInFindsOrderWithCodeAndLocalPhone() {
        Order o = walkIn("AB12CD", "+84912345678");

        TrackLookup.Link link = lookup.find(" ab12cd ", "0912 345 678", "1.2.3.4");

        assertThat(link.getId()).isEqualTo(o.getId());
        assertThat(qr.validTrackToken(o.getId(), link.getToken())).isTrue();
    }

    @Test
    void accountOrderMatchesAccountPhone() {
        User u = new User();
        u.setPhone("+84907654321");
        Order o = new Order();
        o.setCode("ZZ99");
        o.setCustomerId(u.getId());
        when(orders.findByCode("ZZ99")).thenReturn(Optional.of(o));
        when(users.findById(u.getId())).thenReturn(Optional.of(u));

        assertThat(lookup.find("ZZ99", "0907654321", "1.2.3.4").getId()).isEqualTo(o.getId());
    }

    @Test
    void wrongPhoneAndUnknownCodeGiveTheSameNotFound() {
        walkIn("AB12CD", "+84912345678");

        assertError(new ThrowingCallable() {
            @Override
            public void call() {
                lookup.find("AB12CD", "0912345670", "1.2.3.4");
            }
        }, ErrorCode.NOT_FOUND);
        assertError(new ThrowingCallable() {
            @Override
            public void call() {
                lookup.find("NOPE", "0912345678", "1.2.3.4");
            }
        }, ErrorCode.NOT_FOUND);
    }

    @Test
    void lastFourDigitsAreNotEnough() {
        walkIn("AB12CD", "+84912345678");

        assertError(new ThrowingCallable() {
            @Override
            public void call() {
                lookup.find("AB12CD", "5678", "1.2.3.4");
            }
        }, ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void tooManyFailuresBlockTheAddressUntilTheWindowPasses() {
        walkIn("AB12CD", "+84912345678");
        for (int i = 0; i < TrackLookup.MAX_FAILURES; i++) {
            try {
                lookup.find("AB12CD", "0900000000", "9.9.9.9");
            } catch (BusinessException expected) {
                assertThat(expected.code()).isEqualTo(ErrorCode.NOT_FOUND);
            }
        }

        // Đúng cũng bị chặn khi đã sai quá nhiều; địa chỉ khác vẫn tra được.
        assertError(new ThrowingCallable() {
            @Override
            public void call() {
                lookup.find("AB12CD", "0912345678", "9.9.9.9");
            }
        }, ErrorCode.TOO_MANY_REQUESTS);
        assertThat(lookup.find("AB12CD", "0912345678", "8.8.8.8")).isNotNull();

        clock.now = clock.now.plusSeconds(TrackLookup.WINDOW_MINUTES * 60L);
        assertThat(lookup.find("AB12CD", "0912345678", "9.9.9.9")).isNotNull();
    }
}
