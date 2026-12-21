package com.prismgate.gateway.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.prismgate.gateway.config.GatewayProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 前置安全与 PII 敏感信息脱敏护栏服务。
 * 在请求发往第三方大模型上游前执行违禁词拦截与 PII（手机号、身份证、邮箱、API Key）自动掩码脱敏。
 */
@Service
public class GuardrailService {

    // 中国大陆 11 位手机号（保留前 3 后 4）
    private static final Pattern CN_PHONE_PATTERN =
            Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");

    // 18 位中国大陆居民身份证号（保留前 4 后 2，中间全部掩码）
    private static final Pattern CN_ID_CARD_PATTERN =
            Pattern.compile("(?<!\\d)([1-9]\\d{3})\\d{2}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{2}(\\d[\\dXx])(?!\\d)");

    // 电子邮箱（保留前缀 1-2 位与域名）
    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("([a-zA-Z0-9._%+-]{1,2})[a-zA-Z0-9._%+-]*(@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,})");

    // 疑似 OpenAI / 网关 sk- 密钥字符串
    private static final Pattern API_KEY_PATTERN =
            Pattern.compile("(?<![a-zA-Z0-9_-])(?:pg-)?sk-[a-zA-Z0-9_-]{8,}");

    private final GatewayProperties.GuardrailProperties props;
    private final Counter blockedCounter;
    private final Counter redactedCounter;

    public GuardrailService(GatewayProperties properties, MeterRegistry meterRegistry) {
        this.props = properties.guardrail();
        this.blockedCounter = Counter.builder("prismgate.guardrail.blocked.total")
                .description("安全护栏违禁词拦截总数")
                .register(meterRegistry);
        this.redactedCounter = Counter.builder("prismgate.guardrail.pii.redacted.total")
                .description("安全护栏触发 PII 脱敏的请求总数")
                .register(meterRegistry);
    }

    /**
     * 对请求 JSON 中的 messages 执行安全护栏检查与原地脱敏（操作在请求副本上，安全无副作用）。
     */
    public GuardrailResult inspectAndSanitize(ObjectNode requestJson) {
        if (requestJson == null) {
            return GuardrailResult.passed(false);
        }
        JsonNode messagesNode = requestJson.get("messages");
        if (messagesNode == null || !messagesNode.isArray()) {
            return GuardrailResult.passed(false);
        }

        boolean anyRedacted = false;
        ArrayNode messages = (ArrayNode) messagesNode;

        for (int i = 0; i < messages.size(); i++) {
            JsonNode msgNode = messages.get(i);
            if (!(msgNode instanceof ObjectNode msgObj)) {
                continue;
            }
            JsonNode contentNode = msgObj.get("content");
            if (contentNode == null || contentNode.isNull()) {
                continue;
            }

            if (contentNode.isTextual()) {
                String text = contentNode.asText();
                String matchedKeyword = findBlockedKeyword(text);
                if (matchedKeyword != null) {
                    blockedCounter.increment();
                    return GuardrailResult.blocked(matchedKeyword);
                }
                if (props.piiRedactionEnabled()) {
                    String sanitized = redactPii(text);
                    if (!sanitized.equals(text)) {
                        msgObj.put("content", sanitized);
                        anyRedacted = true;
                    }
                }
            } else if (contentNode.isArray()) {
                ArrayNode parts = (ArrayNode) contentNode;
                for (int j = 0; j < parts.size(); j++) {
                    JsonNode partNode = parts.get(j);
                    if (partNode instanceof ObjectNode partObj && partObj.has("text") && partObj.get("text").isTextual()) {
                        String text = partObj.get("text").asText();
                        String matchedKeyword = findBlockedKeyword(text);
                        if (matchedKeyword != null) {
                            blockedCounter.increment();
                            return GuardrailResult.blocked(matchedKeyword);
                        }
                        if (props.piiRedactionEnabled()) {
                            String sanitized = redactPii(text);
                            if (!sanitized.equals(text)) {
                                partObj.put("text", sanitized);
                                anyRedacted = true;
                            }
                        }
                    }
                }
            }
        }

        if (anyRedacted) {
            redactedCounter.increment();
        }
        return GuardrailResult.passed(anyRedacted);
    }

    public String redactPii(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String result = API_KEY_PATTERN.matcher(input).replaceAll("[REDACTED_KEY]");
        result = CN_ID_CARD_PATTERN.matcher(result).replaceAll("$1************$2");
        result = CN_PHONE_PATTERN.matcher(result).replaceAll("$1****$2");
        result = EMAIL_PATTERN.matcher(result).replaceAll("$1***$2");
        return result;
    }

    private String findBlockedKeyword(String text) {
        if (!props.keywordBlockEnabled() || text == null || text.isEmpty()) {
            return null;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> keywords = props.blockedKeywords();
        for (String kw : keywords) {
            if (kw != null && !kw.isBlank() && lower.contains(kw.toLowerCase(Locale.ROOT))) {
                return kw;
            }
        }
        return null;
    }

    public record GuardrailResult(
            boolean blocked,
            String matchedKeyword,
            boolean piiRedacted
    ) {
        public static GuardrailResult passed(boolean piiRedacted) {
            return new GuardrailResult(false, null, piiRedacted);
        }

        public static GuardrailResult blocked(String matchedKeyword) {
            return new GuardrailResult(true, matchedKeyword, false);
        }
    }
}
