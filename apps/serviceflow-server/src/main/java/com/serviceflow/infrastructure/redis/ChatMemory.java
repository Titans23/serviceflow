package com.serviceflow.infrastructure.redis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.serviceflow.exception.ServiceFlowException;
import com.serviceflow.model.ChatModels;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service("serviceFlowChatMemory")
public final class ChatMemory {

    private static final Duration SESSION_TTL = Duration.ofMinutes(30);
    private static final Duration REQUEST_LOCK_TTL = Duration.ofMinutes(2);
    private static final DefaultRedisScript<String> CLAIM_REQUEST = new DefaultRedisScript<>(
            """
            local completed = redis.call('GET', KEYS[1])
            if completed then return completed end
            if redis.call('SET', KEYS[2], ARGV[1], 'NX', 'PX', ARGV[2]) then return 'CLAIMED' end
            return 'IN_PROGRESS'
            """,
            String.class);
    private static final DefaultRedisScript<Long> COMPLETE_REQUEST = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('EXISTS', KEYS[4]) == 0 then return 0 end
            if ARGV[6] == '1' and (redis.call('GET', KEYS[5]) or '') ~= ARGV[7] then return -1 end
            redis.call('RPUSH', KEYS[3], ARGV[3], ARGV[4])
            redis.call('PEXPIRE', KEYS[3], ARGV[5])
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[5])
            if ARGV[8] ~= '' then redis.call('SET', KEYS[5], ARGV[8], 'PX', ARGV[5]) end
            redis.call('DEL', KEYS[1])
            return 1
            """,
            Long.class);
    private static final DefaultRedisScript<Long> SAVE_SUMMARY = new DefaultRedisScript<>(
            """
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl <= 0 or (redis.call('GET', KEYS[2]) or '') ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ttl)
            return 1
            """,
            Long.class);
    private static final DefaultRedisScript<Long> RELEASE_REQUEST = new DefaultRedisScript<>(
            """
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            return redis.call('DEL', KEYS[1])
            """,
            Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public ChatMemory(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    public String createGuestSession(String subject, String title) {
        String id = UUID.randomUUID().toString();
        String sessionTitle = title == null || title.isBlank() ? "商品咨询" : title;
        redis.opsForValue().set(sessionKey(subject, id), sessionTitle, SESSION_TTL);
        redis.opsForZSet().add(sessionIndexKey(subject), id, System.currentTimeMillis());
        redis.expire(sessionIndexKey(subject), SESSION_TTL);
        return id;
    }

    public boolean ownsGuestSession(String subject, String sessionId) {
        return Boolean.TRUE.equals(redis.hasKey(sessionKey(subject, sessionId)));
    }

    public void deleteGuestSession(String subject, String id) {
        redis.delete(List.of(
                sessionKey(subject, id),
                memoryKey(subject, id),
                eventContextKey(subject, id),
                summaryKey(subject, id)));
        redis.opsForZSet().remove(sessionIndexKey(subject), id);
    }

    public List<ChatModels.Session> guestSessions(String subject) {
        Set<String> ids = redis.opsForZSet().reverseRange(sessionIndexKey(subject), 0, -1);
        if (ids == null) {
            return List.of();
        }
        Instant now = Instant.now();
        return ids.stream()
                .filter(id -> ownsGuestSession(subject, id))
                .map(id -> new ChatModels.Session(id, redis.opsForValue().get(sessionKey(subject, id)), now, now))
                .toList();
    }

    public void append(String subject, String sessionId, String role, String content) {
        append(subject, sessionId, role, content, null);
    }

    public void append(String subject, String sessionId, String role, String content, String metadataJson) {
        try {
            String key = memoryKey(subject, sessionId);
            redis.opsForList().rightPush(key, messageJson(role, content, metadataJson));
            redis.expire(key, SESSION_TTL);
        } catch (Exception exception) {
            throw new IllegalStateException("Cannot store chat memory", exception);
        }
    }

    public List<Map<String, String>> history(String subject, String sessionId) {
        List<String> values = redis.opsForList().range(memoryKey(subject, sessionId), 0, -1);
        if (values == null || values.isEmpty()) return List.of();
        var entries = values.stream().map(this::deserializeMessage).toList();
        var keys = entries.stream()
                .filter(entry -> entry.containsKey("completedRequestId"))
                .map(entry -> completedKey(subject, sessionId, entry.get("completedRequestId")))
                .toList();
        if (keys.isEmpty()) return entries;

        // History and same-request replay read the same completed response.
        var responses = redis.opsForValue().multiGet(keys).iterator();
        List<Map<String, String>> messages = new ArrayList<>();
        for (var entry : entries) {
            if (!entry.containsKey("completedRequestId")) {
                messages.add(entry);
                continue;
            }
            String json = responses.next();
            if (json == null) continue;
            CompletedResponse response = readCompleted(json);
            var message = new LinkedHashMap<String, String>();
            message.put("publicId", response.messageId());
            message.put("createdAt", entry.get("createdAt"));
            message.put("role", "ASSISTANT");
            message.put("content", response.answer());
            message.put("intent", response.intent());
            message.put("metadataJson", response.metadataJson());
            messages.add(message);
        }
        return messages;
    }

    public GuestRequest claimGuestRequest(
            String subject, String sessionId, String clientRequestId, String executionId) {
        // 查完成结果和抢锁在同一脚本中执行，上一执行刚提交的结果会直接用于重放。
        String result = redis.execute(
                CLAIM_REQUEST,
                        List.of(
                                completedKey(subject, sessionId, clientRequestId),
                                requestKey(subject, sessionId, clientRequestId)),
                executionId, Long.toString(REQUEST_LOCK_TTL.toMillis()));
        if ("CLAIMED".equals(result)) return new GuestRequest(true, null);
        if ("IN_PROGRESS".equals(result)) return new GuestRequest(false, null);
        return new GuestRequest(false, readCompleted(result));
    }

    public boolean completeGuestRequest(
            String subject,
            String sessionId,
            String clientRequestId,
            String executionId,
            String userMessage,
            CompletedResponse response) {
        return completeGuestRequest(
                subject, sessionId, clientRequestId, executionId, userMessage, "{}", response, null);
    }

    public boolean completeGuestRequest(
            String subject,
            String sessionId,
            String clientRequestId,
            String executionId,
            String userMessage,
            String userMetadata,
            CompletedResponse response,
            ChatModels.ContextUpdate context) {
        try {
            // 仅提交成功时写入这一轮的两条历史，避免失败重试留下重复的访客提问。
            String createdAt = Instant.now().toString();
            String user = objectMapper.writeValueAsString(Map.of(
                    "publicId", UUID.randomUUID().toString(),
                    "createdAt", createdAt,
                    "role", "USER",
                    "content", userMessage,
                    "metadataJson", userMetadata));
            String assistant = objectMapper.writeValueAsString(
                    Map.of("completedRequestId", clientRequestId, "createdAt", createdAt));
            Long result = redis.execute(
                    COMPLETE_REQUEST,
                    List.of(
                            requestKey(subject, sessionId, clientRequestId),
                            completedKey(subject, sessionId, clientRequestId),
                            memoryKey(subject, sessionId),
                            sessionKey(subject, sessionId),
                            eventContextKey(subject, sessionId)),
                    executionId,
                    objectMapper.writeValueAsString(response),
                    user,
                    assistant,
                    Long.toString(SESSION_TTL.toMillis()),
                    context == null ? "0" : "1",
                    context == null ? "" : Objects.toString(context.expected(), ""),
                    context == null ? "" : Objects.toString(context.next(), ""));
            if (Long.valueOf(-1).equals(result)) throw ServiceFlowException.conversationChanged();
            return Long.valueOf(1).equals(result);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot encode completed response", exception);
        }
    }

    private CompletedResponse readCompleted(String json) {
        try {
            return objectMapper.readValue(json, CompletedResponse.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot read completed response", exception);
        }
    }

    public String eventContext(String subject, String sessionId) {
        return redis.opsForValue().get(eventContextKey(subject, sessionId));
    }

    public String conversationSummary(String subject, String sessionId) {
        return redis.opsForValue().get(summaryKey(subject, sessionId));
    }

    public void saveConversationSummary(String subject, String sessionId, String expected, String summary) {
        redis.execute(
                SAVE_SUMMARY,
                List.of(sessionKey(subject, sessionId), summaryKey(subject, sessionId)),
                Objects.toString(expected, ""),
                summary);
    }

    public String completedMetadata(String subject, String sessionId, String requestId) {
        String json = redis.opsForValue().get(completedKey(subject, sessionId, requestId));
        return json == null ? null : readCompleted(json).metadataJson();
    }

    public void releaseGuestRequest(String subject, String sessionId, String clientRequestId, String executionId) {
        redis.execute(RELEASE_REQUEST, List.of(requestKey(subject, sessionId, clientRequestId)), executionId);
    }

    private String messageJson(String role, String content, String metadataJson) throws JsonProcessingException {
        return objectMapper.writeValueAsString(
                metadataJson == null
                        ? Map.of("role", role, "content", content)
                        : Map.of("role", role, "content", content, "metadataJson", metadataJson));
    }

    private Map<String, String> deserializeMessage(String value) {
        try {
            return objectMapper.readValue(value, new TypeReference<>() {});
        } catch (Exception exception) {
            throw new IllegalStateException("Cannot read chat memory", exception);
        }
    }

    private String sessionKey(String subject, String id) {
        return "guest:session:" + subject + ':' + id;
    }

    private String sessionIndexKey(String subject) {
        return "guest:sessions:" + subject;
    }

    private String memoryKey(String subject, String id) {
        return "chat:memory:" + subject + ':' + id;
    }

    private String completedKey(String subject, String sessionId, String clientRequestId) {
        return "chat:completed:" + subject + ':' + sessionId + ':' + clientRequestId;
    }

    private String requestKey(String subject, String sessionId, String clientRequestId) {
        return "chat:request:" + subject + ':' + sessionId + ':' + clientRequestId;
    }

    private String eventContextKey(String subject, String sessionId) {
        return "chat:event-context:" + subject + ':' + sessionId;
    }

    private String summaryKey(String subject, String sessionId) {
        return "chat:summary:" + subject + ':' + sessionId;
    }

    public record GuestRequest(boolean started, CompletedResponse completed) {}

    public record CompletedResponse(
            String messageId,
            String answer,
            String intent,
            List<String> citations,
            boolean degraded,
            String metadataJson) {}
}
