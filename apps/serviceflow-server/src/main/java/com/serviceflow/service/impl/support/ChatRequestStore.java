package com.serviceflow.service.impl.support;

import com.serviceflow.exception.ErrorCode;
import com.serviceflow.exception.ServiceFlowException;
import com.serviceflow.mapper.ChatMapper;
import com.serviceflow.model.ChatModels;
import com.serviceflow.model.PreferenceModels;
import com.serviceflow.service.CustomerPreferences;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ChatRequestStore {
    private static final Duration STALE_AFTER = Duration.ofMinutes(2);

    private final ChatMapper chats;
    private final CustomerPreferences preferences;

    public ChatRequestStore(ChatMapper chats, CustomerPreferences preferences) {
        this.chats = chats;
        this.preferences = preferences;
    }

    /**
     * 为登录用户登记一次聊天请求，并决定当前调用能否获得执行权。
     *
     * <p>事务保证“登记请求、保存用户消息、关联两者”要么全部成功，要么一起回滚，避免留下不完整数据。
     */
    @Transactional
    public BeginResult begin(long sessionId, String clientRequestId, String message) {
        return begin(sessionId, clientRequestId, message, "{}");
    }

    @Transactional
    public BeginResult begin(long sessionId, String clientRequestId, String message, String userMetadata) {
        // 按请求键锁定当前行。写入的执行标识用于区分首次插入和并发提交。
        String executionId = UUID.randomUUID().toString();
        chats.insertRequest(sessionId, clientRequestId, executionId);
        ChatMapper.RequestRow request = chats.request(sessionId, clientRequestId);
        if (executionId.equals(request.executionId())) {
            String userMessageId = UUID.randomUUID().toString();
            chats.insertMessage(userMessageId, sessionId, null, "USER", message, null, userMetadata);
            chats.attachUserMessage(sessionId, clientRequestId, userMessageId);
            return new BeginResult(executionId, true, null);
        }

        // 重复请求若已经完成，则读取并返回旧答案，由上层通过 SSE 重放，避免再次调用 AI。
        if ("COMPLETED".equals(request.status())) {
            ChatModels.Message completed = chats.completed(sessionId, clientRequestId);
            if (completed != null) {
                return new BeginResult(null, false, completed);
            }
        }

        // PROCESSING 超过阈值通常意味着原执行者异常退出；条件更新成功的调用获得恢复执行权。
        Instant staleBefore = Instant.now().minus(STALE_AFTER);
        if (chats.restartRequest(sessionId, clientRequestId, executionId, staleBefore) == 1) {
            return new BeginResult(executionId, false, null);
        }

        // 请求仍由其他线程处理时明确返回冲突，防止两个 AI 调用同时生成同一条回答。
        throw inProgress();
    }

    @Transactional
    public void complete(
            long sessionId,
            String clientRequestId,
            String executionId,
            String messageId,
            String answer,
            String intent,
            String metadata) {
        complete(sessionId, clientRequestId, executionId, messageId, answer, intent, metadata, null);
    }

    @Transactional
    public void complete(
            long sessionId,
            String clientRequestId,
            String executionId,
            String messageId,
            String answer,
            String intent,
            String metadata,
            ChatModels.ContextUpdate context) {
        complete(sessionId, clientRequestId, executionId, messageId, answer, intent, metadata, context, List.of());
    }

    @Transactional
    public void complete(
            long sessionId,
            String clientRequestId,
            String executionId,
            String messageId,
            String answer,
            String intent,
            String metadata,
            ChatModels.ContextUpdate context,
            List<PreferenceModels.Edit> edits) {
        // 先锁定并校验执行权，写入消息失败时请求状态随事务回滚。
        if (chats.completeRequest(sessionId, clientRequestId, executionId, messageId) != 1) throw inProgress();
        if (context != null) {
            var current = requireEventContext(sessionId, true);
            if (!Objects.equals(current.heads(), context.expected())) throw ServiceFlowException.conversationChanged();
            if (context.next() != null) chats.updateEventContext(sessionId, context.next());
        }
        chats.insertMessage(messageId, sessionId, clientRequestId, "ASSISTANT", answer, intent, metadata);
        if (!edits.isEmpty()) preferences.saveFromChat(sessionId, clientRequestId, edits);
    }

    public String eventContext(long sessionId) {
        return requireEventContext(sessionId, false).heads();
    }

    public String completedMetadata(long sessionId, String requestId) {
        var message = chats.completed(sessionId, requestId);
        return message == null ? null : message.metadataJson();
    }

    public List<ChatModels.ContextTurn> contextTurns(
            long sessionId, String requestId, long after, Long before, int limit) {
        List<ChatModels.ContextTurn> turns =
                chats.contextTurns(sessionId, requestId, after, before, before != null, limit);
        return before == null ? turns.reversed() : turns;
    }

    public String conversationSummary(long sessionId, String requestId) {
        return chats.conversationSummary(sessionId, requestId);
    }

    public void saveConversationSummary(long sessionId, long expectedPosition, String summary) {
        chats.updateConversationSummary(sessionId, expectedPosition, summary);
    }

    private ChatMapper.EventContextRow requireEventContext(long sessionId, boolean lock) {
        var context = chats.eventContext(sessionId, lock);
        if (context == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        return context;
    }

    public void fail(long sessionId, String clientRequestId, String executionId, String errorCode) {
        chats.failRequest(sessionId, clientRequestId, executionId, errorCode);
    }

    public static ServiceFlowException inProgress() {
        return new ServiceFlowException(HttpStatus.CONFLICT, ErrorCode.REQUEST_IN_PROGRESS, "请求正在处理中", true);
    }

    public record BeginResult(String executionId, boolean firstExecution, ChatModels.Message completed) {
        public boolean started() {
            return executionId != null;
        }
    }
}
