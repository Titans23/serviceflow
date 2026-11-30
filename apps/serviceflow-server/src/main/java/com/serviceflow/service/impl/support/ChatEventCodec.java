package com.serviceflow.service.impl.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.serviceflow.model.ChatModels;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** Stores ordered business events once and projects the same IDs for history and SSE. */
public final class ChatEventCodec {
    private static final Duration CONTEXT_TTL = Duration.ofMinutes(30);
    private static final Set<String> STATE_EVENTS =
            Set.of(ChatModels.PRODUCT_STATE, ChatModels.ORDER_STATE, ChatModels.COMPARISON_STATE);
    private static final Map<String, String> CARD_FIELDS = Map.of(
            "order", "order",
            "orders", "orders",
            "order_selection_required", "orderCandidates",
            "product_selection_required", "productCandidates",
            "comparison_selection_required", "pendingComparison",
            "product_comparison", "productComparison",
            "products", "products",
            "action_required", "action",
            "ticket", "ticket");

    private final ObjectMapper mapper;

    public ChatEventCodec(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public static String legacyGuestMessageId(String sessionId, int index, String content) {
        String original = sessionId + ":" + index + ":" + content;
        return UUID.nameUUIDFromBytes(original.getBytes(StandardCharsets.UTF_8)).toString();
    }

    public String userMetadata(ChatModels.MessageRequest request) {
        ObjectNode metadata = mapper.createObjectNode().put("turnId", request.clientRequestId());
        ObjectNode selection = mapper.createObjectNode();
        if (request.comparisonSelection() != null) {
            selection.set("comparisonSelection", mapper.valueToTree(request.comparisonSelection()));
        } else if (request.orderSelection() != null) {
            selection.set("orderSelection", mapper.valueToTree(request.orderSelection()));
        } else if (request.selectedProductId() != null) {
            selection.put("productId", request.selectedProductId());
        }
        if (!selection.isEmpty()) {
            selection.put("sourceCardEventId", request.sourceCardEventId());
            metadata.putArray("events").addObject().put("name", "selection").set("data", selection);
        }
        return write(metadata);
    }

    public ObjectNode replyMetadata(
            String requestId,
            String intent,
            String question,
            List<String> citations,
            boolean degraded,
            List<RecordedEvent> events) {
        ObjectNode metadata = mapper.createObjectNode()
                .put("turnId", requestId)
                .put("intent", intent)
                .put("degraded", degraded);
        metadata.set("citations", mapper.valueToTree(citations));
        var stored = metadata.putArray("events");
        Map<String, JsonNode> changes = new LinkedHashMap<>();
        for (var event : events) {
            if ("meta".equals(event.name())) {
                metadata.set("meta", mapper.valueToTree(event.data()));
            } else if (isStateEvent(event.name())) {
                changes.put(event.name(), mapper.valueToTree(event.data()));
            } else if (CARD_FIELDS.containsKey(event.name())) {
                stored.addObject().put("name", event.name()).set("data", mapper.valueToTree(event.data()));
                if ("product_selection_required".equals(event.name())) metadata.put("productQuestion", question);
            }
        }
        if (!changes.isEmpty()) {
            metadata.put("contextExpiresAt", Instant.now().plus(CONTEXT_TTL).toEpochMilli());
            changes.forEach((name, value) -> attachState(stored, name, value));
        }
        return metadata;
    }

    public static boolean isStateEvent(String name) {
        return STATE_EVENTS.contains(name);
    }

    private void attachState(ArrayNode stored, String name, JsonNode data) {
        String card =
                switch (name) {
                    case ChatModels.COMPARISON_STATE -> "comparison_selection_required";
                    case ChatModels.ORDER_STATE -> data.isArray()
                            ? "orders"
                            : data.has("queryId") ? "order_selection_required" : "order";
                    default -> "";
                };
        // A visible card can also be the authoritative state event, so its payload is stored once.
        for (var event : stored) {
            if (event.path("name").asText().equals(card) && event.path("data").equals(data)) {
                ((ObjectNode) event).put("state", name);
                return;
            }
        }
        stored.addObject().put("name", name).put("state", name).set("data", data);
    }

    public ChatModels.ContextUpdate contextUpdate(
            String requestId, String expected, JsonNode metadata, boolean checkCurrent) {
        ObjectNode next = read(expected);
        boolean changed = false;
        for (JsonNode event : metadata.path("events")) {
            if (event.hasNonNull("state")) {
                next.put(event.get("state").asText(), requestId);
                changed = true;
            }
        }
        if (!changed && !checkCurrent) return null;
        return new ChatModels.ContextUpdate(expected, changed ? write(next) : null);
    }

    public ChatModels.ConversationContext context(
            String headsJson, boolean persistentSession, Function<String, String> loadMetadata) {
        JsonNode heads = read(headsJson);
        JsonNode product = state(heads, ChatModels.PRODUCT_STATE, persistentSession, loadMetadata)
                .data();
        ConversationEvent order = state(heads, ChatModels.ORDER_STATE, persistentSession, loadMetadata);
        ConversationEvent comparison = state(heads, ChatModels.COMPARISON_STATE, persistentSession, loadMetadata);
        List<String> orderNos = new ArrayList<>();
        if (order.data().isArray()) {
            order.data().forEach(item -> orderNos.add(item.path("orderNo").asText()));
        }
        return new ChatModels.ConversationContext(
                product.isIntegralNumber() ? product.longValue() : null,
                order.data().path("orderNo").textValue(),
                order.fresh() && order.data().has("queryId")
                        ? mapper.convertValue(order.data(), ChatModels.OrderCandidates.class)
                        : null,
                comparison.data().isObject()
                        ? mapper.convertValue(comparison.data(), ChatModels.PendingComparison.class)
                        : null,
                comparison.fresh(),
                List.copyOf(orderNos));
    }

    private ConversationEvent state(
            JsonNode heads, String name, boolean persistentSession, Function<String, String> loadMetadata) {
        String requestId = heads.path(name).textValue();
        if (requestId != null) {
            JsonNode metadata = read(loadMetadata.apply(requestId));
            boolean fresh =
                    metadata.path("contextExpiresAt").asLong() > Instant.now().toEpochMilli();
            if (fresh || persistentSession) {
                for (JsonNode event : metadata.path("events")) {
                    if (name.equals(event.path("state").asText()))
                        return new ConversationEvent(event.path("data"), fresh);
                }
            }
        }
        return new ConversationEvent(NullNode.getInstance(), false);
    }

    public ChatModels.Message forHistory(ChatModels.Message message) {
        ObjectNode metadata = read(message.metadataJson());
        var events = published(message.publicId(), message.role(), message.content(), metadata);
        for (var event : events) {
            // Older clients still read the original card fields on the history endpoint.
            if ("card".equals(event.type())) {
                metadata.set(CARD_FIELDS.get(event.name()), mapper.valueToTree(event.data()));
            }
        }
        metadata.remove("contextExpiresAt");
        metadata.set("events", mapper.valueToTree(events));
        return new ChatModels.Message(
                message.publicId(),
                message.role(),
                message.content(),
                message.intent(),
                write(metadata),
                message.createdAt());
    }

    public List<ChatModels.Event> published(String messageId, String role, String content, JsonNode metadata) {
        String turnId = metadata.path("turnId").asText(messageId);
        List<ChatModels.Event> result = new ArrayList<>();
        result.add(new ChatModels.Event(messageId + ":0", turnId, "message", role, content));
        int index = 0;
        for (var event : recorded(metadata)) {
            index++;
            if ("selection".equals(event.name())) {
                result.add(
                        new ChatModels.Event(messageId + ":" + index, turnId, "selection", event.name(), event.data()));
            } else if (CARD_FIELDS.containsKey(event.name())) {
                result.add(new ChatModels.Event(messageId + ":" + index, turnId, "card", event.name(), event.data()));
            }
        }
        return result;
    }

    private List<RecordedEvent> recorded(JsonNode metadata) {
        List<RecordedEvent> events = new ArrayList<>();
        if (metadata.path("events").isArray()) {
            for (JsonNode event : metadata.path("events")) {
                events.add(new RecordedEvent(event.path("name").asText(), event.path("data")));
            }
        } else {
            CARD_FIELDS.keySet().stream().sorted().forEach(name -> {
                String field = CARD_FIELDS.get(name);
                if (metadata.hasNonNull(field)) events.add(new RecordedEvent(name, metadata.get(field)));
            });
        }
        return events;
    }

    public ObjectNode read(String json) {
        if (json != null) {
            try {
                JsonNode value = mapper.readTree(json);
                if (value instanceof ObjectNode object) return object;
            } catch (JsonProcessingException ignored) {
                // Historical metadata is optional. The text can still be read and replayed.
            }
        }
        return mapper.createObjectNode();
    }

    public String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Cannot serialize chat events", error);
        }
    }

    public record RecordedEvent(String name, Object data) {}

    private record ConversationEvent(JsonNode data, boolean fresh) {}
}
