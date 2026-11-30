package com.serviceflow.mapper;

import com.serviceflow.model.ChatModels;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ChatMapper {
    int insertSession(
            @Param("publicId") String publicId, @Param("customerId") long customerId, @Param("title") String title);

    ChatModels.Session findSession(@Param("publicId") String publicId, @Param("customerId") long customerId);

    List<ChatModels.Session> listSessions(@Param("customerId") long customerId);

    int deleteSessions(@Param("customerId") long customerId, @Param("publicId") String publicId);

    Long sessionDatabaseId(@Param("publicId") String publicId, @Param("customerId") long customerId);

    List<ChatModels.Message> messages(@Param("sessionId") long sessionId);

    List<ChatModels.ContextTurn> contextTurns(
            @Param("sessionId") long sessionId,
            @Param("clientRequestId") String clientRequestId,
            @Param("after") long after,
            @Param("before") Long before,
            @Param("oldestFirst") boolean oldestFirst,
            @Param("limit") int limit);

    String conversationSummary(@Param("sessionId") long sessionId, @Param("clientRequestId") String clientRequestId);

    int updateConversationSummary(
            @Param("sessionId") long sessionId, @Param("expected") long expected, @Param("summary") String summary);

    EventContextRow eventContext(@Param("sessionId") long sessionId, @Param("lock") boolean lock);

    int updateEventContext(@Param("sessionId") long sessionId, @Param("heads") String heads);

    ChatModels.Message completed(@Param("sessionId") long sessionId, @Param("clientRequestId") String clientRequestId);

    int insertMessage(
            @Param("publicId") String publicId,
            @Param("sessionId") long sessionId,
            @Param("clientRequestId") String clientRequestId,
            @Param("role") String role,
            @Param("content") String content,
            @Param("intent") String intent,
            @Param("metadata") String metadata);

    void insertRequest(
            @Param("sessionId") long sessionId,
            @Param("clientRequestId") String clientRequestId,
            @Param("executionId") String executionId);

    RequestRow request(@Param("sessionId") long sessionId, @Param("clientRequestId") String clientRequestId);

    int attachUserMessage(
            @Param("sessionId") long sessionId,
            @Param("clientRequestId") String clientRequestId,
            @Param("userMessageId") String userMessageId);

    int restartRequest(
            @Param("sessionId") long sessionId,
            @Param("clientRequestId") String clientRequestId,
            @Param("executionId") String executionId,
            @Param("staleBefore") Instant staleBefore);

    int completeRequest(
            @Param("sessionId") long sessionId,
            @Param("clientRequestId") String clientRequestId,
            @Param("executionId") String executionId,
            @Param("assistantMessageId") String assistantMessageId);

    int failRequest(
            @Param("sessionId") long sessionId,
            @Param("clientRequestId") String clientRequestId,
            @Param("executionId") String executionId,
            @Param("errorCode") String errorCode);

    record RequestRow(String status, String executionId) {}

    record EventContextRow(long sessionId, String heads) {}
}
