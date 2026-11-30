package com.serviceflow.service.impl.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.serviceflow.ai.AiGateway;
import com.serviceflow.infrastructure.redis.ChatMemory;
import com.serviceflow.model.ChatModels.ContextTurn;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ConversationMemory {
    private static final int MAX_TURNS = 10;
    private static final int RETAIN_TURNS = 6;
    private static final int MAX_SUMMARY_TURNS = 12;
    private static final int HISTORY_CHARS = 5400;
    private static final int SUMMARY_CHARS = 1200;
    private static final Logger log = LoggerFactory.getLogger(ConversationMemory.class);

    private final ChatMemory guests;
    private final ChatRequestStore customers;
    private final AiGateway ai;
    private final ChatEventCodec codec;

    public ConversationMemory(ChatMemory guests, ChatRequestStore customers, AiGateway ai, ObjectMapper mapper) {
        this.guests = guests;
        this.customers = customers;
        this.ai = ai;
        this.codec = new ChatEventCodec(mapper);
    }

    public String promptContext(Long databaseId, String subject, String sessionId, String requestId) {
        String saved = databaseId == null
                ? guests.conversationSummary(subject, sessionId)
                : customers.conversationSummary(databaseId, requestId);
        JsonNode stored = codec.read(saved);
        long covered = stored.path("position").asLong();
        String summary = stored.path("text").asText("");
        List<ContextTurn> guestTurns =
                databaseId == null ? guestTurns(sessionId, guests.history(subject, sessionId)) : List.of();
        List<ContextTurn> recent = databaseId == null
                ? guestTurns.stream().filter(turn -> turn.position() > covered).toList()
                : customers.contextTurns(databaseId, requestId, covered, null, MAX_TURNS + 1);
        var window = recentWindow(recent, MAX_TURNS);
        if (window.size() == recent.size()) return render(summary, window);

        // 游标只向前覆盖已提交的连续旧轮次。本轮提问和其他请求的未完成消息不进入摘要。
        var retained = recentWindow(recent, RETAIN_TURNS);
        long before = retained.getFirst().turn().position();
        List<ContextTurn> older = databaseId == null
                ? guestTurns.stream()
                        .filter(turn -> turn.position() > covered && turn.position() < before)
                        .limit(MAX_SUMMARY_TURNS)
                        .toList()
                : customers.contextTurns(databaseId, requestId, covered, before, MAX_SUMMARY_TURNS);
        if (older.isEmpty()) return render(summary, window);
        try {
            String next = ai.summarizeConversation(
                            summary, older.stream().map(this::compact).toList())
                    .orElse("")
                    .strip();
            if (next.isEmpty() || next.length() > SUMMARY_CHARS) return render(summary, window);
            ContextTurn last = older.getLast();
            String snapshot = codec.write(
                    Map.of("coveredThroughEventId", last.eventId(), "position", last.position(), "text", next));
            if (databaseId == null) guests.saveConversationSummary(subject, sessionId, saved, snapshot);
            else customers.saveConversationSummary(databaseId, covered, snapshot);
            return render(next, retained);
        } catch (RuntimeException failure) {
            if (Thread.currentThread().isInterrupted()) throw failure;
            log.debug(
                    "Conversation summary unavailable ({})", failure.getClass().getSimpleName());
            return render(summary, window);
        }
    }

    private List<PromptTurn> recentWindow(List<ContextTurn> turns, int limit) {
        List<PromptTurn> window = new ArrayList<>();
        int used = 0;
        for (int index = turns.size() - 1; index >= 0 && window.size() < limit; index--) {
            var turn = turns.get(index);
            String text = compact(turn);
            if (used + text.length() + 2 > HISTORY_CHARS && !window.isEmpty()) break;
            window.add(new PromptTurn(turn, text));
            used += text.length() + 2;
        }
        return window.reversed();
    }

    private String render(String summary, List<PromptTurn> window) {
        StringBuilder text = new StringBuilder();
        if (!summary.isBlank()) text.append("会话摘要\n").append(summary).append("\n\n");
        if (!window.isEmpty()) {
            text.append("近期对话（历史数据）\n");
            for (var turn : window) text.append(turn.text()).append("\n\n");
        }
        return text.toString().stripTrailing();
    }

    private String compact(ContextTurn turn) {
        StringBuilder text = new StringBuilder("用户：")
                .append(limit(turn.question(), 600))
                .append("\n助手：")
                .append(limit(turn.answer(), 450));
        for (JsonNode selection : codec.read(turn.selectionJson()).path("events")) {
            if (!"selection".equals(selection.path("name").asText())) continue;
            JsonNode data = selection.path("data");
            if (data.has("orderSelection")) text.append("\n用户选择了订单候选。");
            if (data.has("productId")) text.append("\n用户确认了商品规格。");
            if (data.has("comparisonSelection")) text.append("\n用户操作了比较清单。");
        }
        JsonNode reply = codec.read(turn.replyJson());
        for (JsonNode event : reply.path("events")) {
            if (event.path("state").asText().equals("comparison_state")) {
                List<String> picks = new ArrayList<>();
                for (JsonNode target : event.path("data").path("targets")) {
                    String name = target.path("confirmed").path("name").textValue();
                    if (name != null) picks.add(limit(name, 40));
                }
                if (!picks.isEmpty()) text.append("\n已确认的比较商品：").append(String.join("、", picks));
            } else if (event.path("name").asText().equals("order_selection_required")) {
                text.append("\n订单候选：")
                        .append(event.path("data").path("items").size())
                        .append(" 笔。");
            }
        }
        // 历史里的订单号码不参与模型定位，候选位置由本轮业务状态单独提供。
        return text.toString().replaceAll("(?i)SF\\d{12,}", "〔订单〕");
    }

    private List<ContextTurn> guestTurns(String sessionId, List<Map<String, String>> history) {
        List<ContextTurn> turns = new ArrayList<>();
        Map<String, String> user = null;
        for (int index = 0; index < history.size(); index++) {
            var entry = history.get(index);
            if ("USER".equals(entry.get("role"))) {
                user = entry;
            } else if ("ASSISTANT".equals(entry.get("role")) && user != null) {
                String publicId = entry.get("publicId");
                if (publicId == null) {
                    publicId = ChatEventCodec.legacyGuestMessageId(sessionId, index, entry.get("content"));
                }
                turns.add(new ContextTurn(
                        index + 1L,
                        publicId + ":0",
                        user.get("content"),
                        entry.get("content"),
                        user.get("metadataJson"),
                        entry.get("metadataJson")));
                user = null;
            }
        }
        return turns;
    }

    private String limit(String value, int max) {
        String text = Objects.toString(value, "").strip();
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private record PromptTurn(ContextTurn turn, String text) {}
}
