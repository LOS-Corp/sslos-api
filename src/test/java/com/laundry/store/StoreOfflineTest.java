package com.laundry.store;

import com.laundry.store.StoreDtos.Readiness;
import com.laundry.store.StoreDtos.ReadinessCheck;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** L5-18: phân biệt "mọi máy mất kết nối" với cửa hàng chưa nhận đặt lượt. */
class StoreOfflineTest {

    private static Readiness checks(boolean hours, boolean online) {
        return new Readiness(hours && online, List.of(new ReadinessCheck("OPENING_HOURS", hours, ""),
                new ReadinessCheck("ONLINE_MACHINE", online, "")));
    }

    @Test
    void onlyMissingConnectionsCountAsOffline() {
        assertThat(StoreService.onlyOffline(checks(true, false))).isTrue();
        assertThat(StoreService.onlyOffline(checks(true, true))).isFalse();
        assertThat(StoreService.onlyOffline(checks(false, false))).isFalse();
        assertThat(StoreService.onlyOffline(checks(false, true))).isFalse();
    }
}
