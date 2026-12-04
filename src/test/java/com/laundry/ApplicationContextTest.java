package com.laundry;

import com.laundry.common.error.BusinessException;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.store.StoreDtos;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Khởi động toàn bộ ứng dụng trên PostgreSQL thật: Flyway chạy V1, Hibernate kiểm khớp từng cột (ddl-auto=validate).
 * Cần một PostgreSQL trống (CI: service postgres; máy dev: SPRING_DATASOURCE_URL trỏ tới DB test).
 */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
class ApplicationContextTest {

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StoreService store;
    @Autowired
    ObjectMapper mapper;

    @AfterEach
    void clearLogin() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void schemaMigratesAndEntitiesMatch() {
        assertThat(jdbc.queryForObject("select count(*) from store_settings", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from information_schema.tables where table_schema = 'public'",
                Integer.class)).isGreaterThan(40);
    }

    /**
     * StoreService.update duyệt các trường của UpdateSettings bằng reflection: đọc đúng JSON gửi lên, cắt khoảng trắng,
     * chỉ đổi trường có giá trị, và giữ phân quyền (Chủ cửa hàng không đổi chính sách hệ thống).
     */
    @Test
    void storeSettingsUpdateReadsEveryField() {
        loginAsNewUser();

        StoreDtos.UpdateSettings ownerBody = read("{\"name\":\"  Tiệm thử  \",\"cleanupMinutes\":7,\"reason\":\"kiểm tra\"}");
        StoreSettings afterOwner = store.update(ownerBody, StoreService.SettingsScope.OWNER);
        assertThat(afterOwner.getName()).isEqualTo("Tiệm thử");
        assertThat(afterOwner.getCleanupMinutes()).isEqualTo(7);

        int grace = afterOwner.getGraceMinutes() + 1;
        StoreDtos.UpdateSettings adminBody = read("{\"graceMinutes\":" + grace + ",\"reason\":\"kiểm tra\"}");
        StoreSettings afterAdmin = store.update(adminBody, StoreService.SettingsScope.ADMIN);
        assertThat(afterAdmin.getGraceMinutes()).isEqualTo(grace);

        StoreDtos.UpdateSettings ownerPolicy = read("{\"graceMinutes\":" + (grace + 1) + ",\"reason\":\"kiểm tra\"}");
        try {
            store.update(ownerPolicy, StoreService.SettingsScope.OWNER);
            fail("Chủ cửa hàng không được đổi chính sách hệ thống");
        } catch (BusinessException expected) {
            // Đúng: chính sách hệ thống chỉ Quản trị viên đổi.
        }
    }

    private StoreDtos.UpdateSettings read(String json) {
        return mapper.readValue(json, StoreDtos.UpdateSettings.class);
    }

    /** Người sửa cấu hình được ghi vào store_settings.updated_by (khóa ngoại tới users). */
    private void loginAsNewUser() {
        UUID userId = UUID.randomUUID();
        jdbc.update("insert into users (id, email, phone, password_hash, full_name, status) values (?, ?, ?, 'x', 'Kiểm thử', 'ACTIVE')",
                userId, "context-" + userId + "@test.local", "+84900000001");
        Actor.User user = new Actor.User(userId, "context@test.local", Set.of(Role.ADMIN));
        List<SimpleGrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority(Role.ADMIN.authority()));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, authorities));
    }
}
