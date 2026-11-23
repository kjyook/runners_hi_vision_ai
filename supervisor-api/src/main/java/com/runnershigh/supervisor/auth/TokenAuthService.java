package com.runnershigh.supervisor.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 임시 Bearer 토큰 인증. 기존 학생/감독관 인증 체계가 확인되면 이 클래스만 교체한다.
 * 토큰 원문은 저장·로그하지 않는다.
 */
@Service
public class TokenAuthService {

    private final ApiTokenRepository tokens;

    public TokenAuthService(ApiTokenRepository tokens) {
        this.tokens = tokens;
    }

    @Transactional(readOnly = true)
    public Optional<AuthPrincipal> authenticate(String authorizationHeader) {
        String token = bearer(authorizationHeader);
        if (token == null) {
            return Optional.empty();
        }
        return tokens.findByTokenSha256(sha256(token))
                .filter(t -> !t.revoked())
                .map(ApiToken::toPrincipal);
    }

    static String bearer(String header) {
        if (header == null) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = trimmed.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        return null;
    }

    static String sha256(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
