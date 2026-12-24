package com.laundry;

import com.laundry.common.error.BusinessException;
import com.laundry.order.PromotionService;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.store.StoreDtos;
import com.laundry.store.StoreService;
import com.laundry.store.StoreSettings;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Khởi động toàn bộ ứng dụng trên PostgreSQL thật: Flyway chạy V1, Hibernate kiểm khớp từng cột (ddl-auto=validate).
 * CI dùng PostgreSQL trống; DB đã có dữ liệu cũng chạy được vì mỗi test tự hoàn tác (không để lại cấu hình, mã, tài khoản).
 */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
@Transactional
class ApplicationContextTest {

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StoreService store;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    PromotionService promotions;
    @Autowired
    EntityManager em;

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
        // Test hoàn tác nên không có commit: ghi xuống DB ở đây để ràng buộc và khóa ngoại vẫn được kiểm.
        em.flush();
        assertThat(jdbc.queryForObject("select grace_minutes from store_settings", Integer.class)).isEqualTo(grace);

        StoreDtos.UpdateSettings ownerPolicy = read("{\"graceMinutes\":" + (grace + 1) + ",\"reason\":\"kiểm tra\"}");
        try {
            store.update(ownerPolicy, StoreService.SettingsScope.OWNER);
            fail("Chủ cửa hàng không được đổi chính sách hệ thống");
        } catch (BusinessException expected) {
            // Đúng: chính sách hệ thống chỉ Quản trị viên đổi.
        }
    }

    /** Mã khuyến mãi: đọc JSON của trang quản lý (điều kiện lồng trong "terms"), tạo, sửa, tạm dừng; lưu theo giờ cửa hàng. */
    @Test
    void promotionsCreateUpdateAndPauseFromJson() {
        loginAsNewUser();
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String code = "KHAI" + suffix.toUpperCase();
        PromotionService.CreateBody create = mapper.readValue("{\"code\":\"khai-" + suffix + "\",\"reason\":\"mở cửa hàng\","
                + "\"terms\":{\"name\":\"Khai trương\",\"type\":\"PERCENT\",\"percent\":20,\"maxDiscountVnd\":10000,"
                + "\"minOrderVnd\":20000,\"startDate\":\"2026-12-01\",\"endDate\":\"2099-12-31\",\"maxUses\":100,"
                + "\"perCustomerLimit\":1}}", PromotionService.CreateBody.class);
        PromotionService.PromotionView created = promotions.create(create);
        assertThat(created.getCode()).isEqualTo(code);
        assertThat(created.getStartDate()).hasToString("2026-12-01");
        assertThat(created.getEndDate()).hasToString("2099-12-31");
        assertThat(created.getState()).isEqualTo(PromotionService.State.RUNNING);

        PromotionService.UpdateBody update = mapper.readValue("{\"reason\":\"đổi ưu đãi\",\"terms\":{\"name\":\"Khai trương\","
                + "\"type\":\"AMOUNT\",\"amountVnd\":15000,\"minOrderVnd\":0,\"startDate\":\"2026-12-01\","
                + "\"endDate\":\"2099-12-31\",\"maxUses\":null,\"perCustomerLimit\":2}}", PromotionService.UpdateBody.class);
        PromotionService.PromotionView updated = promotions.update(created.getId(), update);
        assertThat(updated.getAmountVnd()).isEqualTo(15000L);
        assertThat(updated.getPercent()).isNull();
        assertThat(updated.getMaxUses()).isNull();

        PromotionService.PromotionView paused = promotions.setActive(created.getId(),
                mapper.readValue("{\"active\":false,\"reason\":\"tạm ngưng\"}", PromotionService.ActiveBody.class));
        assertThat(paused.getState()).isEqualTo(PromotionService.State.PAUSED);
        assertThat(promotions.list()).extracting("code").contains(code);
        // Đếm lượt mỗi khách với tài khoản null (khách vãng lai) không lỗi kiểu tham số.
        assertThat(jdbc.queryForObject("select count(*) from promotion_redemptions where promotion_id = ? and"
                + " (customer_id = ? or phone = ?)", Long.class, created.getId(), null, "+84900000001")).isZero();
    }

    private StoreDtos.UpdateSettings read(String json) {
        return mapper.readValue(json, StoreDtos.UpdateSettings.class);
    }

    /** Người sửa cấu hình được ghi vào store_settings.updated_by (khóa ngoại tới users). */
    private void loginAsNewUser() {
        UUID userId = UUID.randomUUID();
        jdbc.update("insert into users (id, email, phone, password_hash, full_name, status) values (?, ?, ?, 'x', 'Kiểm thử', 'ACTIVE')",
                userId, "context-" + userId + "@test.local",
                String.format("+849%08d", Math.floorMod(userId.getLeastSignificantBits(), 100_000_000L)));
        Actor.User user = new Actor.User(userId, "context@test.local", Set.of(Role.ADMIN));
        List<SimpleGrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority(Role.ADMIN.authority()));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, authorities));
    }
}
