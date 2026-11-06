package com.runnershigh.supervisor.realtime;

import com.runnershigh.supervisor.auth.AuthPrincipal;
import com.runnershigh.supervisor.auth.PrincipalType;
import com.runnershigh.supervisor.auth.TokenAuthService;
import java.security.Principal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.stereotype.Component;

/**
 * CONNECT 시 감독관 토큰을 확인하고, SUBSCRIBE 시 자기 기관 채널만 허용한다.
 * 클라이언트 SEND 는 받지 않는다(서버 → 감독관 단방향).
 */
@Component
public class StompAuthChannelInterceptor implements ChannelInterceptor {

    static final Pattern INSTITUTION_TOPIC = Pattern.compile("^/topic/institutions/(\\d+)/(students|alerts)$");

    private final TokenAuthService auth;

    public StompAuthChannelInterceptor(TokenAuthService auth) {
        this.auth = auth;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null || accessor.getCommand() == null) {
            return message;
        }
        StompCommand command = accessor.getCommand();
        switch (command) {
            case CONNECT -> {
                AuthPrincipal p = auth.authenticate(accessor.getFirstNativeHeader("Authorization"))
                        .filter(x -> x.type() == PrincipalType.SUPERVISOR)
                        .orElseThrow(() -> new MessageDeliveryException("UNAUTHORIZED"));
                accessor.setUser(new SupervisorStompPrincipal(p));
            }
            case SUBSCRIBE -> {
                AuthPrincipal p = principal(accessor.getUser());
                if (!allowedDestination(accessor.getDestination(), p.institutionId())) {
                    throw new MessageDeliveryException("FORBIDDEN");
                }
            }
            case SEND -> throw new MessageDeliveryException("FORBIDDEN");
            default -> {
            }
        }
        return message;
    }

    static boolean allowedDestination(String destination, long institutionId) {
        if (destination == null) {
            return false;
        }
        Matcher m = INSTITUTION_TOPIC.matcher(destination);
        return m.matches() && Long.parseLong(m.group(1)) == institutionId;
    }

    private static AuthPrincipal principal(Principal user) {
        if (user instanceof SupervisorStompPrincipal sp) {
            return sp.principal();
        }
        throw new MessageDeliveryException("UNAUTHORIZED");
    }
}
