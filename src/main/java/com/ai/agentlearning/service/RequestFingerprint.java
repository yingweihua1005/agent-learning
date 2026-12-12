package com.ai.agentlearning.service;

import com.ai.agentlearning.dto.QuestionRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** 只对已校验的业务输入签名。持久化版本决定重放时采用的算法。 */
public final class RequestFingerprint {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    public static final int CURRENT = 1;

    private RequestFingerprint() {}

    // 后续已支持的业务参数统一在这里加入；问题原文只存于 user_message。
    private static Map<String, Object> extensions(QuestionRequest request) {
        return Map.of("schemaVersion", CURRENT);
    }

    public static String payload(QuestionRequest request) {
        return json(extensions(request));
    }

    public static int version(String payload) {
        try {
            return JSON.readTree(payload).required("schemaVersion").asInt(-1);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("轮次请求快照损坏", e);
        }
    }

    public static String hash(QuestionRequest request, int version) {
        String input = switch (version) {
            case 0 -> request.question(); // V4 旧绑定只有原问题的摘要
            case CURRENT -> {
                Map<String, Object> fields = new HashMap<>(extensions(request));
                fields.put("question", request.question());
                yield json(fields);
            }
            default -> throw new IllegalStateException("不支持的请求快照版本");
        };
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String json(Map<String, ?> fields) {
        try {
            return JSON.writeValueAsString(fields);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法序列化轮次参数", e);
        }
    }
}
