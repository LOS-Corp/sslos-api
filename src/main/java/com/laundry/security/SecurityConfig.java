package com.laundry.security;

import com.laundry.common.error.ApiError;
import com.laundry.common.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.config.annotation.web.configurers.CorsConfigurer;
import org.springframework.security.config.annotation.web.configurers.CsrfConfigurer;
import org.springframework.security.config.annotation.web.configurers.ExceptionHandlingConfigurer;
import org.springframework.security.config.annotation.web.configurers.FormLoginConfigurer;
import org.springframework.security.config.annotation.web.configurers.HttpBasicConfigurer;
import org.springframework.security.config.annotation.web.configurers.SessionManagementConfigurer;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Quyền theo tiền tố đường dẫn; quyền chi tiết (đơn của ai, vai trò chủ cửa hàng...) kiểm trong service.
 * <pre>
 * /api/public/**, /api/auth/(register|login|refresh|forgot-password|reset-password[/check]|resend-verification),
 * GET /api/auth/verify-email   ai cũng gọi được
 * /api/devices/register/**   bo mạch tự đăng ký      /api/payments/payos/webhook, /api/payments/sepay/(ipn|checkout/*)
 * /api/kiosk/**   kiosk          /api/staff/**  nhân viên + chủ cửa hàng
 * /api/owner/**   chủ cửa hàng   /api/admin/**  quản trị hệ thống
 * /api/admin/machines/{code}/(provisioning|pairing|self-test|commission|maintenance|unpair)   quản trị + chủ cửa hàng
 * /api/dev/**     đã đăng nhập (giả lập thanh toán: chủ phiếu thu, quản trị, chủ cửa hàng)
 * /api/**         người dùng đã đăng nhập (khách hàng: /api/me, /api/orders, /api/wallet...)
 * </pre>
 * Không khớp luật nào thì từ chối.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Value("${app.cors.allowed-origins:}")
    private String allowedOrigins;

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /** AuthFilter chỉ chạy trong chuỗi security, không chạy thêm lần nữa như servlet filter thường. */
    @Bean
    FilterRegistrationBean<AuthFilter> authFilterRegistration(AuthFilter filter) {
        FilterRegistrationBean<AuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, AuthFilter authFilter, ObjectMapper mapper)
            throws Exception {
        http.csrf(new Customizer<CsrfConfigurer<HttpSecurity>>() {
                    @Override
                    public void customize(CsrfConfigurer<HttpSecurity> csrf) {
                        csrf.disable();
                    }
                })
                .cors(new Customizer<CorsConfigurer<HttpSecurity>>() {
                    @Override
                    public void customize(CorsConfigurer<HttpSecurity> c) {
                        c.configurationSource(corsSource());
                    }
                })
                .sessionManagement(new Customizer<SessionManagementConfigurer<HttpSecurity>>() {
                    @Override
                    public void customize(SessionManagementConfigurer<HttpSecurity> s) {
                        s.sessionCreationPolicy(SessionCreationPolicy.STATELESS);
                    }
                })
                .httpBasic(new Customizer<HttpBasicConfigurer<HttpSecurity>>() {
                    @Override
                    public void customize(HttpBasicConfigurer<HttpSecurity> basic) {
                        basic.disable();
                    }
                })
                .formLogin(new Customizer<FormLoginConfigurer<HttpSecurity>>() {
                    @Override
                    public void customize(FormLoginConfigurer<HttpSecurity> form) {
                        form.disable();
                    }
                })
                .exceptionHandling(new Customizer<ExceptionHandlingConfigurer<HttpSecurity>>() {
                    @Override
                    public void customize(ExceptionHandlingConfigurer<HttpSecurity> e) {
                        e.authenticationEntryPoint(new AuthenticationEntryPoint() {
                            @Override
                            public void commence(HttpServletRequest req, HttpServletResponse res,
                                                 AuthenticationException ex) throws IOException {
                                write(mapper, req, res, ErrorCode.UNAUTHORIZED);
                            }
                        });
                        e.accessDeniedHandler(new AccessDeniedHandler() {
                            @Override
                            public void handle(HttpServletRequest req, HttpServletResponse res,
                                               AccessDeniedException ex) throws IOException {
                                write(mapper, req, res, ErrorCode.FORBIDDEN);
                            }
                        });
                    }
                })
                .authorizeHttpRequests(new Customizer<AuthorizeHttpRequestsConfigurer<HttpSecurity>
                        .AuthorizationManagerRequestMatcherRegistry>() {
                    @Override
                    public void customize(AuthorizeHttpRequestsConfigurer<HttpSecurity>
                                                  .AuthorizationManagerRequestMatcherRegistry auth) {
                        authorize(auth);
                    }
                })
                .addFilterBefore(authFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    /** Luật quyền theo đường dẫn; thứ tự các luật là thứ tự khớp. */
    private static void authorize(AuthorizeHttpRequestsConfigurer<HttpSecurity>
                                          .AuthorizationManagerRequestMatcherRegistry auth) {
        auth
                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login", "/api/auth/refresh",
                        "/api/auth/forgot-password", "/api/auth/reset-password", "/api/auth/reset-password/check",
                        "/api/auth/resend-verification")
                .permitAll()
                .requestMatchers(HttpMethod.GET, "/api/auth/verify-email").permitAll()
                .requestMatchers("/api/public/**").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/devices/register", "/api/devices/register/challenge")
                .permitAll()
                .requestMatchers(HttpMethod.POST, "/api/payments/payos/webhook", "/api/payments/sepay/ipn").permitAll()
                // Trang khách mở để chuyển sang SePay (link trong phiếu thu, mở trên trình duyệt / điện thoại).
                .requestMatchers(HttpMethod.GET, "/api/payments/sepay/checkout/*").permitAll()
                // Giả lập thanh toán: phải đăng nhập (người dùng hoặc kiosk có khóa); chủ phiếu kiểm trong SimulationController.
                .requestMatchers("/api/dev/**").authenticated()
                // Bắt tay WebSocket: xác thực JWT ở frame STOMP CONNECT (RealtimeConfig).
                .requestMatchers("/ws", "/ws/**").permitAll()
                .requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**",
                        "/actuator/health").permitAll()
                .requestMatchers("/api/kiosk/**").hasRole("KIOSK")
                // Lắp đặt máy (MachineDeploymentController, web quản lý gọi /api/admin cho cả chủ cửa hàng).
                // Quản trị viên không đụng vào máy / tủ: chỉ xem trạng thái lắp đặt.
                .requestMatchers(HttpMethod.GET, "/api/admin/machines/*/provisioning")
                .hasAnyRole(Role.ADMIN.name(), Role.OWNER.name())
                // Gắn thiết bị, self-test tại máy, đưa vào hoạt động, bảo trì, gỡ: chỉ chủ cửa hàng.
                .requestMatchers("/api/admin/machines/*/pairing", "/api/admin/machines/*/self-test",
                        "/api/admin/machines/*/commission",
                        "/api/admin/machines/*/maintenance", "/api/admin/machines/*/unpair")
                .hasRole(Role.OWNER.name())
                .requestMatchers("/api/admin/**").hasRole(Role.ADMIN.name())
                // Giá bán (giá riêng, gắn profile giá, gói sấy thêm) là việc kinh doanh: chỉ chủ cửa hàng
                // (tài liệu đăng ký: Owner đặt giá). Quản trị viên chỉ xem giá.
                .requestMatchers("/api/owner/machines/*/price", "/api/owner/machines/*/price-profile",
                        "/api/owner/machines/*/time-packs", "/api/owner/machines/*/time-packs/**")
                .hasRole(Role.OWNER.name())
                // Máy, tủ đồ (thêm, thông số, bảo trì, gắn / gỡ / thay thiết bị) là của chủ cửa hàng; gửi lệnh,
                // đổi trạng thái máy, mở ô tủ: nhân viên và chủ cửa hàng (/api/staff). Quản trị viên chỉ xem
                // (GET /api/admin/machines, /api/admin/lockers) và chạy self-test.
                // Tiền về nhưng không ghi nhận (UAT OWN-20): nhân viên xem để trả lời khách; chỉ chủ cửa hàng đánh dấu đã
                // trả lại (POST rơi xuống rule /api/owner/** bên dưới).
                .requestMatchers(HttpMethod.GET, "/api/owner/payments/rejected", "/api/owner/payments/rejected/summary")
                .hasAnyRole(Role.STAFF.name(), Role.OWNER.name())
                .requestMatchers("/api/owner/**").hasRole(Role.OWNER.name())
                .requestMatchers("/api/staff/**").hasAnyRole(Role.STAFF.name(), Role.OWNER.name())
                .requestMatchers("/api/**").hasAnyRole(Role.CUSTOMER.name(), Role.STAFF.name(),
                        Role.OWNER.name(), Role.ADMIN.name())
                .anyRequest().denyAll();
    }

    private CorsConfigurationSource corsSource() {
        CorsConfiguration config = new CorsConfiguration();
        List<String> origins = new ArrayList<>();
        for (String part : allowedOrigins.split(",")) {
            String origin = part.trim();
            if (!origin.isEmpty()) {
                origins.add(origin);
            }
        }
        config.setAllowedOriginPatterns(origins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(true);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    static void write(ObjectMapper mapper, HttpServletRequest req, HttpServletResponse res, ErrorCode code)
            throws IOException {
        res.setStatus(code.status().value());
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        res.setCharacterEncoding("UTF-8");
        mapper.writeValue(res.getOutputStream(), ApiError.of(code, code.message(), req.getRequestURI()));
    }
}
