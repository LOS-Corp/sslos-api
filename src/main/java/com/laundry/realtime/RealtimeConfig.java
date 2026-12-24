package com.laundry.realtime;

import com.laundry.kiosk.KioskAuthService;
import com.laundry.security.Actor;
import com.laundry.security.AuthFilter;
import com.laundry.security.JwtService;
import com.laundry.security.Role;
import com.laundry.security.TokenGate;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Kênh realtime cho web quản lý: STOMP qua WebSocket tại {@code /ws}.
 * <ul>
 *   <li>CONNECT phải mang {@code Authorization: Bearer <JWT>} của Nhân viên / Chủ cửa hàng / Quản trị viên, hoặc
 *       {@code X-Kiosk-Key} của một kiosk đang hoạt động.</li>
 *   <li>Chỉ được SUBSCRIBE {@link #TOPICS}; client không gửi được gì lên (không có /app handler).</li>
 *   <li>Tin chỉ báo "máy / tủ / đơn X vừa đổi" ({@link RealtimePublisher}); client đọc lại REST để luôn khớp dữ liệu.
 *       {@code /topic/orders/{id}} để kiosk biết ngay tiền về / máy chạy của đơn đang hiện trên màn.</li>
 * </ul>
 */
@Configuration
@EnableWebSocketMessageBroker
@RequiredArgsConstructor
public class RealtimeConfig implements WebSocketMessageBrokerConfigurer {

    static final String MACHINES = "/topic/machines";
    static final String LOCKERS = "/topic/lockers";
    static final String ORDERS = "/topic/orders";
    /** Có tin mới trong hộp thông báo của nhân viên / chủ cửa hàng / quản trị viên: web đọc lại số chưa đọc. */
    static final String STAFF_INBOX = "/topic/staff-inbox";
    static final List<String> TOPICS = List.of(MACHINES, LOCKERS, ORDERS, STAFF_INBOX);
    static final Set<Role> OPERATORS = Set.of(Role.STAFF, Role.OWNER, Role.ADMIN);

    private final JwtService jwt;
    private final KioskAuthService kioskAuth;
    private final TokenGate tokenGate;
    private final RealtimeSessions sessions;

    @Value("${app.cors.allowed-origins:}")
    private String allowedOrigins;

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        List<String> originList = new ArrayList<>();
        for (String part : allowedOrigins.split(",")) {
            String origin = part.trim();
            if (!origin.isEmpty()) {
                originList.add(origin);
            }
        }
        String[] origins = originList.toArray(new String[0]);
        registry.addEndpoint("/ws").setAllowedOriginPatterns(origins);
    }

    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registration) {
        registration.addDecoratorFactory(sessions.decorator());
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic");
        registry.setApplicationDestinationPrefixes("/app");
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new ChannelInterceptor() {
            @Override
            public Message<?> preSend(Message<?> message, MessageChannel channel) {
                StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
                if (accessor == null || accessor.getCommand() == null) return message;
                switch (accessor.getCommand()) {
                    case CONNECT:
                        Principal principal = authenticate(accessor.getFirstNativeHeader("Authorization"),
                                accessor.getFirstNativeHeader(AuthFilter.KIOSK_HEADER));
                        accessor.setUser(principal);
                        Actor.User connected = userOf(principal);
                        if (connected != null) {
                            sessions.bind(accessor.getSessionId(), connected.getId());
                        }
                        break;
                    case SUBSCRIBE:
                        if (accessor.getUser() == null) {
                            throw new MessageDeliveryException("Chưa đăng nhập");
                        }
                        Actor.User subscriber = userOf(accessor.getUser());
                        if (subscriber != null && !tokenGate.accepts(subscriber)) {
                            throw new MessageDeliveryException("Phiên đăng nhập đã kết thúc");
                        }
                        String dest = accessor.getDestination();
                        if (dest == null || !isAllowedTopic(dest)) {
                            throw new MessageDeliveryException("Không được nghe kênh này");
                        }
                        break;
                    case SEND:
                        throw new MessageDeliveryException("Kênh chỉ nhận tin từ máy chủ");
                    default:
                        break;
                }
                return message;
            }
        });
    }

    /** Người dùng đăng nhập bằng JWT trên kết nối; null nếu là kiosk. */
    private static Actor.User userOf(Principal principal) {
        if (principal instanceof UsernamePasswordAuthenticationToken
                && ((UsernamePasswordAuthenticationToken) principal).getPrincipal() instanceof Actor.User) {
            return (Actor.User) ((UsernamePasswordAuthenticationToken) principal).getPrincipal();
        }
        return null;
    }

    /** Kênh được phép nghe: đúng một topic trong {@link #TOPICS} hoặc kênh con của nó. */
    private static boolean isAllowedTopic(String dest) {
        for (String t : TOPICS) {
            if (dest.equals(t) || dest.startsWith(t + "/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Khóa kiosk đang hoạt động, hoặc JWT hợp lệ của nhân viên / chủ cửa hàng / quản trị viên; nếu không thì từ chối
     * CONNECT.
     */
    private Principal kioskPrincipal(Actor.Kiosk kiosk) {
        return new UsernamePasswordAuthenticationToken(kiosk, null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_KIOSK")));
    }

    Principal authenticate(String header, String kioskKey) {
        if (kioskKey != null && !kioskKey.isBlank()) {
            Actor.Kiosk kiosk = kioskAuth.authenticate(kioskKey.trim());
            if (kiosk == null && !kioskAuth.disabled(kioskKey)) {
                kiosk = kioskAuth.openKiosk();
            }
            if (kiosk == null) {
                throw new MessageDeliveryException("Khóa kiosk không hợp lệ");
            }
            return kioskPrincipal(kiosk);
        }
        if (header == null || !header.startsWith("Bearer ")) {
            // Kiosk ở chế độ không khóa (app.kiosk.require-key=false).
            Actor.Kiosk openKiosk = kioskAuth.openKiosk();
            if (openKiosk == null) {
                throw new MessageDeliveryException("Thiếu token");
            }
            return kioskPrincipal(openKiosk);
        }
        Actor.User user = jwt.parse(header.substring(7).trim());
        if (user == null || !tokenGate.accepts(user) || tokenGate.mustChangePassword(user)) {
            throw new MessageDeliveryException("Token không hợp lệ hoặc đã hết hạn");
        }
        boolean operator = false;
        for (Role r : user.getRoles()) {
            if (OPERATORS.contains(r)) {
                operator = true;
                break;
            }
        }
        if (!operator) {
            throw new MessageDeliveryException("Không có quyền");
        }
        List<SimpleGrantedAuthority> authorities = new ArrayList<>();
        for (Role r : user.getRoles()) {
            authorities.add(new SimpleGrantedAuthority(r.authority()));
        }
        return new UsernamePasswordAuthenticationToken(user, null, authorities);
    }
}
