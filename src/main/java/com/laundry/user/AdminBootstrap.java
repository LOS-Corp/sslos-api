package com.laundry.user;

import com.laundry.common.error.BusinessException;
import com.laundry.security.Role;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.Set;

/** Tạo tài khoản quản trị đầu tiên từ BOOTSTRAP_ADMIN_* nếu email đó chưa có. Không bao giờ ghi đè. */
@Component
@RequiredArgsConstructor
@Slf4j
public class AdminBootstrap {

    private final UserService users;
    private final UserRepository repository;

    @Value("${app.bootstrap.admin-email:}")
    private String email;
    @Value("${app.bootstrap.admin-password:}")
    private String password;
    @Value("${app.bootstrap.admin-phone:+84900000000}")
    private String phone;
    @Value("${app.bootstrap.admin-roles:ADMIN,OWNER}")
    private String roles;

    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        if (email == null || email.isBlank() || password == null || password.isBlank()) {
            return;
        }
        if (repository.findByEmail(email.trim()).isPresent()) {
            return;
        }
        Set<Role> set = EnumSet.noneOf(Role.class);
        for (String part : roles.split(",")) {
            String name = part.trim();
            if (!name.isEmpty()) {
                set.add(Role.valueOf(name));
            }
        }
        try {
            users.create("Quản trị", email.trim(), phone, password, set);
            log.info("Bootstrap account {} created with roles {}", email, set);
        } catch (BusinessException e) {
            // Ví dụ số điện thoại mặc định đã thuộc tài khoản khác: không làm sập ứng dụng, chỉ báo để sửa .env.
            log.warn("Bootstrap account {} not created: {}. Set BOOTSTRAP_ADMIN_PHONE to an unused number"
                    + " or use an existing admin email.", email, e.getMessage());
        }
    }
}
