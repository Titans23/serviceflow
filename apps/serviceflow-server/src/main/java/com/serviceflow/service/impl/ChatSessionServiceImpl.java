package com.serviceflow.service.impl;

import static org.springframework.http.HttpStatus.NOT_FOUND;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.serviceflow.infrastructure.redis.ChatMemory;
import com.serviceflow.mapper.ChatMapper;
import com.serviceflow.model.ChatModels;
import com.serviceflow.security.CurrentPrincipal;
import com.serviceflow.service.ChatSessionService;
import com.serviceflow.service.impl.support.ChatEventCodec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public final class ChatSessionServiceImpl implements ChatSessionService {
    private static final String DEFAULT_TITLE = "新会话";
    private static final int MAX_TITLE_LENGTH = 160;

    private final ChatMapper chats;
    private final ChatMemory memory;
    private final ChatEventCodec eventCodec;

    public ChatSessionServiceImpl(ChatMapper chats, ChatMemory memory, ObjectMapper mapper) {
        this.chats = chats;
        this.memory = memory;
        this.eventCodec = new ChatEventCodec(mapper);
    }

    @Override
    public ChatModels.Session create(CurrentPrincipal principal, String title) {
        String safeTitle = normalizeTitle(title);
        if (principal.guest()) {
            String sessionId = memory.createGuestSession(principal.subject(), safeTitle);
            Instant now = Instant.now();
            return new ChatModels.Session(sessionId, safeTitle, now, now);
        }
        String sessionId = UUID.randomUUID().toString();
        chats.insertSession(sessionId, principal.requireCustomerId(), safeTitle);
        return chats.findSession(sessionId, principal.requireCustomerId());
    }

    @Override
    public List<ChatModels.Session> list(CurrentPrincipal principal) {
        return principal.guest()
                ? memory.guestSessions(principal.subject())
                : chats.listSessions(principal.requireCustomerId());
    }

    @Override
    public void deleteSessions(CurrentPrincipal principal, String sessionId) {
        if (!principal.guest()) {
            chats.deleteSessions(principal.requireCustomerId(), sessionId);
        } else if (sessionId != null) {
            memory.deleteGuestSession(principal.subject(), sessionId);
        } else {
            for (ChatModels.Session session : memory.guestSessions(principal.subject())) {
                memory.deleteGuestSession(principal.subject(), session.publicId());
            }
        }
    }

    @Override
    public List<ChatModels.Message> messages(CurrentPrincipal principal, String sessionId) {
        if (!principal.guest()) {
            return chats.messages(requireCustomerSession(principal, sessionId)).stream()
                    .map(eventCodec::forHistory)
                    .toList();
        }
        requireGuestSession(principal, sessionId);
        Instant now = Instant.now();
        var history = memory.history(principal.subject(), sessionId);
        return IntStream.range(0, history.size())
                .mapToObj(index -> {
                    var item = history.get(index);
                    String publicId = item.get("publicId");
                    if (publicId == null) {
                        String legacy = sessionId + ":" + index + ":" + item.get("content");
                        publicId = UUID.nameUUIDFromBytes(legacy.getBytes(StandardCharsets.UTF_8))
                                .toString();
                    }
                    return new ChatModels.Message(
                            publicId,
                            item.get("role"),
                            item.get("content"),
                            item.get("intent"),
                            item.getOrDefault("metadataJson", "{}"),
                            item.containsKey("createdAt") ? Instant.parse(item.get("createdAt")) : now);
                })
                .map(eventCodec::forHistory)
                .toList();
    }

    /**
     * 校验登录用户是否拥有指定会话，并将对外使用的会话 UUID 转成数据库内部主键。
     *
     * <p>查询同时使用 chat_session.public_id 和当前用户的 customer_id，既完成 ID 转换，也防止用户访问他人的会话。
     */
    @Override
    public Long requireCustomerSession(CurrentPrincipal principal, String sessionId) {
        // sessionId 来自请求 URL，对应 chat_session.public_id；返回值对应 chat_session.id。
        Long id = chats.sessionDatabaseId(sessionId, principal.requireCustomerId());
        if (id == null) {
            throw new ResponseStatusException(NOT_FOUND, "会话不存在");
        }
        return id;
    }

    @Override
    public void requireGuestSession(CurrentPrincipal principal, String sessionId) {
        if (!memory.ownsGuestSession(principal.subject(), sessionId)) {
            throw new ResponseStatusException(NOT_FOUND, "访客会话不存在或已过期");
        }
    }

    private String normalizeTitle(String title) {
        if (title == null || title.isBlank()) {
            return DEFAULT_TITLE;
        }
        String normalized = title.trim();
        return normalized.substring(0, Math.min(normalized.length(), MAX_TITLE_LENGTH));
    }
}
