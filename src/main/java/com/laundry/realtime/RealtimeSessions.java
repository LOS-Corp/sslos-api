package com.laundry.realtime;

import com.laundry.security.SessionsEndedEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.handler.WebSocketHandlerDecoratorFactory;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Các kết nối WebSocket đang mở và tài khoản đã đăng nhập trên từng kết nối. Khi phiên của một tài khoản bị chấm dứt
 * (đổi mật khẩu, khóa, đổi vai trò, đăng xuất) thì đóng các kết nối đó; client phải kết nối lại bằng token mới.
 */
@Component
@Slf4j
public class RealtimeSessions {

    private final Map<String, WebSocketSession> sockets = new ConcurrentHashMap<String, WebSocketSession>();
    private final Map<String, UUID> owners = new ConcurrentHashMap<String, UUID>();

    /** Gắn vào /ws để biết kết nối nào đang mở. */
    WebSocketHandlerDecoratorFactory decorator() {
        return new WebSocketHandlerDecoratorFactory() {
            @Override
            public WebSocketHandler decorate(WebSocketHandler handler) {
                return new WebSocketHandlerDecorator(handler) {
                    @Override
                    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
                        sockets.put(session.getId(), session);
                        super.afterConnectionEstablished(session);
                    }

                    @Override
                    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                        sockets.remove(session.getId());
                        owners.remove(session.getId());
                        super.afterConnectionClosed(session, status);
                    }
                };
            }
        };
    }

    /** Kết nối (id phiên STOMP = id phiên WebSocket) thuộc tài khoản này. */
    void bind(String sessionId, UUID userId) {
        if (sessionId != null && userId != null) {
            owners.put(sessionId, userId);
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onSessionsEnded(SessionsEndedEvent event) {
        for (Map.Entry<String, UUID> e : owners.entrySet()) {
            if (!event.getUserId().equals(e.getValue())) {
                continue;
            }
            owners.remove(e.getKey());
            WebSocketSession socket = sockets.remove(e.getKey());
            if (socket == null || !socket.isOpen()) {
                continue;
            }
            try {
                socket.close(CloseStatus.POLICY_VIOLATION.withReason("Phiên đăng nhập đã kết thúc"));
            } catch (IOException | RuntimeException ex) {
                log.debug("Cannot close realtime session {}: {}", e.getKey(), ex.getMessage());
            }
        }
    }
}
