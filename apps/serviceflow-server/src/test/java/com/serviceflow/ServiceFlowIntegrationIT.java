package com.serviceflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpStatus.OK;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.serviceflow.ai.AiGateway;
import com.serviceflow.ai.DemoAiGateway;
import com.serviceflow.exception.ServiceFlowException;
import com.serviceflow.infrastructure.redis.ChatMemory;
import com.serviceflow.mapper.OrderMapper;
import com.serviceflow.model.ChatModels;
import com.serviceflow.model.OrderModels;
import com.serviceflow.model.RefundModels;
import com.serviceflow.security.CurrentPrincipal;
import com.serviceflow.service.ChatSessionService;
import com.serviceflow.service.OrderService;
import com.serviceflow.service.RefundService;
import com.serviceflow.service.impl.support.ChatRequestStore;
import com.serviceflow.service.impl.support.ConversationMemory;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.rabbitmq.listener.simple.auto-startup=false",
            "serviceflow.knowledge.recovery-interval=1h",
            "serviceflow.outbox.poll-interval=1h"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ServiceFlowIntegrationIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("serviceflow")
            .withUsername("serviceflow")
            .withPassword("serviceflow");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management");

    private final TestRestTemplate http;
    private final JdbcTemplate jdbc;
    private final OrderService orders;
    private final OrderMapper orderMapper;
    private final PlatformTransactionManager transactions;
    private final RefundService refunds;

    @Autowired
    ServiceFlowIntegrationIT(
            TestRestTemplate http,
            JdbcTemplate jdbc,
            OrderService orders,
            OrderMapper orderMapper,
            PlatformTransactionManager transactions,
            RefundService refunds) {
        this.http = http;
        this.jdbc = jdbc;
        this.orders = orders;
        this.orderMapper = orderMapper;
        this.transactions = transactions;
        this.refunds = refunds;
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("MYSQL_HOST", MYSQL::getHost);
        registry.add("MYSQL_PORT", MYSQL::getFirstMappedPort);
        registry.add("MYSQL_DATABASE", MYSQL::getDatabaseName);
        registry.add("MYSQL_USER", MYSQL::getUsername);
        registry.add("MYSQL_PASSWORD", MYSQL::getPassword);
        registry.add("REDIS_HOST", REDIS::getHost);
        registry.add("REDIS_PORT", () -> REDIS.getMappedPort(6379));
        registry.add("RABBITMQ_HOST", RABBIT::getHost);
        registry.add("RABBITMQ_PORT", () -> RABBIT.getMappedPort(5672));
        registry.add("RABBITMQ_USER", RABBIT::getAdminUsername);
        registry.add("RABBITMQ_PASSWORD", RABBIT::getAdminPassword);
        registry.add("SERVICEFLOW_AI_MODE", () -> "demo");
        registry.add("SERVICEFLOW_RAG_MODE", () -> "demo");
        registry.add("spring.ai.model.chat", () -> "none");
        registry.add("spring.ai.model.embedding", () -> "none");
        registry.add("JWT_SECRET", () -> "integration-test-secret-with-at-least-32-bytes");
        registry.add("UPLOAD_DIR", () -> java.nio.file.Path.of("target", "integration-uploads")
                .toAbsolutePath()
                .toString());
    }

    @Test
    void applicationContextLoadsAgainstRealInfrastructure() {
        assertThat(MYSQL.isRunning()).isTrue();
        assertThat(REDIS.isRunning()).isTrue();
        assertThat(RABBIT.isRunning()).isTrue();
    }

    @Test
    void readinessIsPublicAndUp() {
        ResponseEntity<String> response = http.getForEntity("/actuator/health/readiness", String.class);

        assertThat(response.getStatusCode()).isEqualTo(OK);
        assertThat(response.getBody()).contains("\"status\":\"UP\"");
    }

    @Test
    void guestTokenCanReadProductCatalog() {
        TokenResponse token = http.postForObject("/auth/guest", null, TokenResponse.class);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token.accessToken());

        ResponseEntity<String> response = http.exchange("/products", GET, new HttpEntity<>(headers), String.class);

        assertThat(response.getStatusCode()).isEqualTo(OK);
        assertThat(response.getBody()).contains("HUAWEI Pura 80");
    }

    @Test
    void productTypoSwitchesTheManualScopeAndUnresolvedVariantClearsIt() {
        var token = http.postForObject("/auth/guest", null, TokenResponse.class);
        var headers = new HttpHeaders();
        headers.setBearerAuth(token.accessToken());
        var session = http.postForObject(
                "/chat/sessions", new HttpEntity<>(headers), com.serviceflow.model.ChatModels.Session.class);
        String path = "/chat/sessions/" + session.publicId() + "/messages/stream";
        var typo = new com.serviceflow.model.ChatModels.MessageRequest(
                "Pua 80 的屏幕呢？", UUID.randomUUID().toString(), new com.serviceflow.model.ChatModels.PageContext(2L));
        assertThat(http.postForObject(path, new HttpEntity<>(typo, headers), String.class))
                .contains("\"productIds\":[1]");

        var next = new com.serviceflow.model.ChatModels.MessageRequest(
                "这款的屏幕呢？", UUID.randomUUID().toString(), null);
        assertThat(http.postForObject(path, new HttpEntity<>(next, headers), String.class))
                .contains("\"productIds\":[1]");

        var missing = new com.serviceflow.model.ChatModels.MessageRequest(
                "苹果16promax 的屏幕呢？", UUID.randomUUID().toString(), null);
        assertThat(http.postForObject(path, new HttpEntity<>(missing, headers), String.class))
                .contains("\"productIds\":[]", "没有找到对应商品");

        var afterMissing = new com.serviceflow.model.ChatModels.MessageRequest(
                "这款的屏幕呢？", UUID.randomUUID().toString(), null);
        assertThat(http.postForObject(path, new HttpEntity<>(afterMissing, headers), String.class))
                .contains("\"productIds\":[]");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sessionDeletionIsScopedToTheOwner(
            boolean guest,
            @Autowired ChatSessionService sessions,
            @Autowired ChatMemory memory,
            @Autowired com.serviceflow.service.ActionDecisionService decisions) {
        CurrentPrincipal owner = chatPrincipal(guest);
        CurrentPrincipal other = chatPrincipal(guest);
        String first = sessions.create(owner, "first").publicId();
        String second = sessions.create(owner, "second").publicId();
        String foreign = sessions.create(other, "other").publicId();
        String pendingAction = guest
                ? null
                : decisions.prepare(
                        new com.serviceflow.model.ChatActionModels.Pending(
                                "CREATE_TICKET", owner.subject(), owner.customerId(), first, null, "help"),
                        UUID.randomUUID().toString());
        if (guest) {
            memory.append(owner.subject(), first, "USER", "history");
        } else {
            jdbc.update(
                    "INSERT INTO chat_message(public_id,session_id,role,content,metadata) VALUES(?,?,'USER','history',JSON_OBJECT())",
                    UUID.randomUUID().toString(),
                    sessions.requireCustomerSession(owner, first));
        }
        assertThat(sessions.messages(owner, first)).hasSize(1);
        sessions.deleteSessions(other, first);
        assertThat(sessions.messages(owner, first)).hasSize(1);
        sessions.deleteSessions(owner, first);
        assertThat(sessions.list(owner)).extracting("publicId").containsExactly(second);
        assertThatThrownBy(() -> sessions.messages(owner, first)).hasMessageContaining("404");
        if (!guest) {
            assertThat(decisions.decide(owner, pendingAction, "CONFIRM").actionStatus())
                    .isEqualTo("INVALIDATED");
        }
        sessions.deleteSessions(owner, null);
        sessions.deleteSessions(owner, null);
        assertThat(sessions.list(owner)).isEmpty();
        assertThatThrownBy(() -> sessions.messages(owner, second)).hasMessageContaining("404");
        assertThat(sessions.list(other)).extracting("publicId").containsExactly(foreign);
    }

    @Test
    void comparisonSelectionSurvivesPartialComparisonAndResponseReplay(@Autowired ObjectMapper mapper)
            throws Exception {
        String prefix =
                "CHECK-COMPARE-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        var skus = java.util.stream.IntStream.rangeClosed(1, 10)
                .mapToObj(index -> prefix + "-" + index)
                .toList();
        try {
            for (String sku : skus) {
                jdbc.update(
                        """
                        INSERT INTO product(sku,name,brand,model,category,specs,sale_status)
                        VALUES(?,?,'Test',?,'phone','{"storage":"128 GB"}','ON_SALE')
                        """,
                        sku,
                        sku,
                        sku);
            }
            var token = http.postForObject("/auth/guest", null, TokenResponse.class);
            var headers = new HttpHeaders();
            headers.setBearerAuth(token.accessToken());
            var session = http.postForObject("/chat/sessions", new HttpEntity<>(headers), ChatModels.Session.class);
            String path = "/chat/sessions/" + session.publicId() + "/messages";
            var start = new ChatModels.MessageRequest(
                    "对比10款手机：" + String.join("、", skus.subList(0, 8)),
                    UUID.randomUUID().toString(),
                    null);
            String started = http.postForObject(path + "/stream", new HttpEntity<>(start, headers), String.class);
            assertThat(started).contains("comparison_selection_required").doesNotContain("product_comparison");
            var history = http.exchange(path, GET, new HttpEntity<>(headers), ChatModels.Message[].class)
                    .getBody();
            var initial = mapper.readTree(history[1].metadataJson());
            var initialEvents = initial.path("events");
            assertThat(initialEvents).isEqualTo(donePayload(mapper, started).path("events"));
            String cardEventId = initialEvents.get(1).path("eventId").asText();
            var pending = initial.path("pendingComparison");
            assertThat(pending.path("targets").size()).isEqualTo(10);
            String id = pending.path("comparisonId").asText();
            String revision = pending.path("revision").asText();

            var partial = new ChatModels.MessageRequest(
                    "先比较已确认商品",
                    UUID.randomUUID().toString(),
                    null,
                    null,
                    null,
                    new ChatModels.ComparisonSelection(id, null, null, null, true, false, revision),
                    cardEventId);
            String partialResponse =
                    http.postForObject(path + "/stream", new HttpEntity<>(partial, headers), String.class);
            assertThat(partialResponse)
                    .contains("product_comparison", "comparison_selection_required", "本次比较已确认的 8 款")
                    .doesNotContain(skus.get(8), skus.get(9));
            String replayed = http.postForObject(path + "/stream", new HttpEntity<>(partial, headers), String.class);
            assertThat(replayed).contains("product_comparison", "comparison_selection_required", "\"replayed\":true");
            assertThat(donePayload(mapper, replayed).path("events"))
                    .isEqualTo(donePayload(mapper, partialResponse).path("events"));

            for (int index = 9; index >= 8; index--) {
                var complete = new ChatModels.MessageRequest(
                        "补充商品",
                        UUID.randomUUID().toString(),
                        null,
                        null,
                        null,
                        new ChatModels.ComparisonSelection(id, index, null, skus.get(index), false));
                var response = http.postForObject(path + "/stream", new HttpEntity<>(complete, headers), String.class);
                if (index == 9) {
                    assertThat(response).contains("已确认 9 款").doesNotContain("product_comparison");
                    var stale = new ChatModels.MessageRequest(
                            "补充商品",
                            UUID.randomUUID().toString(),
                            null,
                            null,
                            null,
                            new ChatModels.ComparisonSelection(id, 8, null, skus.get(8), false, false, revision),
                            cardEventId);
                    assertThat(http.postForObject(path + "/stream", new HttpEntity<>(stale, headers), String.class))
                            .contains("比较选项已更新", "comparison_selection_required")
                            .doesNotContain("product_comparison");
                } else {
                    assertThat(response).contains("product_comparison", skus.get(8), skus.get(9));
                }
            }
            history = http.exchange(path, GET, new HttpEntity<>(headers), ChatModels.Message[].class)
                    .getBody();
            var selectionEvent =
                    mapper.readTree(history[2].metadataJson()).path("events").get(1);
            assertThat(selectionEvent.path("type").asText()).isEqualTo("selection");
            assertThat(selectionEvent.path("turnId").asText()).isEqualTo(partial.clientRequestId());
            assertThat(selectionEvent.path("data").path("sourceCardEventId").asText())
                    .isEqualTo(cardEventId);
            var full = mapper.readTree(history[history.length - 1].metadataJson())
                    .path("productComparison")
                    .path("products");
            assertThat(full).extracting(item -> item.path("sku").asText()).containsExactlyElementsOf(skus);
        } finally {
            jdbc.update("DELETE FROM product WHERE sku LIKE ?", prefix + "-%");
        }
    }

    private JsonNode donePayload(ObjectMapper mapper, String stream) throws Exception {
        var done = java.util.regex.Pattern.compile("(?m)^event:done\\r?\\ndata:(.+)$")
                .matcher(stream);
        assertThat(done.find()).as("SSE completion event").isTrue();
        return mapper.readTree(done.group(1));
    }

    @Test
    void summariesAdvanceOnlyAfterSuccessfulCompressionOfCompletedTurns(
            @Autowired ChatSessionService sessions,
            @Autowired ChatRequestStore requests,
            @Autowired ChatMemory guests,
            @Autowired ObjectMapper mapper)
            throws Exception {
        var owner = chatPrincipal(false);
        String session = sessions.create(owner, "滚动摘要").publicId();
        long databaseId = sessions.requireCustomerSession(owner, session);
        List<String> completedIds = new ArrayList<>();
        for (int round = 1; round <= 12; round++) {
            String request = UUID.randomUUID().toString();
            var execution = requests.begin(databaseId, request, "完整轮次 " + round + "。");
            String reply = UUID.randomUUID().toString();
            completedIds.add(reply);
            requests.complete(databaseId, request, execution.executionId(), reply, "已经核对。", "CHAT", "{}");
        }
        requests.begin(databaseId, UUID.randomUUID().toString(), "另一轮尚未提交");
        String current = UUID.randomUUID().toString();
        requests.begin(databaseId, current, "本轮新问题");

        var ai = org.mockito.Mockito.mock(AiGateway.class);
        org.mockito.Mockito.when(ai.summarizeConversation(
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyList()))
                .thenThrow(new IllegalStateException("controlled summary failure"))
                .thenAnswer(call -> {
                    List<String> older = call.getArgument(1);
                    assertThat(older).hasSize(6);
                    assertThat(older.getFirst()).contains("完整轮次 1。");
                    assertThat(older.getLast()).contains("完整轮次 6。");
                    return Optional.of("旧需求是先选一款手机。");
                });
        var memory = new ConversationMemory(guests, requests, ai, mapper);
        assertThat(memory.promptContext(databaseId, owner.subject(), session, current))
                .contains("完整轮次 12。")
                .doesNotContain("另一轮尚未提交", "本轮新问题", "完整轮次 1。");
        assertThat(requests.conversationSummary(databaseId, current)).isNull();
        String prompt = memory.promptContext(databaseId, owner.subject(), session, current);
        assertThat(prompt)
                .contains("旧需求是先选一款手机。", "完整轮次 7。", "完整轮次 12。")
                .doesNotContain("用户：完整轮次 6。", "另一轮尚未提交", "本轮新问题");
        var summary = mapper.readTree(requests.conversationSummary(databaseId, current));
        assertThat(summary.path("coveredThroughEventId").asText()).isEqualTo(completedIds.get(5) + ":0");
        assertThat(memory.promptContext(databaseId, owner.subject(), session, current))
                .isEqualTo(prompt);
        org.mockito.Mockito.verify(ai, org.mockito.Mockito.times(2))
                .summarizeConversation(
                        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void guestSummaryKeepsTheFullEventHistoryUntilTheSessionExpires(
            @Autowired ChatMemory guests, @Autowired ChatRequestStore requests, @Autowired ObjectMapper mapper) {
        String subject = UUID.randomUUID().toString();
        String session = guests.createGuestSession(subject, "访客摘要");
        for (int round = 1; round <= 12; round++) {
            String request = UUID.randomUUID().toString();
            guests.claimGuestRequest(subject, session, request, "owner");
            var reply = new ChatMemory.CompletedResponse("reply-" + round, "已回复", "CHAT", List.of(), false, "{}");
            assertThat(guests.completeGuestRequest(subject, session, request, "owner", "访客轮次 " + round, reply))
                    .isTrue();
        }
        var memory = new ConversationMemory(guests, requests, new DemoAiGateway(), mapper);
        assertThat(memory.promptContext(null, subject, session, "incoming")).contains("会话摘要", "访客轮次 12");
        assertThat(guests.conversationSummary(subject, session)).contains("reply-6:0");
        assertThat(guests.history(subject, session)).hasSize(24);
        guests.deleteGuestSession(subject, session);
        assertThat(guests.conversationSummary(subject, session)).isNull();
    }

    @Test
    void accountPreferencesSurviveNewSessionsAndOldRequestReplayCannotUndoAnEdit(
            @Autowired com.serviceflow.security.JwtService jwt, @Autowired ObjectMapper mapper) throws Exception {
        var owner = chatPrincipal(false);
        var other = chatPrincipal(false);
        var headers = preferenceHeaders(jwt, owner);
        var otherHeaders = preferenceHeaders(jwt, other);
        String firstBrand = "Preference-A-" + UUID.randomUUID().toString().substring(0, 8);
        String secondBrand = "Preference-B-" + UUID.randomUUID().toString().substring(0, 8);
        for (var brand : List.of(firstBrand, secondBrand)) {
            jdbc.update(
                    """
                    INSERT INTO product(sku,name,brand,model,category,specs,list_price,sale_status)
                    VALUES(?,?,?,?,'phone','{"screen_size":"6.1英寸"}',1999,'ON_SALE')
                    """,
                    brand,
                    brand,
                    brand,
                    brand);
        }
        try {
            long first = jdbc.queryForObject("SELECT id FROM product WHERE sku=?", Long.class, firstBrand);
            long second = jdbc.queryForObject("SELECT id FROM product WHERE sku=?", Long.class, secondBrand);
            var session = http.postForObject("/chat/sessions", new HttpEntity<>(headers), ChatModels.Session.class);
            var path = "/chat/sessions/" + session.publicId() + "/messages";
            var remember = new ChatModels.MessageRequest(
                    "记住我的品牌偏好是 " + firstBrand, UUID.randomUUID().toString(), null);
            String original = http.postForObject(path + "/stream", new HttpEntity<>(remember, headers), String.class);
            assertThat(original).contains("已记住偏好", firstBrand).doesNotContain("event:preference_edits");
            var history = http.exchange(path, GET, new HttpEntity<>(headers), ChatModels.Message[].class)
                    .getBody();
            var stored = preferenceSettings(headers).path("preferences").get(0);
            assertThat(stored.path("value").asText()).isEqualTo(firstBrand);
            assertThat(stored.path("sourceEventId").asText()).isEqualTo(history[0].publicId() + ":0");
            assertThat(preferenceSettings(otherHeaders).path("preferences").isEmpty())
                    .isTrue();

            var next = http.postForObject("/chat/sessions", new HttpEntity<>(headers), ChatModels.Session.class);
            String nextPath = "/chat/sessions/" + next.publicId() + "/messages/stream";
            var recommend =
                    new ChatModels.MessageRequest("推荐手机", UUID.randomUUID().toString(), null);
            assertThat(firstRecommendedProduct(
                            mapper, http.postForObject(nextPath, new HttpEntity<>(recommend, headers), String.class)))
                    .isEqualTo(first);

            var update = new HttpEntity<>(java.util.Map.of("value", secondBrand), headers);
            assertThat(http.exchange(
                                    "/me/preferences/BRAND",
                                    org.springframework.http.HttpMethod.PUT,
                                    update,
                                    Void.class)
                            .getStatusCode()
                            .value())
                    .isEqualTo(204);
            String replay = http.postForObject(path + "/stream", new HttpEntity<>(remember, headers), String.class);
            assertThat(donePayload(mapper, replay).path("messageId"))
                    .isEqualTo(donePayload(mapper, original).path("messageId"));
            assertThat(preferenceSettings(headers)
                            .path("preferences")
                            .get(0)
                            .path("value")
                            .asText())
                    .isEqualTo(secondBrand);
            var rerecommend =
                    new ChatModels.MessageRequest("推荐手机", UUID.randomUUID().toString(), null);
            assertThat(firstRecommendedProduct(
                            mapper, http.postForObject(nextPath, new HttpEntity<>(rerecommend, headers), String.class)))
                    .isEqualTo(second);
            assertThat(http.exchange(
                                    "/me/preferences/BRAND",
                                    org.springframework.http.HttpMethod.DELETE,
                                    new HttpEntity<>(headers),
                                    Void.class)
                            .getStatusCode()
                            .value())
                    .isEqualTo(204);
            assertThat(preferenceSettings(headers).path("preferences").isEmpty())
                    .isTrue();

            for (int repeat = 0; repeat < 2; repeat++) {
                assertThat(http.postForEntity("/me/preferences/views/" + second, new HttpEntity<>(headers), Void.class)
                                .getStatusCode()
                                .value())
                        .isEqualTo(204);
            }
            var interest = preferenceSettings(headers).path("interests").get(0);
            assertThat(interest.path("brand").asText()).isEqualTo(secondBrand);
            assertThat(interest.path("views").asInt()).isOne();
            var fromVisits =
                    new ChatModels.MessageRequest("推荐手机", UUID.randomUUID().toString(), null);
            assertThat(firstRecommendedProduct(
                            mapper, http.postForObject(nextPath, new HttpEntity<>(fromVisits, headers), String.class)))
                    .isEqualTo(second);
            assertThat(preferenceSettings(otherHeaders).path("interests").isEmpty())
                    .isTrue();
            assertThat(http.exchange(
                                    "/me/preferences/views",
                                    org.springframework.http.HttpMethod.DELETE,
                                    new HttpEntity<>(headers),
                                    Void.class)
                            .getStatusCode()
                            .value())
                    .isEqualTo(204);
            assertThat(preferenceSettings(headers).path("interests").isEmpty()).isTrue();

            var guest = http.postForObject("/auth/guest", null, TokenResponse.class);
            var guestHeaders = new HttpHeaders();
            guestHeaders.setBearerAuth(guest.accessToken());
            assertThat(http.exchange("/me/preferences", GET, new HttpEntity<>(guestHeaders), String.class)
                            .getStatusCode()
                            .value())
                    .isEqualTo(403);
        } finally {
            jdbc.update("DELETE FROM product WHERE sku IN (?,?)", firstBrand, secondBrand);
        }
    }

    private HttpHeaders preferenceHeaders(com.serviceflow.security.JwtService jwt, CurrentPrincipal owner) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(jwt.issueUser(new com.serviceflow.model.AuthModels.User(
                        owner.requireCustomerId(), owner.subject(), "", "CUSTOMER", owner.customerId(), true))
                .accessToken());
        return headers;
    }

    private JsonNode preferenceSettings(HttpHeaders headers) {
        var response = http.exchange("/me/preferences", GET, new HttpEntity<>(headers), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(OK);
        return response.getBody();
    }

    private long firstRecommendedProduct(ObjectMapper mapper, String stream) throws Exception {
        for (var event : donePayload(mapper, stream).path("events")) {
            if ("products".equals(event.path("name").asText()))
                return event.path("data").get(0).path("id").asLong();
        }
        throw new AssertionError("Expected recommendation results");
    }

    @Test
    void lastCalendarMonthAndProductFiltersOnlyReadMatchingOwnedOrders(
            @Autowired com.serviceflow.security.JwtService jwt) {
        var owner = chatPrincipal(false);
        var other = chatPrincipal(false);
        var thisMonth =
                java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).withDayOfMonth(1);
        var lastMonth = thisMonth.minusMonths(1);
        long first = searchOrder(owner.customerId(), "PAID", lastMonth.plusDays(2) + " 00:00:00");
        long second = searchOrder(owner.customerId(), "PAID", lastMonth.plusDays(3) + " 00:00:00");
        jdbc.update("DELETE FROM order_item WHERE order_id=? AND product_id=1", second);
        long next = searchOrder(owner.customerId(), "PAID", thisMonth.minusDays(1) + " 16:00:00");
        long foreign = searchOrder(other.customerId(), "PAID", lastMonth.plusDays(4) + " 00:00:00");
        List<String> numbers = List.of(first, second, next, foreign).stream()
                .map(id -> jdbc.queryForObject("SELECT order_no FROM customer_order WHERE id=?", String.class, id))
                .toList();
        var filters = new OrderModels.Search(null, null, null, null)
                .duringPreviousMonth(thisMonth)
                .withProducts(List.of(1L));
        assertThat(orders.search(owner.customerId(), filters, null, 10).items())
                .extracting(OrderModels.Summary::orderNo)
                .containsExactly(numbers.getFirst());
        var headers = new HttpHeaders();
        headers.setBearerAuth(jwt.issueUser(new com.serviceflow.model.AuthModels.User(
                        127, "month-context", "", "CUSTOMER", owner.customerId(), true))
                .accessToken());
        var session = http.postForObject("/chat/sessions", new HttpEntity<>(headers), ChatModels.Session.class);
        var query = new ChatModels.MessageRequest("上个月我买了什么", UUID.randomUUID().toString(), null);
        assertThat(http.postForObject(
                        "/chat/sessions/" + session.publicId() + "/messages/stream",
                        new HttpEntity<>(query, headers),
                        String.class))
                .contains("order_selection_required", numbers.get(0), numbers.get(1))
                .doesNotContain("action_required", numbers.get(2), numbers.get(3));
    }

    @Test
    void customerChatRetryOnlyAllowsCurrentExecutionToPublish(
            @Autowired ChatSessionService sessions, @Autowired ChatRequestStore requests) throws Exception {
        var principal = chatPrincipal(false);
        var session = sessions.create(principal, "执行权测试");
        long sessionId = sessions.requireCustomerSession(principal, session.publicId());
        String requestId = UUID.randomUUID().toString();
        var original = requests.begin(sessionId, requestId, "你好");

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var duplicate = threads.submit(() -> requests.begin(sessionId, requestId, "你好"));
            assertThatThrownBy(duplicate::get)
                    .hasCauseInstanceOf(com.serviceflow.exception.ServiceFlowException.class)
                    .hasRootCauseMessage("请求正在处理中");
        }
        jdbc.update(
                "UPDATE chat_request SET updated_at=NOW(6)-INTERVAL 3 MINUTE WHERE session_id=? AND client_request_id=?",
                sessionId,
                requestId);
        var replacement = requests.begin(sessionId, requestId, "你好");
        assertThat(replacement.executionId()).isNotEqualTo(original.executionId());
        requests.fail(sessionId, requestId, original.executionId(), "MODEL_TIMEOUT");
        assertThatThrownBy(() -> requests.complete(
                        sessionId,
                        requestId,
                        original.executionId(),
                        UUID.randomUUID().toString(),
                        "旧答案",
                        "CHAT",
                        "{}"))
                .hasMessage("请求正在处理中");
        String replyId = UUID.randomUUID().toString();
        requests.complete(sessionId, requestId, replacement.executionId(), replyId, "新答案", "CHAT", "{}");
        assertThat(requests.begin(sessionId, requestId, "你好").completed().publicId())
                .isEqualTo(replyId);
        assertThat(sessions.messages(principal, session.publicId()))
                .extracting(ChatModels.Message::content)
                .containsExactly("你好", "新答案");
    }

    @Test
    void guestChatRetryKeepsTheWinnerLockAndReplaysAnAtomicPublication(
            @Autowired ChatMemory memory, @Autowired org.springframework.data.redis.core.StringRedisTemplate redis)
            throws Exception {
        String subject = "guest:" + UUID.randomUUID();
        String session = memory.createGuestSession(subject, "执行权测试");
        String requestId = UUID.randomUUID().toString();
        assertThat(memory.claimGuestRequest(subject, session, requestId, "old").started())
                .isTrue();
        assertThat(memory.claimGuestRequest(subject, session, requestId, "duplicate")
                        .started())
                .isFalse();
        String key = "chat:request:" + subject + ':' + session + ':' + requestId;
        // Age the lease directly to exercise takeover without waiting for a wall-clock timeout.
        redis.expire(key, java.time.Duration.ZERO);
        assertThat(memory.claimGuestRequest(subject, session, requestId, "winner")
                        .started())
                .isTrue();
        memory.releaseGuestRequest(subject, session, requestId, "old");
        assertThat(redis.opsForValue().get(key)).isEqualTo("winner");
        var reply = new ChatMemory.CompletedResponse("reply", "新答案", "CHAT", java.util.List.of(), false, null);
        assertThat(memory.completeGuestRequest(subject, session, requestId, "old", "你好", reply))
                .isFalse();

        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var publish = threads.submit(
                    () -> memory.completeGuestRequest(subject, session, requestId, "winner", "你好", reply));
            var competing = threads.submit(() -> memory.claimGuestRequest(subject, session, requestId, "competing"));
            assertThat(publish.get()).isTrue();
            assertThat(competing.get().started()).isFalse();
        }
        assertThat(memory.claimGuestRequest(subject, session, requestId, "retry")
                        .completed())
                .isEqualTo(reply);
        assertThat(memory.history(subject, session))
                .extracting(row -> row.get("content"))
                .containsExactly("你好", "新答案");
    }

    @Test
    void concurrentCustomerTurnsCannotBothAdvanceTheSameEventContext(
            @Autowired ChatSessionService sessions, @Autowired ChatRequestStore requests) throws Exception {
        var owner = chatPrincipal(false);
        String publicId = sessions.create(owner, "会话状态竞争").publicId();
        long session = sessions.requireCustomerSession(owner, publicId);
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        var firstExecution = requests.begin(session, first, "从第一张卡继续");
        var secondExecution = requests.begin(session, second, "从同一张卡继续");
        var firstContext = new ChatModels.ContextUpdate(null, "{\"comparison_state\":\"" + first + "\"}");
        var secondContext = new ChatModels.ContextUpdate(null, "{\"comparison_state\":\"" + second + "\"}");
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = threads.submit(() -> publishContext(requests, session, first, firstExecution, firstContext));
            var b = threads.submit(() -> publishContext(requests, session, second, secondExecution, secondContext));
            assertThat(java.util.List.of(a.get(), b.get())).containsExactlyInAnyOrder(true, false);
            assertThat(requests.eventContext(session)).contains(a.get() ? first : second);
        }
        assertThat(sessions.messages(owner, publicId))
                .extracting(ChatModels.Message::role)
                .containsExactly("USER", "USER", "ASSISTANT");
    }

    private boolean publishContext(
            ChatRequestStore requests,
            long session,
            String request,
            ChatRequestStore.BeginResult execution,
            ChatModels.ContextUpdate context) {
        try {
            requests.complete(
                    session,
                    request,
                    execution.executionId(),
                    UUID.randomUUID().toString(),
                    "已保存",
                    "PRODUCT_COMPARE",
                    "{}",
                    context);
            return true;
        } catch (ServiceFlowException conflict) {
            assertThat(conflict.getMessage()).contains("会话选项已更新");
            return false;
        }
    }

    @Test
    void guestEventContextConflictLeavesHistoryAndReplayUnchanged(@Autowired ChatMemory memory) {
        String subject = "guest:" + UUID.randomUUID();
        String session = memory.createGuestSession(subject, "访客会话状态竞争");
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        assertThat(memory.claimGuestRequest(subject, session, first, "first").started())
                .isTrue();
        assertThat(memory.claimGuestRequest(subject, session, second, "second").started())
                .isTrue();
        String next = "{\"comparison_state\":\"" + first + "\"}";
        var reply =
                new ChatMemory.CompletedResponse("reply", "已保存", "PRODUCT_COMPARE", java.util.List.of(), false, "{}");
        assertThat(memory.completeGuestRequest(
                        subject, session, first, "first", "第一轮", "{}", reply, new ChatModels.ContextUpdate(null, next)))
                .isTrue();
        assertThatThrownBy(() -> memory.completeGuestRequest(
                        subject,
                        session,
                        second,
                        "second",
                        "第二轮",
                        "{}",
                        reply,
                        new ChatModels.ContextUpdate(null, "{}")))
                .isInstanceOf(ServiceFlowException.class)
                .hasMessageContaining("会话选项已更新");
        assertThat(memory.eventContext(subject, session)).isEqualTo(next);
        assertThat(memory.claimGuestRequest(subject, session, second, "retry").completed())
                .isNull();
        assertThat(memory.history(subject, session))
                .extracting(row -> row.get("content"))
                .containsExactly("第一轮", "已保存");
    }

    @Test
    void failedComplaintRetryAndCompletedReplayReuseTheSameTicket(
            @Autowired ChatSessionService sessions,
            @Autowired ChatRequestStore requests,
            @Autowired com.serviceflow.service.TicketService tickets,
            @Autowired com.serviceflow.security.JwtService jwt) {
        var principal = chatPrincipal(false);
        var session = sessions.create(principal, "工单恢复测试");
        long sessionId = sessions.requireCustomerSession(principal, session.publicId());
        String requestId = UUID.randomUUID().toString();
        String message = "我要投诉这次的服务";
        var original = requests.begin(sessionId, requestId, message);
        var created = tickets.createFromAction(requestId, principal.customerId(), session.publicId(), "客户投诉", message);
        requests.fail(sessionId, requestId, original.executionId(), "SSE_CONNECTION_CLOSED");

        var headers = new HttpHeaders();
        headers.setBearerAuth(jwt.issueUser(new com.serviceflow.model.AuthModels.User(
                        130, "ticket-recovery-test", "", "CUSTOMER", principal.customerId(), true))
                .accessToken());
        String endpoint = "/chat/sessions/" + session.publicId() + "/messages/stream";
        var request = new ChatModels.MessageRequest(message, requestId, null);
        String first = http.postForObject(endpoint, new HttpEntity<>(request, headers), String.class);
        var history = sessions.messages(principal, session.publicId());
        assertThat(history).extracting(ChatModels.Message::role).containsExactly("USER", "ASSISTANT");
        String messageId = history.getLast().publicId();
        assertThat(first).contains("event:ticket", created.publicId(), messageId, "\"replayed\":false");
        String replay = http.postForObject(endpoint, new HttpEntity<>(request, headers), String.class);
        assertThat(replay).contains("event:ticket", created.publicId(), messageId, "\"replayed\":true");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ticket WHERE source_action_id=?", Integer.class, requestId))
                .isEqualTo(1);
        assertThat(sessions.messages(principal, session.publicId())).hasSize(2);
    }

    private CurrentPrincipal chatPrincipal(boolean guest) {
        String subject = UUID.randomUUID().toString();
        if (guest) return new CurrentPrincipal(subject, "GUEST", null);
        jdbc.update("INSERT INTO customer(name) VALUES(?)", subject);
        return new CurrentPrincipal(
                subject, "CUSTOMER", jdbc.queryForObject("SELECT id FROM customer WHERE name=?", Long.class, subject));
    }

    @Test
    void orderSearchFiltersAndPagesWithoutLeakingAnotherCustomersOrders(
            @Autowired com.serviceflow.security.JwtService jwt) {
        var owner = chatPrincipal(false);
        var other = chatPrincipal(false);
        long first = searchOrder(owner.customerId(), "PAID", "2026-11-02 16:00:00");
        long second = searchOrder(owner.customerId(), "PAID", "2026-11-02 16:00:00");
        searchOrder(owner.customerId(), "SHIPPED", "2026-11-03 16:00:00");
        long foreign = searchOrder(other.customerId(), "PAID", "2026-11-02 16:00:00");
        var day = java.time.LocalDate.of(2026, 11, 3);
        var query = new OrderModels.Search("手机", "PAID", day, day);
        var page = orders.search(owner.customerId(), query, null, 1);
        assertThat(page.nextCursor()).isEqualTo(second);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().items()).hasSize(2);
        var rest = orders.search(owner.customerId(), query, page.nextCursor(), 1);
        assertThat(rest.items()).hasSize(1);
        assertThat(rest.nextCursor()).isNull();
        assertThat(rest.items().getFirst().orderNo())
                .isNotEqualTo(page.items().getFirst().orderNo());
        assertThat(orders.search(owner.customerId(), new OrderModels.Search("%", null, null, null), null, 10)
                        .items())
                .isEmpty();
        assertThatThrownBy(() -> orders.search(owner.customerId(), query, foreign, 1))
                .hasMessageContaining("400");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwt.issueUser(new com.serviceflow.model.AuthModels.User(
                        123, "search-test", "", "CUSTOMER", owner.customerId(), true))
                .accessToken());
        var httpPage = http.exchange(
                "/orders?status=PAID&from=2026-11-03&to=2026-11-03&size=1",
                GET,
                new HttpEntity<>(headers),
                OrderModels.Page.class);
        assertThat(httpPage.getStatusCode()).isEqualTo(OK);
        assertThat(httpPage.getBody().nextCursor()).isEqualTo(second);
        var guest = http.postForObject("/auth/guest", null, TokenResponse.class);
        headers.setBearerAuth(guest.accessToken());
        assertThat(http.exchange("/orders", GET, new HttpEntity<>(headers), String.class)
                        .getStatusCode()
                        .value())
                .isEqualTo(403);
        assertThat(first).isLessThan(second);
    }

    private long searchOrder(long customerId, String status, String createdAt) {
        String no = "SFSEARCH" + UUID.randomUUID();
        jdbc.update(
                "INSERT INTO customer_order(order_no,customer_id,status,total_amount,created_at) VALUES(?,?,?,99,?)",
                no,
                customerId,
                status,
                createdAt);
        long id = jdbc.queryForObject("SELECT id FROM customer_order WHERE order_no=?", Long.class, no);
        jdbc.update(
                "INSERT INTO order_item(order_id,product_id,quantity,unit_price) VALUES(?,1,1,49),(?,2,1,50)", id, id);
        return id;
    }

    @Test
    void fullOrderNumberUsesExactIdentityWhileFiltersAndOwnershipStillApply(
            @Autowired com.serviceflow.security.JwtService jwt) {
        var owner = chatPrincipal(false);
        String number = "SF202611041234567890";
        for (String no : java.util.List.of(number, number + "9"))
            jdbc.update(
                    "INSERT INTO customer_order(order_no,customer_id,status,total_amount,created_at) VALUES(?,?,'PAID',99,'2026-11-03 16:00:00')",
                    no,
                    owner.customerId());
        var exact = new OrderModels.Search(null, null, null, null, number);
        assertThat(orders.search(owner.customerId(), exact, null, 10).items())
                .extracting(OrderModels.Summary::orderNo)
                .containsExactly(number);
        assertThat(orders.search(owner.customerId(), new OrderModels.Search(number, null, null, null), null, 10)
                        .items())
                .extracting(OrderModels.Summary::orderNo)
                .containsExactlyInAnyOrder(number, number + "9");
        var headers = new HttpHeaders();
        headers.setBearerAuth(jwt.issueUser(new com.serviceflow.model.AuthModels.User(
                        124, "lookup-owner", "", "CUSTOMER", owner.customerId(), true))
                .accessToken());
        var response = http.exchange("/orders?orderNo=" + number, GET, new HttpEntity<>(headers), String.class);
        assertThat(response.getStatusCode()).isEqualTo(OK);
        assertThat(response.getBody()).contains(number).doesNotContain(number + "9");
        assertThat(orders.search(
                                owner.customerId(),
                                new OrderModels.Search(number.substring(0, 10), null, null, null),
                                null,
                                10)
                        .items())
                .extracting(OrderModels.Summary::orderNo)
                .containsExactlyInAnyOrder(number, number + "9");
        assertThat(orders.search(chatPrincipal(false).customerId(), exact, null, 10)
                        .items())
                .isEmpty();
        assertThat(orders.search(
                                owner.customerId(),
                                new OrderModels.Search(null, "SHIPPED", null, null, number),
                                null,
                                10)
                        .items())
                .isEmpty();
        assertThat(orders.search(
                                owner.customerId(),
                                new OrderModels.Search(null, null, java.time.LocalDate.of(2026, 11, 5), null, number),
                                null,
                                10)
                        .items())
                .isEmpty();
        assertThat(orders.search(
                                owner.customerId(),
                                new OrderModels.Search(
                                        null,
                                        "PAID",
                                        java.time.LocalDate.of(2026, 11, 4),
                                        java.time.LocalDate.of(2026, 11, 4),
                                        number),
                                null,
                                10)
                        .items())
                .hasSize(1);
    }

    @Test
    void orderConversationPersistsCandidatesAndSelectsWithoutExecutingCancellation(
            @Autowired com.serviceflow.security.JwtService jwt, @Autowired ObjectMapper json) throws Exception {
        var owner = chatPrincipal(false);
        long first = searchOrder(owner.customerId(), "PAID", "2026-11-02 16:00:00");
        long second = searchOrder(owner.customerId(), "PAID", "2026-11-02 16:00:00");
        String firstNo = jdbc.queryForObject("SELECT order_no FROM customer_order WHERE id=?", String.class, first);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwt.issueUser(new com.serviceflow.model.AuthModels.User(
                        124, "conversation-test", "", "CUSTOMER", owner.customerId(), true))
                .accessToken());
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        var session = http.postForObject(
                "/chat/sessions",
                new HttpEntity<>(java.util.Map.of("title", "订单测试"), headers),
                com.serviceflow.model.ChatModels.Session.class);
        String path = "/chat/sessions/" + session.publicId() + "/messages";
        String requestId = UUID.randomUUID().toString();
        var query = new com.serviceflow.model.ChatModels.MessageRequest("我的手机订单帮我取消", requestId, null);
        String response = http.postForObject(path + "/stream", new HttpEntity<>(query, headers), String.class);
        assertThat(response).contains("order_selection_required").doesNotContain("action_required");
        var history = http.exchange(
                        path, GET, new HttpEntity<>(headers), com.serviceflow.model.ChatModels.Message[].class)
                .getBody();
        var metadata = json.readTree(history[1].metadataJson());
        var candidateEvents = metadata.path("events");
        assertThat(candidateEvents).isEqualTo(donePayload(json, response).path("events"));
        var candidates = metadata.path("orderCandidates");
        assertThat(candidates.path("items").size()).isEqualTo(2);
        String queryId = candidates.path("queryId").asText();
        var select = new com.serviceflow.model.ChatModels.MessageRequest(
                "选择订单",
                UUID.randomUUID().toString(),
                null,
                new com.serviceflow.model.ChatModels.OrderSelection(queryId, firstNo),
                null,
                null,
                candidateEvents.get(1).path("eventId").asText());
        String selected = http.postForObject(path + "/stream", new HttpEntity<>(select, headers), String.class);
        assertThat(selected).contains(firstNo).contains("action_required").contains("二次确认");
        assertThat(donePayload(
                                json,
                                http.postForObject(path + "/stream", new HttpEntity<>(select, headers), String.class))
                        .path("events"))
                .isEqualTo(donePayload(json, selected).path("events"));
        assertThat(jdbc.queryForObject("SELECT status FROM customer_order WHERE id=?", String.class, first))
                .isEqualTo("PAID");
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM order_operation WHERE order_id IN (?,?)", Long.class, first, second))
                .isZero();
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM refund_request WHERE order_id IN (?,?)", Long.class, first, second))
                .isZero();
        var followup = new com.serviceflow.model.ChatModels.MessageRequest(
                "它的物流呢", UUID.randomUUID().toString(), null);
        assertThat(http.postForObject(path + "/stream", new HttpEntity<>(followup, headers), String.class))
                .contains(firstNo)
                .doesNotContain("action_required");
        // Replaying a completed request must retain its saved candidate cards without re-querying the model.
        assertThat(http.postForObject(path + "/stream", new HttpEntity<>(query, headers), String.class))
                .contains("order_selection_required")
                .contains(queryId)
                .contains("\"replayed\":true");
        var stale = new com.serviceflow.model.ChatModels.MessageRequest(
                "选择订单",
                UUID.randomUUID().toString(),
                null,
                new com.serviceflow.model.ChatModels.OrderSelection(queryId, firstNo));
        assertThat(http.postForObject(path + "/stream", new HttpEntity<>(stale, headers), String.class))
                .contains("过期")
                .doesNotContain("action_required");

        var newQuery =
                new ChatModels.MessageRequest(query.message(), UUID.randomUUID().toString(), null);
        String refreshed = http.postForObject(path + "/stream", new HttpEntity<>(newQuery, headers), String.class);
        JsonNode newCard = donePayload(json, refreshed).path("events").get(1);
        var expired = new ChatModels.MessageRequest(
                "选择订单",
                UUID.randomUUID().toString(),
                null,
                new ChatModels.OrderSelection(
                        newCard.path("data").path("queryId").asText(), firstNo),
                null,
                null,
                newCard.path("eventId").asText());
        var other = http.postForObject("/chat/sessions", new HttpEntity<>(headers), ChatModels.Session.class);
        String otherPath = "/chat/sessions/" + other.publicId() + "/messages/stream";
        assertThat(http.postForObject(otherPath, new HttpEntity<>(expired, headers), String.class))
                .contains("过期")
                .doesNotContain("action_required");
        assertThat(jdbc.update(
                        "UPDATE chat_message SET metadata=JSON_SET(metadata,'$.contextExpiresAt',1) WHERE public_id=?",
                        donePayload(json, refreshed).path("messageId").asText()))
                .isOne();
        assertThat(http.postForObject(path + "/stream", new HttpEntity<>(expired, headers), String.class))
                .contains("过期")
                .doesNotContain("action_required");
    }

    @Test
    void duplicateCancellationReadsCommittedResultDespiteAnOlderSnapshot() {
        String orderNo = "SF-RACE-" + UUID.randomUUID();
        String requestId = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO customer_order(order_no,customer_id,status,total_amount) VALUES (?,1,'PROCESSING',99)",
                orderNo);
        Long orderId = jdbc.queryForObject("SELECT id FROM customer_order WHERE order_no=?", Long.class, orderNo);
        jdbc.update(
                "INSERT INTO payment(order_id,status,refund_status,paid_at) VALUES (?,'PAID','NONE',CURRENT_TIMESTAMP(6))",
                orderId);
        TransactionTemplate staleTransaction = new TransactionTemplate(transactions);
        staleTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        TransactionTemplate winner = new TransactionTemplate(transactions);
        winner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        winner.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        OrderModels.Operation replay = staleTransaction.execute(status -> {
            // Open the losing request's snapshot before the other transaction commits.
            assertThat(orderMapper.findOperation(requestId)).isNull();
            OrderModels.Operation completed = winner.execute(ignored -> orders.cancel(orderNo, 1L, requestId));
            assertThat(completed).isNotNull();
            assertThat(completed.resultCode()).isEqualTo("CANCELLED");
            return orders.cancel(orderNo, 1L, requestId);
        });

        assertThat(replay).isNotNull();
        assertThat(replay.resultCode()).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT version FROM customer_order WHERE id=?", Integer.class, orderId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM order_operation WHERE request_id=?", Integer.class, requestId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT refund_status FROM payment WHERE order_id=?", String.class, orderId))
                .isEqualTo("PROCESSING");
    }

    @Test
    void cancellationFailureRetryLateCallbackAndSuccessStayConsistent() {
        String orderNo = newOrder("PAID");
        String refundId = UUID.randomUUID().toString();
        orders.cancel(orderNo, 1, refundId);
        assertThat(orders.get(orderNo, 1).refund().status()).isEqualTo("PROCESSING");
        refunds.applySandboxEvent(refundId, refundEvent(1, "FAILED", "模拟通道故障"));
        assertThat(orders.get(orderNo, 1).payment().refundStatus()).isEqualTo("FAILED");
        assertThat(refunds.retry(refundId, 1).attemptNo()).isEqualTo(2);
        assertThat(refunds.retry(refundId, 1).attemptNo()).isEqualTo(2);
        assertThat(refunds.applySandboxEvent(refundId, refundEvent(1, "SUCCEEDED", ""))
                        .disposition())
                .isEqualTo("STALE_ATTEMPT");
        assertThat(orders.get(orderNo, 1).payment().refundStatus()).isEqualTo("PROCESSING");
        var success = refundEvent(2, "SUCCEEDED", "");
        refunds.applySandboxEvent(refundId, success);
        assertThat(refunds.applySandboxEvent(refundId, success).replayed()).isTrue();
        assertThat(orders.get(orderNo, 1).status()).isEqualTo("CANCELLED");
        assertThat(orders.get(orderNo, 1).payment().refundStatus()).isEqualTo("REFUNDED");
        assertThatThrownBy(() -> refunds.applySandboxEvent(refundId, refundEvent(2, "FAILED", "迟到失败")))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(eventCount(refundId)).isEqualTo(3);
    }

    @Test
    void unpaidCancellationNeverCreatesARefundRequest() {
        String orderNo = newOrder("PENDING");
        orders.cancel(orderNo, 1, UUID.randomUUID().toString());
        var order = orders.get(orderNo, 1);
        assertThat(order.status()).isEqualTo("CANCELLED");
        assertThat(order.refund()).isNull();
        assertThat(order.payment().refundStatus()).isEqualTo("NONE");
    }

    @Test
    void duplicateCallbacksFromTwoTransactionsProduceOneEvent() throws Exception {
        String orderNo = newOrder("PAID");
        String refundId = UUID.randomUUID().toString();
        orders.cancel(orderNo, 1, refundId);
        var event = refundEvent(1, "SUCCEEDED", "");
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<RefundModels.EventResult> callback = () -> {
                start.await();
                return refunds.applySandboxEvent(refundId, event);
            };
            var first = executor.submit(callback);
            var second = executor.submit(callback);
            start.countDown();
            var a = first.get(20, java.util.concurrent.TimeUnit.SECONDS);
            var b = second.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(a.replayed() ^ b.replayed()).isTrue();
        }
        assertThat(eventCount(refundId)).isEqualTo(1);
        assertThat(orders.get(orderNo, 1).payment().refundStatus()).isEqualTo("REFUNDED");
    }

    @Test
    void failedPaymentUpdateRollsBackRefundAndEventTogether() {
        String orderNo = newOrder("PAID");
        String refundId = UUID.randomUUID().toString();
        orders.cancel(orderNo, 1, refundId);
        jdbc.update(
                "UPDATE payment SET refund_status='FAILED' WHERE order_id=(SELECT id FROM customer_order WHERE order_no=?)",
                orderNo);
        assertThatThrownBy(() -> refunds.applySandboxEvent(refundId, refundEvent(1, "SUCCEEDED", "")))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(eventCount(refundId)).isZero();
        assertThat(orders.get(orderNo, 1).refund().status()).isEqualTo("PROCESSING");
    }

    @Test
    void committedOperationIsBoundToItsCustomerAndTargetOrder() {
        String first = newOrder("PAID");
        String second = newOrder("PAID");
        String third = newOrder("PAID");
        String email = UUID.randomUUID() + "@example.invalid";
        jdbc.update("INSERT INTO customer(name,email) VALUES ('Recovery isolation fixture',?)", email);
        long otherCustomer = jdbc.queryForObject("SELECT id FROM customer WHERE email=?", Long.class, email);
        jdbc.update("UPDATE customer_order SET customer_id=? WHERE order_no=?", otherCustomer, third);
        String key = UUID.randomUUID().toString();
        orders.cancel(first, 1, key);
        assertThat(orders.cancellationResult(key, 1).order().orderNo()).isEqualTo(first);
        assertThatThrownBy(() -> orders.cancellationResult(key, otherCustomer))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> orders.cancel(first, otherCustomer, key))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> orders.cancel(second, 1, key))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> orders.cancel(third, otherCustomer, key))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(orders.get(third, otherCustomer).status()).isEqualTo("PAID");
        assertThat(orders.get(third, otherCustomer).refund()).isNull();
        assertThat(orders.get(second, 1).status()).isEqualTo("PAID");
        assertThat(orders.get(second, 1).refund()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_operation WHERE request_id=?", Integer.class, key))
                .isEqualTo(1);
    }

    @Test
    void staleSnapshotCollisionCannotReplayAResultForAnotherOrder() {
        String first = newOrder("PAID");
        String second = newOrder("PAID");
        String key = UUID.randomUUID().toString();
        TransactionTemplate stale = new TransactionTemplate(transactions);
        stale.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        TransactionTemplate winner = new TransactionTemplate(transactions);
        winner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThatThrownBy(() -> stale.execute(status -> {
                    assertThat(orderMapper.findOperation(key)).isNull();
                    winner.execute(ignored -> orders.cancel(first, 1, key));
                    return orders.cancel(second, 1, key);
                }))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(orders.get(second, 1).status()).isEqualTo("PAID");
        assertThat(orders.get(second, 1).refund()).isNull();
        assertThat(orders.cancellationResult(key, 1).order().orderNo()).isEqualTo(first);
    }

    private String newOrder(String paymentStatus) {
        String orderNo = "SF"
                + String.format(
                        "%020d",
                        java.util.concurrent.ThreadLocalRandom.current().nextLong(Long.MAX_VALUE));
        jdbc.update(
                "INSERT INTO customer_order(order_no,customer_id,status,total_amount) VALUES (?,1,?,10)",
                orderNo,
                "PAID".equals(paymentStatus) ? "PAID" : "CREATED");
        Long id = jdbc.queryForObject("SELECT id FROM customer_order WHERE order_no=?", Long.class, orderNo);
        jdbc.update("INSERT INTO payment(order_id,status,refund_status) VALUES (?,?,'NONE')", id, paymentStatus);
        return orderNo;
    }

    private String deliveredOrder() {
        String no = newOrder("PAID");
        jdbc.update("UPDATE customer_order SET status='DELIVERED' WHERE order_no=?", no);
        jdbc.update(
                "INSERT INTO order_item(order_id,product_id,quantity,unit_price) SELECT id,1,1,10 FROM customer_order WHERE order_no=?",
                no);
        return no;
    }

    @Test
    void singleItemReturnIsAuthorizedReviewedAndRefundedOnlyAfterReceipt(
            @Autowired com.serviceflow.service.ReturnService returns,
            @Autowired com.serviceflow.service.RefundDeliveryService delivery,
            @Autowired com.serviceflow.security.JwtService jwt) {
        String no = deliveredOrder();
        var headers = new HttpHeaders();
        headers.setBearerAuth(
                jwt.issueUser(new com.serviceflow.model.AuthModels.User(1, "customer", "", "CUSTOMER", 1L, true))
                        .accessToken());
        var applied = http.postForEntity(
                "/orders/" + no + "/return",
                new HttpEntity<>(java.util.Map.of("reason", "与需求不符"), headers),
                com.serviceflow.model.ReturnModels.View.class);
        assertThat(applied.getStatusCode()).isEqualTo(OK);
        var request = applied.getBody();
        assertThat(request.status()).isEqualTo("REQUESTED");
        assertThat(request.amount()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(orders.get(no, 1).refund()).isNull();
        assertThatThrownBy(() -> returns.apply(no, 999999, "other")).hasMessageContaining("404");
        for (String step : java.util.List.of("review", "receive")) {
            assertThat(http.postForEntity(
                                    "/admin/returns/" + request.publicId() + "/" + step,
                                    new HttpEntity<>(
                                            java.util.Map.of("decision", "APPROVE", "note", "unauthorized"), headers),
                                    String.class)
                            .getStatusCode()
                            .value())
                    .isEqualTo(403);
        }
        assertThatThrownBy(() -> returns.receive(request.publicId(), "premature", "admin"))
                .hasMessageContaining("409");
        returns.review(request.publicId(), "APPROVE", "请交回门店服务台", "admin");
        assertThat(orders.get(no, 1).refund()).isNull();
        assertThat(orders.get(no, 1).returnRequest().reviewNote()).isEqualTo("请交回门店服务台");
        returns.receive(request.publicId(), "商品已收回，验收通过", "admin");
        assertThat(orders.get(no, 1).returnRequest().refundStatus()).isEqualTo("PROCESSING");
        long refundKey =
                jdbc.queryForObject("SELECT id FROM refund_request WHERE public_id=?", Long.class, request.publicId());
        jdbc.update(
                "UPDATE refund_delivery SET deadline_at=DATE_SUB(NOW(),INTERVAL 1 SECOND) WHERE refund_id=?",
                refundKey);
        delivery.waitOrEscalate(delivery.claim(refundKey), "渠道待核验");
        assertThat(orders.get(no, 1).refundReview()).isNotNull();
        refunds.applySandboxEvent(request.publicId(), refundEvent(1, "FAILED", "渠道失败"));
        assertThat(orders.get(no, 1).returnRequest().refundStatus()).isEqualTo("FAILED");
        refunds.retry(request.publicId(), 1);
        var event = refundEvent(2, "SUCCEEDED", "");
        refunds.applySandboxEvent(request.publicId(), event);
        refunds.applySandboxEvent(request.publicId(), event);
        assertThat(orders.get(no, 1).returnRequest().refundStatus()).isEqualTo("SUCCEEDED");
        assertThat(orders.get(no, 1).payment().refundStatus()).isEqualTo("REFUNDED");
        assertThat(returns.receive(request.publicId(), "重复收货", "admin").publicId())
                .isEqualTo(request.publicId());
        assertThat(returns.apply(no, 1, "重复申请").publicId()).isEqualTo(request.publicId());
        assertThat(orders.get(no, 1).refund().amount()).isEqualByComparingTo(BigDecimal.TEN);
    }

    @Test
    void returnEligibilityRejectionAndReceiptRollbackPreserveMoney(
            @Autowired com.serviceflow.service.ReturnService returns) {
        for (String invalid : java.util.List.of("SHIPPED", "UNPAID", "QUANTITY", "MULTIPLE", "EMPTY", "ZERO")) {
            String no = deliveredOrder();
            switch (invalid) {
                case "SHIPPED" -> jdbc.update("UPDATE customer_order SET status='SHIPPED' WHERE order_no=?", no);
                case "UNPAID" -> jdbc.update(
                        "UPDATE payment SET status='PENDING' WHERE order_id=(SELECT id FROM customer_order WHERE order_no=?)",
                        no);
                case "QUANTITY" -> jdbc.update(
                        "UPDATE order_item SET quantity=2 WHERE order_id=(SELECT id FROM customer_order WHERE order_no=?)",
                        no);
                case "MULTIPLE" -> jdbc.update(
                        "INSERT INTO order_item(order_id,product_id,quantity,unit_price) SELECT id,1,1,10 FROM customer_order WHERE order_no=?",
                        no);
                case "EMPTY" -> jdbc.update(
                        "DELETE FROM order_item WHERE order_id=(SELECT id FROM customer_order WHERE order_no=?)", no);
                case "ZERO" -> jdbc.update("UPDATE customer_order SET total_amount=0 WHERE order_no=?", no);
                default -> throw new AssertionError();
            }
            assertThatThrownBy(() -> returns.apply(no, 1, "test")).hasMessageContaining("409");
            assertThat(orders.get(no, 1).returnRequest()).isNull();
            assertThat(orders.get(no, 1).refund()).isNull();
        }
        String rejected = deliveredOrder();
        var request = returns.apply(rejected, 1, "test");
        returns.review(request.publicId(), "REJECT", "请联系门店核实商品情况", "admin");
        assertThatThrownBy(() -> returns.review(request.publicId(), "APPROVE", "地址", "admin"))
                .hasMessageContaining("409");
        assertThatThrownBy(() -> returns.receive(request.publicId(), "收到", "admin"))
                .hasMessageContaining("409");
        assertThat(orders.get(rejected, 1).refund()).isNull();
        String no = deliveredOrder();
        var approved = returns.apply(no, 1, "test");
        returns.review(approved.publicId(), "APPROVE", "门店交回", "admin");
        jdbc.update("UPDATE customer_order SET total_amount=11 WHERE order_no=?", no);
        assertThatThrownBy(() -> returns.receive(approved.publicId(), "收到", "admin"))
                .hasMessageContaining("回滚");
        assertThat(orders.get(no, 1).returnRequest().status()).isEqualTo("APPROVED");
        assertThat(orders.get(no, 1).returnRequest().receivedAt()).isNull();
        assertThat(orders.get(no, 1).payment().refundStatus()).isEqualTo("NONE");
        assertThat(orders.get(no, 1).refund()).isNull();
    }

    @Test
    void concurrentReturnApplicationsAndReceiptsCreateOnlyOneRefund(
            @Autowired com.serviceflow.service.ReturnService returns) throws Exception {
        String no = deliveredOrder();
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var apply = new java.util.ArrayList<java.util.concurrent.Future<com.serviceflow.model.ReturnModels.View>>();
            for (int i = 0; i < 8; i++) apply.add(executor.submit(() -> returns.apply(no, 1, "duplicate")));
            String id = apply.getFirst().get().publicId();
            for (var result : apply) assertThat(result.get().publicId()).isEqualTo(id);
            returns.review(id, "APPROVE", "请交回门店", "admin");
            var receipts =
                    new java.util.ArrayList<java.util.concurrent.Future<com.serviceflow.model.ReturnModels.View>>();
            for (int i = 0; i < 8; i++) receipts.add(executor.submit(() -> returns.receive(id, "验收通过", "admin")));
            for (var result : receipts) assertThat(result.get().status()).isEqualTo("RECEIVED");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM refund_request WHERE public_id=?", Integer.class, id))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject(
                            "SELECT COUNT(*) FROM refund_delivery d JOIN refund_request r ON r.id=d.refund_id WHERE r.public_id=?",
                            Integer.class,
                            id))
                    .isEqualTo(1);
            assertThat(orders.get(no, 1).refund().amount()).isEqualByComparingTo(BigDecimal.TEN);
        }
    }

    @Test
    void refundLeaseFencesCrashedWorkerAndManualReviewIsIdempotent(
            @Autowired com.serviceflow.service.RefundDeliveryService delivery,
            @Autowired com.serviceflow.mapper.RefundDeliveryMapper tasks)
            throws Exception {
        String no = newOrder("PAID"), id = UUID.randomUUID().toString();
        orders.cancel(no, 1, id);
        long refundId = jdbc.queryForObject("SELECT id FROM refund_request WHERE public_id=?", Long.class, id);
        var old = delivery.claim(refundId);
        assertThat(old).isNotNull();
        assertThat(delivery.claim(refundId)).isNull();
        jdbc.update(
                "UPDATE refund_delivery SET lease_until=DATE_SUB(NOW(),INTERVAL 1 SECOND) WHERE refund_id=?", refundId);
        var current = delivery.claim(refundId);
        assertThat(current.task().leaseToken()).isNotEqualTo(old.task().leaseToken());
        var succeeded =
                new com.serviceflow.model.RefundDeliveryModels.ChannelResult(id, 1, "SUCCEEDED", BigDecimal.TEN, "");
        delivery.accept(old, succeeded);
        assertThat(orders.get(no, 1).refund().status()).isEqualTo("PROCESSING");
        delivery.accept(current, succeeded);
        assertThat(orders.get(no, 1).payment().refundStatus()).isEqualTo("REFUNDED");
        assertThat(delivery.claim(refundId)).isNull();
        assertThat(eventCount(id)).isEqualTo(1);
        String manualNo = newOrder("PAID"), manualId = UUID.randomUUID().toString();
        orders.cancel(manualNo, 1, manualId);
        long manualKey = jdbc.queryForObject("SELECT id FROM refund_request WHERE public_id=?", Long.class, manualId);
        jdbc.update(
                "UPDATE refund_delivery SET deadline_at=DATE_SUB(NOW(),INTERVAL 1 SECOND) WHERE refund_id=?",
                manualKey);
        var claim = delivery.claim(manualKey);
        delivery.waitOrEscalate(claim, "渠道不可用");
        delivery.waitOrEscalate(claim, "重复回包");
        String ticket =
                jdbc.queryForObject("SELECT ticket_id FROM refund_delivery WHERE refund_id=?", String.class, manualKey);
        assertThat(orders.get(manualNo, 1).refund().failureReason()).contains(ticket);
        assertThat(jdbc.queryForObject("SELECT description FROM ticket WHERE public_id=?", String.class, ticket))
                .contains(manualNo, manualId, "查询次数");
        assertThat(delivery.claim(manualKey)).isNull();
        delivery.reconcile(manualId);
        var resumed = delivery.claim(manualKey);
        assertThat(resumed).isNotNull();
        delivery.accept(
                resumed,
                new com.serviceflow.model.RefundDeliveryModels.ChannelResult(
                        manualId, 1, "SUCCEEDED", BigDecimal.TEN, ""));
        assertThat(orders.get(manualNo, 1).refund().status()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ticket WHERE public_id=?", Integer.class, ticket))
                .isEqualTo(1);
        System.out.println("REFUND_LEASE_PASS staleWrites=0 duplicateRefunds=0 manualTickets=1 recovered=1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"DUPLICATE", "CONFIRM_REJECT", "DIFFERENT_ACTIONS"})
    void durableActionRacesHaveOneDecisionAndOneRefund(
            String scenario,
            @Autowired com.serviceflow.service.ActionDecisionService decisions,
            @Autowired ChatSessionService sessions)
            throws Exception {
        var owner = new CurrentPrincipal("action-owner", "CUSTOMER", 1L);
        String session = sessions.create(owner, scenario).publicId();
        int rejected = 0;
        for (int round = 0; round < 100; round++) {
            String no = newOrder("PAID");
            var pending = new com.serviceflow.model.ChatActionModels.Pending(
                    "CANCEL_ORDER", owner.subject(), 1, session, no, "取消订单");
            String source = UUID.randomUUID().toString();
            String first = decisions.prepare(pending, source);
            assertThat(decisions.prepare(pending, source)).isEqualTo(first);
            String second = "DIFFERENT_ACTIONS".equals(scenario)
                    ? decisions.prepare(pending, UUID.randomUUID().toString())
                    : first;
            var start = new java.util.concurrent.CountDownLatch(1);
            int count = "DUPLICATE".equals(scenario) ? 20 : 2;
            var results = new java.util.ArrayList<com.serviceflow.model.ChatActionModels.Result>();
            try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var futures = new java.util.ArrayList<
                        java.util.concurrent.Future<com.serviceflow.model.ChatActionModels.Result>>();
                for (int i = 0; i < count; i++) {
                    String id = i == 0 ? first : second;
                    String decision = "CONFIRM_REJECT".equals(scenario) && i == 1 ? "REJECT" : "CONFIRM";
                    futures.add(executor.submit(() -> {
                        start.await();
                        return decisions.decide(owner, id, decision);
                    }));
                }
                start.countDown();
                for (var future : futures) results.add(future.get(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            if (!"DIFFERENT_ACTIONS".equals(scenario))
                assertThat(results)
                        .extracting(com.serviceflow.model.ChatActionModels.Result::actionStatus)
                        .containsOnly(results.getFirst().actionStatus());
            var result = decisions.result(owner, first);
            assertThat(decisions.decide(owner, first, "REJECT").actionStatus()).isEqualTo(result.actionStatus());
            boolean cancelled = !"REJECTED".equals(result.actionStatus());
            if (!cancelled) rejected++;
            assertThat(orders.get(no, 1).status()).isEqualTo(cancelled ? "CANCELLED" : "PAID");
            assertThat(jdbc.queryForObject(
                            "SELECT COUNT(*) FROM refund_request WHERE order_id=(SELECT id FROM customer_order WHERE order_no=?)",
                            Integer.class,
                            no))
                    .isEqualTo(cancelled ? 1 : 0);
            assertThat(jdbc.queryForObject(
                            "SELECT COUNT(*) FROM order_operation WHERE order_id=(SELECT id FROM customer_order WHERE order_no=?)",
                            Integer.class,
                            no))
                    .isEqualTo(cancelled ? 1 : 0);
        }
        System.out.println("ACTION_RACE_PASS scenario=" + scenario + " rounds=100 rejected=" + rejected);
    }

    @Test
    void durableActionsRejectExpiredForeignAndChangedOrdersAndRollbackTogether(
            @Autowired com.serviceflow.service.ActionDecisionService decisions,
            @Autowired ChatSessionService sessions) {
        var owner = new CurrentPrincipal("action-boundary", "CUSTOMER", 1L);
        String session = sessions.create(owner, "action-boundaries").publicId();
        for (String boundary : java.util.List.of("EXPIRED", "SHIPPED", "VERSION", "REJECT", "ROLLBACK", "FOREIGN")) {
            String no = newOrder("PAID");
            String id = decisions.prepare(
                    new com.serviceflow.model.ChatActionModels.Pending(
                            "CANCEL_ORDER", owner.subject(), 1, session, no, boundary),
                    UUID.randomUUID().toString());
            switch (boundary) {
                case "EXPIRED" -> jdbc.update(
                        "UPDATE chat_action SET expires_at=DATE_SUB(NOW(),INTERVAL 1 SECOND) WHERE public_id=?", id);
                case "SHIPPED" -> jdbc.update("UPDATE customer_order SET status='SHIPPED' WHERE order_no=?", no);
                case "VERSION" -> jdbc.update("UPDATE customer_order SET version=version+1 WHERE order_no=?", no);
                case "REJECT" -> decisions.decide(owner, id, "REJECT");
                case "ROLLBACK" -> jdbc.update(
                        "UPDATE payment SET refund_status='FAILED' WHERE order_id=(SELECT id FROM customer_order WHERE order_no=?)",
                        no);
                case "FOREIGN" -> {
                    assertThatThrownBy(() -> decisions.decide(chatPrincipal(false), id, "CONFIRM"))
                            .hasMessageContaining("404");
                    assertThat(decisions.result(owner, id).actionStatus()).isEqualTo("PENDING");
                    continue;
                }
                default -> throw new AssertionError();
            }
            if ("ROLLBACK".equals(boundary)) {
                assertThatThrownBy(() -> decisions.decide(owner, id, "CONFIRM")).hasMessageContaining("409");
                assertThat(decisions.result(owner, id).actionStatus()).isEqualTo("PENDING");
                assertThat(orders.get(no, 1).status()).isEqualTo("PAID");
                assertThat(jdbc.queryForObject(
                                "SELECT COUNT(*) FROM order_operation WHERE request_id=?", Integer.class, id))
                        .isZero();
            } else {
                String expected =
                        switch (boundary) {
                            case "EXPIRED" -> "EXPIRED";
                            case "SHIPPED" -> "NOT_CANCELLABLE";
                            case "VERSION" -> "CONFLICT";
                            default -> "REJECTED";
                        };
                assertThat(decisions.decide(owner, id, "CONFIRM").operation().resultCode())
                        .isEqualTo(expected);
                assertThat(decisions.result(owner, id).operation().resultCode()).isEqualTo(expected);
            }
            assertThat(orders.get(no, 1).refund()).isNull();
        }
    }

    private RefundModels.SandboxEvent refundEvent(int attempt, String outcome, String reason) {
        return new RefundModels.SandboxEvent(UUID.randomUUID().toString(), attempt, outcome, BigDecimal.TEN, reason);
    }

    @Test
    void knowledgeConcurrentUploadsAndLateCompletionNeverOverwriteNewerContent(
            @Autowired com.serviceflow.service.KnowledgeService knowledge,
            @Autowired com.serviceflow.mapper.KnowledgeMapper mapper)
            throws Exception {
        var first = knowledge.create("版本验证", "POLICY", null, knowledgeFile("original"));
        String document = jdbc.queryForObject(
                "SELECT public_id FROM knowledge_document WHERE id=?", String.class, first.documentId());
        com.serviceflow.model.KnowledgeModels.Version second, third;
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> knowledge.addVersion(document, knowledgeFile("second")));
            var b = executor.submit(() -> knowledge.addVersion(document, knowledgeFile("third")));
            var versions = java.util.stream.Stream.of(a.get(), b.get())
                    .sorted(java.util.Comparator.comparingInt(com.serviceflow.model.KnowledgeModels.Version::versionNo))
                    .toList();
            second = versions.getFirst();
            third = versions.getLast();
        }
        assertThat(second.versionNo()).isEqualTo(2);
        assertThat(third.versionNo()).isEqualTo(3);
        assertThat(second.storagePath()).isNotEqualTo(third.storagePath());
        assertThat(java.nio.file.Files.readString(java.nio.file.Path.of(first.storagePath())))
                .contains("original");
        mapper.markProcessing(second.id());
        mapper.markProcessing(third.id());
        knowledge.activate(third);
        knowledge.activate(second);
        assertThat(mapper.findDocument(document).activeVersionId()).isEqualTo(third.id());
        var fourth = knowledge.addVersion(document, knowledgeFile("recoverable"));
        mapper.markProcessing(fourth.id());
        jdbc.update(
                "UPDATE knowledge_document_version SET lease_until=DATE_SUB(NOW(),INTERVAL 1 SECOND) WHERE id=?",
                fourth.id());
        knowledge.recover(fourth.id());
        var child = mapper.findVersionById(mapper.retryChild(fourth.id()));
        assertThat(child.id()).isNotEqualTo(fourth.id());
        assertThat(child.storagePath()).isEqualTo(fourth.storagePath());
        assertThat(mapper.findVersionById(fourth.id()).status()).isEqualTo("FAILED");
        knowledge.activate(fourth);
        assertThat(mapper.findDocument(document).activeVersionId()).isEqualTo(third.id());
        mapper.markProcessing(child.id());
        knowledge.activate(child);
        assertThat(mapper.findDocument(document).activeVersionId()).isEqualTo(child.id());
        knowledge.retry(fourth.id());
        assertThat(mapper.retryChild(fourth.id())).isEqualTo(child.id());
        assertThatThrownBy(() -> knowledge.retry(second.id())).hasMessageContaining("失败版本");
    }

    @Test
    void knowledgeRecoveryIsBoundedAndManualRetryGetsAFreshVersion(
            @Autowired com.serviceflow.service.KnowledgeService knowledge,
            @Autowired com.serviceflow.mapper.KnowledgeMapper mapper) {
        var current = knowledge.create("恢复上限", "POLICY", null, knowledgeFile("bounded"));
        jdbc.update(
                "UPDATE knowledge_ingest_outbox SET status='PUBLISHED',published_at=DATE_SUB(NOW(),INTERVAL 4 MINUTE) WHERE document_version_id=?",
                current.id());
        assertThat(mapper.expiredVersions()).contains(current.id());
        knowledge.recover(current.id());
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM knowledge_ingest_outbox WHERE document_version_id=?",
                        String.class,
                        current.id()))
                .isEqualTo("PENDING");
        assertThat(mapper.retryChild(current.id())).isNull();
        for (int attempt = 1; attempt <= 3; attempt++) {
            assertThat(mapper.attempt(current.id())).isEqualTo(attempt);
            mapper.markProcessing(current.id());
            jdbc.update(
                    "UPDATE knowledge_document_version SET lease_until=DATE_SUB(NOW(),INTERVAL 1 SECOND) WHERE id=?",
                    current.id());
            knowledge.recover(current.id());
            Long child = mapper.retryChild(current.id());
            if (attempt < 3) {
                assertThat(child).isNotNull();
                current = mapper.findVersionById(child);
            } else assertThat(child).isNull();
        }
        assertThat(mapper.findVersionById(current.id()).status()).isEqualTo("FAILED");
        knowledge.retry(current.id());
        knowledge.retry(current.id());
        long child = mapper.retryChild(current.id());
        assertThat(mapper.attempt(child)).isEqualTo(1);
        long outbox = jdbc.queryForObject(
                "SELECT id FROM knowledge_ingest_outbox WHERE document_version_id=?", Long.class, child);
        jdbc.update("UPDATE knowledge_ingest_outbox SET status='PENDING',attempts=5 WHERE id=?", outbox);
        mapper.markUnpublishedFailed(outbox);
        assertThat(mapper.findVersionById(child).status()).isEqualTo("FAILED");
        assertThat(mapper.findVersionById(child).errorMessage()).contains("投递");
    }

    private org.springframework.mock.web.MockMultipartFile knowledgeFile(String content) {
        return new org.springframework.mock.web.MockMultipartFile(
                "file",
                "policy.md",
                "text/markdown",
                ("# Test\n\n" + content).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void workflowShortcutsKeepAuthorizationAndSkipModelCalls(
            @Autowired com.serviceflow.service.ProductService products,
            @Autowired com.serviceflow.agent.ProductReferenceResolver productReferences,
            @Autowired com.fasterxml.jackson.databind.ObjectMapper json,
            @Autowired org.springframework.boot.autoconfigure.data.redis.RedisProperties redisProperties,
            @Autowired org.springframework.data.redis.core.StringRedisTemplate redis) {
        var ai = org.mockito.Mockito.mock(com.serviceflow.ai.AiGateway.class);
        var workflow = new com.serviceflow.agent.CustomerWorkflow(
                ai,
                products,
                productReferences,
                orders,
                org.mockito.Mockito.mock(com.serviceflow.service.ActionDecisionService.class),
                org.mockito.Mockito.mock(com.serviceflow.service.TicketService.class),
                org.mockito.Mockito.mock(com.serviceflow.service.CustomerPreferences.class),
                org.mockito.Mockito.mock(com.serviceflow.rag.RagService.class),
                json,
                redisProperties,
                redis,
                false);
        String no = newOrder("PAID");
        for (String query : java.util.List.of("查询订单 " + no, "退款进度", "查物流", "查询退货进度")) {
            var state = new com.serviceflow.agent.ServiceFlowState(
                    UUID.randomUUID().toString(), new CurrentPrincipal("owner", "CUSTOMER", 1L), query, null);
            state.activeOrderNo(no);
            assertThat(workflow.execute(state, (name, value) -> {}).answer()).contains(no);
        }
        var foreign = new com.serviceflow.agent.ServiceFlowState(
                UUID.randomUUID().toString(), new CurrentPrincipal("foreign", "CUSTOMER", 999999L), "退款进度", null);
        foreign.activeOrderNo(no);
        assertThatThrownBy(() -> workflow.execute(foreign, (name, value) -> {}))
                .hasRootCauseInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        org.mockito.Mockito.verifyNoInteractions(ai);
    }

    @Test
    void auditDefaultsDoNotCopyConversationBodiesOrExposeHistoricalBodies(
            @Autowired com.serviceflow.service.AiAuditService audit, @Autowired ChatSessionService sessions) {
        var principal = new CurrentPrincipal("audit-owner", "CUSTOMER", 1L);
        String session = sessions.create(principal, "privacy").publicId();
        long id = sessions.requireCustomerSession(principal, session);
        var state = new com.serviceflow.agent.ServiceFlowState(
                session, principal, "private-question", null, UUID.randomUUID().toString());
        state.intent(com.serviceflow.agent.Intent.ORDER_QUERY);
        audit.success(id, state, "private-question", "private-answer", java.util.List.of(), false, System.nanoTime());
        assertThat(jdbc.queryForObject("SELECT question FROM ai_answer_audit WHERE session_id=?", String.class, id))
                .isEqualTo("[未记录正文]");
        jdbc.update(
                "UPDATE ai_answer_audit SET question='historical-private',answer='historical-answer' WHERE session_id=?",
                id);
        assertThat(audit.recent(200).stream()
                        .filter(row -> row.sessionPublicId().equals(session))
                        .toList()
                        .toString())
                .doesNotContain("historical-private", "historical-answer");
        assertThat(jdbc.queryForObject("SELECT question FROM ai_answer_audit WHERE session_id=?", String.class, id))
                .isEqualTo("historical-private");
    }

    @Test
    void ticketConversationIsOwnedIdempotentAndCanReopenBeforeCustomerCloses(
            @Autowired com.serviceflow.service.TicketService tickets) {
        var ticket = tickets.create(1, null, "需要协助", "初始问题");
        String id = ticket.publicId(), key = UUID.randomUUID().toString();
        tickets.reply(id, 1L, key, "补充材料");
        tickets.reply(id, 1L, key, "补充材料");
        assertThat(tickets.detail(id, 1L).messages()).hasSize(1);
        assertThatThrownBy(() -> tickets.reply(id, 1L, key, "改写内容")).hasMessageContaining("409");
        assertThatThrownBy(() -> tickets.detail(id, 999999L)).hasMessageContaining("404");
        assertThatThrownBy(() -> tickets.reply(id, 999999L, UUID.randomUUID().toString(), "越权"))
                .hasMessageContaining("404");
        tickets.updateStatus(id, "ASSIGNED", null, "admin");
        tickets.publishCustomerMessage(id, "已核实，请检查结果");
        tickets.updateStatus(id, "RESOLVED", "internal-only", "admin");
        tickets.reply(id, 1L, UUID.randomUUID().toString(), "问题仍然存在");
        assertThat(tickets.detail(id, 1L).ticket().status()).isEqualTo("ASSIGNED");
        assertThat(tickets.detail(id, 1L).toString()).doesNotContain("internal-only");
        assertThatThrownBy(() -> tickets.closeByCustomer(id, 1)).hasMessageContaining("409");
        tickets.updateStatus(id, "RESOLVED", "内部复核", "admin");
        tickets.closeByCustomer(id, 1);
        tickets.closeByCustomer(id, 1);
        assertThat(tickets.detail(id, 1L).ticket().status()).isEqualTo("CLOSED");
        assertThat(tickets.detail(id, 1L).messages()).hasSize(3);
        assertThatThrownBy(() -> tickets.reply(id, 1L, UUID.randomUUID().toString(), "已关闭后回复"))
                .hasMessageContaining("409");
        assertThatThrownBy(() -> tickets.publishCustomerMessage(id, "已关闭后回复")).hasMessageContaining("409");
    }

    @Test
    void refundReviewSurvivesSessionsAndReconciliationWithoutExposingInternalNotes(
            @Autowired com.serviceflow.service.RefundDeliveryService delivery,
            @Autowired com.serviceflow.service.TicketService tickets,
            @Autowired com.serviceflow.mapper.RefundDeliveryMapper tasks) {
        String no = newOrder("PAID"), refundId = UUID.randomUUID().toString();
        orders.cancel(no, 1, refundId);
        long id = jdbc.queryForObject("SELECT id FROM refund_request WHERE public_id=?", Long.class, refundId);
        jdbc.update("UPDATE refund_delivery SET deadline_at=DATE_SUB(NOW(),INTERVAL 1 SECOND) WHERE refund_id=?", id);
        delivery.waitOrEscalate(delivery.claim(id), "unknown");
        var original = orders.get(no, 1).refundReview();
        assertThat(original.progress()).isEqualTo("等待人工核验");
        assertThatThrownBy(() -> orders.get(no, 999999)).hasMessageContaining("404");
        tickets.updateStatus(original.publicId(), "ASSIGNED", "INTERNAL ONLY", "admin");
        tickets.publishCustomerMessage(original.publicId(), "已联系渠道核验，请关注本单进度");
        assertThat(orders.get(no, 1).refundReview().customerMessage()).isEqualTo("已联系渠道核验，请关注本单进度");
        assertThat(orders.get(no, 1).refundReview().toString()).doesNotContain("INTERNAL ONLY");
        delivery.reconcile(refundId);
        assertThat(orders.get(no, 1).refundReview().progress()).isEqualTo("正在重新核验渠道");
        delivery.waitOrEscalate(delivery.claim(id), "still unknown");
        assertThat(tasks.lock(id).ticketId()).isEqualTo(original.publicId());
        // Legacy tasks could lose ticket_id during a retry. The stable source action still identifies the same ticket.
        jdbc.update("UPDATE refund_delivery SET ticket_id=NULL WHERE refund_id=?", id);
        assertThat(orders.get(no, 1).refundReview().publicId()).isEqualTo(original.publicId());
        delivery.callback(refundId, refundEvent(1, "SUCCEEDED", ""));
        assertThat(orders.get(no, 1).refundReview().progress()).isEqualTo("退款已完成");
        assertThat(orders.get(no, 1).refundReview().publicId()).isEqualTo(original.publicId());
        assertThat(eventCount(refundId)).isEqualTo(1);
    }

    private int eventCount(String publicId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM refund_event e JOIN refund_request r ON r.id=e.refund_id WHERE r.public_id=?",
                Integer.class,
                publicId);
    }

    private record TokenResponse(String accessToken) {}
}
