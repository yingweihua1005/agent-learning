package com.ai.agentlearning.memory;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 单域部署的身份适配器。接受 tenant.account:SHA256(随机访问密钥)，不能用低熵密码。 */
@Component
public class MemoryIdentity extends OncePerRequestFilter {
    private final Map<String,byte[]> accounts = new HashMap<>();

    public MemoryIdentity(@Value("${ltm.accounts:}") String config) {
        if (config.isBlank()) return;
        for (String entry : config.split(",")) {
            if (!entry.matches("[a-z0-9_-]{1,32}\\.[a-z0-9_-]{1,48}:[a-f0-9]{64}"))
                throw new IllegalStateException("长期记忆账户配置格式无效");
            String[] pair = entry.split(":");
            if (accounts.put(pair[0], HexFormat.of().parseHex(pair[1])) != null)
                throw new IllegalStateException("重复账户");
        }
    }

    public static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String authenticate(String header) {
        if (header == null || !header.startsWith("Basic ")) return null;
        try {
            String[] pair = new String(Base64.getDecoder().decode(header.substring(6)),
                    StandardCharsets.UTF_8).split(":", 2);
            byte[] expected = accounts.get(pair[0]);
            if (expected != null && pair.length == 2 && pair[1].length() >= 32 &&
                    MessageDigest.isEqual(expected, HexFormat.of().parseHex(hash(pair[1]))))
                return "ltm-" + pair[0];
        } catch (IllegalArgumentException ignored) { }
        return null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        String user = "agent-learning-user";
        if (!accounts.isEmpty() && !req.getRequestURI().equals("/actuator/health")) {
            user = authenticate(req.getHeader("Authorization"));
            if (user == null) {
                res.setHeader("WWW-Authenticate", "Basic realm=\"agent\"");
                res.setStatus(401);
                return;
            }
            if (!req.getMethod().equals("GET") && !"1".equals(req.getHeader("X-Agent-Request"))) {
                res.setStatus(403);
                return;
            }
            res.setHeader("Cache-Control", "no-store");
        }
        req.setAttribute("subject", user);
        chain.doFilter(req, res);
    }
}
