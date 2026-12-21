package shop.coffee;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.annotation.Isolation;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.*;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.MySQLContainer;

import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class CheckoutTest {
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4")
            .withCommand("--innodb-lock-wait-timeout=2");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        mysql.start();
        properties.add("spring.datasource.url", mysql::getJdbcUrl);
        properties.add("spring.datasource.username", mysql::getUsername);
        properties.add("spring.datasource.password", mysql::getPassword);
    }

    @Autowired MockMvc http;
    @Autowired ObjectMapper json;

    @Autowired JdbcTemplate db;
    @Autowired RequestLog requestLog;
    @Autowired CheckoutTransactions transactions;
    JsonNode fixture;
    static final String ORDERS = "/api/v1/orders";
    static final String QUEUE = "/api/v1/owner/orders";
    static final String CREATE_KEY = "order-key-01";
    static final String APPROVE = "{\"outcome\":\"APPROVE\"}";
    static final String DECLINE = "{\"outcome\":\"DECLINE\"}";

    @BeforeAll
    static void verifyFreshSeed(@Autowired MockMvc mvc, @Autowired ObjectMapper mapper) throws Exception {
        // Assert migration contents before per-test resets can overwrite stock or prices.
        var fixture = mapper.readTree(CheckoutTest.class.getResourceAsStream("/reference_fixtures.json"));
        var response = mvc.perform(get("/api/v1/menu")).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(mapper.readTree(response.getContentAsByteArray())).isEqualTo(fixture.get("menu"));
    }

    @BeforeEach
    void reset() throws Exception {
        fixture = json.readTree(getClass().getResourceAsStream("/reference_fixtures.json"));
        db.update("DELETE FROM payment_attempt");
        db.update("DELETE FROM request_log");
        db.update("DELETE FROM order_line");
        db.update("DELETE FROM shop_order");
        for (var item : fixture.at("/menu/items")) {
            db.update("UPDATE product SET stock=?, price_minor=?, enabled=true WHERE id=?",
                    item.get("availableStock").asInt(), item.get("priceMinor").asLong(), item.get("id").asText());
        }
    }

    JsonNode call(MockHttpServletRequestBuilder request, int expected) throws Exception {
        var response = http.perform(request).andExpect(status().is(expected)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray());
    }

    MockHttpServletRequestBuilder send(String path, String key, String body) {
        return post(path).contentType("application/json").header("Idempotency-Key", key).content(body);
    }

    JsonNode create(String key) throws Exception {
        return call(send(ORDERS, key, fixture.get("createOrderRequest").toString()), 201);
    }

    String path(JsonNode order) {
        return ORDERS + "/" + order.get("id").asText();
    }

    MockHttpServletRequestBuilder pay(JsonNode order, String key, String decision) {
        return send(path(order) + "/payments/mock", key, decision);
    }

    int stock(String id) {
        return db.queryForObject("SELECT stock FROM product WHERE id=?", Integer.class, id);
    }

    int countOrders() {
        return db.queryForObject("SELECT COUNT(*) FROM shop_order", Integer.class);
    }

    @Test
    void menuMatchesProvidedFixture() throws Exception {
        var result = http.perform(get("/api/v1/menu")).andExpect(status().isOk()).andReturn();
        assertThat(json.readTree(result.getResponse().getContentAsByteArray())).isEqualTo(fixture.get("menu"));
    }

    @Test
    void orderKeepsOriginalPricesAndReceiptAfterCatalogChange() throws Exception {
        var order = create(CREATE_KEY);
        assertThat(order.get("lines")).isEqualTo(fixture.at("/orderPending/lines"));
        assertThat(order.get("subtotalMinor").asLong()).isEqualTo(1250);
        assertThat(order.get("discountMinor").asLong()).isEqualTo(100);
        assertThat(order.get("totalMinor").asLong()).isEqualTo(1150);
        assertThat(stock("cappuccino")).isEqualTo(10);
        db.update("UPDATE product SET price_minor=999 WHERE id='cappuccino'");
        var paid = call(pay(order, "pay-key-1", APPROVE), 200);
        assertThat(paid.get("outcome").asText()).isEqualTo("APPROVED");
        assertThat(call(get(path(order)), 200)).isEqualTo(paid.get("order"));
        var receipt = call(get(path(order) + "/receipt"), 200);
        assertThat(receipt.get("totalMinor").asLong()).isEqualTo(1150);
        assertThat(receipt.get("lines")).isEqualTo(order.get("lines"));
        assertThat(receipt.get("orderNumber")).isEqualTo(order.get("orderNumber"));
        assertThat(receipt.get("paidAt").isTextual()).isTrue();
        assertThat(receipt.get("paidAt")).isEqualTo(paid.at("/order/paidAt"));
        assertThat(create(CREATE_KEY)).isEqualTo(order);
        assertThat(countOrders()).isOne();
    }

    @Test
    void invalidOrdersDoNotPersist() throws Exception {
        for (String bad : List.of("0", "21", "-1", "null", "1.5", "\"2\"")) {
            String body = fixture.get("createOrderRequest").toString().replace("\"quantity\":2", "\"quantity\":" + bad);
            var error = call(send(ORDERS, CREATE_KEY, body), bad.contains(".") || bad.contains("\"") ? 400 : 422);
            assertThat(error.path("code").asText()).isNotBlank();
        }
        String valid = fixture.get("createOrderRequest").toString();
        assertThat(call(send(ORDERS, CREATE_KEY, valid.replace("croissant", "unknown")), 422)
                .get("code").asText()).isEqualTo("UNKNOWN_ITEM");
        call(send(ORDERS, CREATE_KEY, valid.replace("Alex", "  ")), 422);
        call(send(ORDERS, "short", valid), 400);
        call(post(ORDERS).contentType("application/json").content(valid), 400);
        assertThat(countOrders()).isZero();
    }

    @Test
    void jsonFieldTypesAndPaymentOutcomeAreStrict() throws Exception {
        String body = fixture.get("createOrderRequest").toString();
        call(send(ORDERS, CREATE_KEY, body.replace("\"Alex\"", "123")), 400);
        call(send(ORDERS, CREATE_KEY, body.replace("\"Alex\"", "true")), 400);
        call(send(ORDERS, CREATE_KEY, body.replace("\"cappuccino\"", "123")), 400);
        call(send(ORDERS, CREATE_KEY, "{"), 400);
        assertThat(countOrders()).isZero();
        var order = create(CREATE_KEY);
        call(pay(order, "payment-a", "{\"outcome\":0}"), 400);
        call(pay(order, "payment-a", "{\"outcome\":\"APPROVED\"}"), 400);
        call(pay(order, "payment-a", "{}"), 400);
        assertThat(call(get(path(order)), 200)).isEqualTo(order);
    }

    @Test
    void rejectConflictingPayloads() throws Exception {
        var order = create(CREATE_KEY);
        String changed = fixture.get("createOrderRequest").toString().replace("Alex", "Sam");
        var error = call(send(ORDERS, CREATE_KEY, changed), 409);
        assertThat(error).isEqualTo(fixture.at("/errors/idempotencyConflict"));
        assertThat(call(get(path(order)), 200)).isEqualTo(order);
        call(pay(order, "pay-key-1", DECLINE), 200);
        assertThat(call(pay(order, "pay-key-1", APPROVE), 409)).isEqualTo(error);
        assertThat(stock("croissant")).isEqualTo(8);
        assertThat(countOrders()).isOne();
    }

    @Test
    void declinedAttemptCanBeRetriedWithNewKey() throws Exception {
        var order = create(CREATE_KEY);
        var declined = call(pay(order, "pay-key-1", DECLINE), 200);
        assertThat(declined.get("outcome").asText()).isEqualTo("DECLINED");
        assertThat(declined.get("order")).isEqualTo(order);
        assertThat(call(get(path(order) + "/receipt"), 409)).isEqualTo(fixture.at("/errors/unpaidReceipt"));
        assertThat(stock("croissant")).isEqualTo(8);
        var paid = call(pay(order, "pay-key-2", APPROVE), 200);
        assertThat(paid.at("/order/status").asText()).isEqualTo("PAID");
        assertThat(call(pay(order, "pay-key-2", APPROVE), 200)).isEqualTo(paid);
        assertThat(call(pay(order, "pay-key-3", APPROVE), 200)).isEqualTo(paid);
        assertThat(call(pay(order, "pay-key-1", DECLINE), 200)).isEqualTo(declined);
        call(pay(order, "pay-key-4", DECLINE), 409);
        assertThat(stock("croissant")).isEqualTo(7);
        assertThat(stock("cappuccino")).isEqualTo(8);
    }

    @Test
    void insufficientSecondItemRollsBackFirstDeduction() throws Exception {
        var order = create(CREATE_KEY);
        db.update("UPDATE product SET stock=0 WHERE id='croissant'");
        assertThat(call(pay(order, "pay-key-1", APPROVE), 409)).isEqualTo(fixture.at("/errors/insufficientStock"));
        assertThat(stock("cappuccino")).isEqualTo(10);
        assertThat(call(get(path(order)), 200)).isEqualTo(order);
        db.update("UPDATE product SET stock=1 WHERE id='croissant'");
        call(pay(order, "pay-key-1", APPROVE), 200);
        assertThat(stock("cappuccino")).isEqualTo(8);
        assertThat(stock("croissant")).isZero();
    }

    @Test
    void unknownOrdersAndMalformedIdsAreDifferentErrors() throws Exception {
        call(get(ORDERS + "/not-a-uuid"), 400);
        call(get(ORDERS + "/0-0-0-0-0"), 400);
        String missing = ORDERS + "/" + java.util.UUID.randomUUID();
        call(get(missing), 404);
        call(get(missing + "/receipt"), 404);
        call(send(missing + "/payments/mock", "pay-key-1", APPROVE), 404);
    }

    MockHttpServletRequestBuilder queue(String password) {
        String credentials = Base64.getEncoder().encodeToString(("owner:" + password).getBytes(StandardCharsets.UTF_8));
        return get(QUEUE).header("Authorization", "Basic " + credentials);
    }

    @Test
    void queueRequiresOwnerAndSortsByPaymentThenNumber() throws Exception {
        assertThat(call(get(QUEUE), 401).get("code").asText()).isEqualTo("UNAUTHORIZED");
        call(queue("wrong"), 401);
        call(queue("coffee-demo").param("status", "PENDING_PAYMENT"), 400);
        var first = create(CREATE_KEY);
        var second = create("order-key-02");
        create("order-key-03");
        call(pay(second, "pay-key-1", APPROVE), 200);
        call(pay(first, "pay-key-1", APPROVE), 200);
        db.update("UPDATE shop_order SET paid_at='2026-11-04 10:00:00' WHERE id=?", first.get("id").asText());
        db.update("UPDATE shop_order SET paid_at='2026-11-03 10:00:00' WHERE id=?", second.get("id").asText());
        var orders = call(queue("coffee-demo"), 200).get("orders");
        assertThat(orders.size()).isEqualTo(2);
        assertThat(orders.at("/0/id")).isEqualTo(second.get("id"));
        assertThat(orders.at("/1/id")).isEqualTo(first.get("id"));
        db.update("UPDATE shop_order SET paid_at='2026-11-03 10:00:00' WHERE paid_at IS NOT NULL");
        var tied = call(queue("coffee-demo").param("status", "PAID"), 200).get("orders");
        assertThat(tied.at("/0/orderNumber").asText()).isLessThan(tied.at("/1/orderNumber").asText());
    }

    private <T> List<T> race(Callable<T> left, Callable<T> right) throws Exception {
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<T> a = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return left.call();
            });
            Future<T> b = pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return right.call();
            });
            return List.of(a.get(30, TimeUnit.SECONDS), b.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentCreatingWithSameKeyReturnsOneOrder() throws Exception {
        var results = race(() -> create(CREATE_KEY), () -> create(CREATE_KEY));
        assertThat(results.get(0)).isEqualTo(results.get(1));
        assertThat(countOrders()).isOne();
    }

    @Test
    void concurrentPaymentsEvenWithDifferentKeysDeductOnce() throws Exception {
        var order = create(CREATE_KEY);
        var results = race(() -> call(pay(order, "payment-a", APPROVE), 200),
                () -> call(pay(order, "payment-b", APPROVE), 200));
        assertThat(results.get(0)).isEqualTo(results.get(1));
        assertThat(stock("croissant")).isEqualTo(7);
        assertThat(stock("cappuccino")).isEqualTo(8);
    }

    @Test
    void onlyOnePurchaseWinsLastCroissant() throws Exception {
        db.update("UPDATE product SET stock=1 WHERE id='croissant'");
        var a = create(CREATE_KEY);
        var b = create("order-key-02");
        var statuses = race(
                () -> http.perform(pay(a, "payment-a", APPROVE)).andReturn().getResponse().getStatus(),
                () -> http.perform(pay(b, "payment-b", APPROVE)).andReturn().getResponse().getStatus());
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(stock("croissant")).isZero();
        assertThat(stock("cappuccino")).isEqualTo(8);
        assertThat(List.of(call(get(path(a)), 200).get("status").asText(),
                call(get(path(b)), 200).get("status").asText())).containsExactlyInAnyOrder("PAID", "PENDING_PAYMENT");
    }

    @Test
    void duplicateFieldsMustNeverReachCheckout() throws Exception {
        String body = fixture.get("createOrderRequest").toString();
        for (String line : List.of(
                "{\"itemId\":\"cookie\",\"quantity\":1,\"quantity\":2}",
                "{\"quantity\":1,\"quantity\":2,\"itemId\":\"cookie\"}")) {
            call(send(ORDERS, CREATE_KEY, "{\"customerName\":\"Alex\",\"items\":[" + line + "]}"), 400);
        }
        call(send(ORDERS, CREATE_KEY, body.replace("\"Alex\"", "\"A\",\"customerName\":\"B\"")), 400);
        assertThat(countOrders()).isZero();
        var order = create(CREATE_KEY);
        call(pay(order, "payment-a", "{\"outcome\":\"DECLINE\",\"outcome\":\"APPROVE\"}"), 400);
        assertThat(call(get(path(order)), 200)).isEqualTo(order);
    }

    @Test
    void paymentDoesNotNormalizeUnrecognizedDecisions() throws Exception {
        var order = create(CREATE_KEY);
        for (String invalid : List.of(" APPROVE ", "APPROVE\n", "DECLINE ", "approve", "0", "")) {
            call(pay(order, "payment-a", json.createObjectNode().put("outcome", invalid).toString()), 400);
        }
        assertThat(stock("cappuccino")).isEqualTo(10);
        assertThat(call(get(path(order)), 200)).isEqualTo(order);
    }

    @Test
    void validatesUnicodeNamesByCodePoint() throws Exception {
        String body = fixture.get("createOrderRequest").toString();
        for (String name : List.of("\u3000", "\u00a0 ", "a".repeat(80) + "☕")) {
            call(send(ORDERS, CREATE_KEY, body.replace("Alex", name)), 422);
        }
        String name = "李".repeat(79) + "💡";
        var result = call(send(ORDERS, CREATE_KEY, body.replace("Alex", name)), 201);
        assertThat(result.get("customerName").asText()).isEqualTo(name);
    }

    @Test
    void frameworkErrorsAlsoFollowTheApiContract() throws Exception {
        assertThat(call(get(ORDERS), 405).path("code").asText()).isEqualTo("METHOD_NOT_ALLOWED");
        assertThat(call(send(ORDERS, CREATE_KEY, "{}").contentType("text/plain"), 415)
                .path("code").asText()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
        call(queue("coffee-demo").param("status", ""), 400);
        call(send(ORDERS, CREATE_KEY, fixture.get("createOrderRequest").toString()
                .replace("\"Alex\"", "\"Alex\",\"price\":1")), 400);
        assertThat(countOrders()).isZero();
    }

    @Test
    void bothEndsOfKeyRangeAreInclusive() throws Exception {
        String cart = fixture.get("createOrderRequest").toString();
        for (int length : List.of(7, 129)) call(send(ORDERS, "k".repeat(length), cart), 400);
        create("k".repeat(8));
        create("k".repeat(128));
        assertThat(countOrders()).isEqualTo(2);
    }

    @Test
    void concurrentConflictingPaymentUsesOnlyOneDecision() throws Exception {
        var order = create(CREATE_KEY);
        var statuses = race(
                () -> http.perform(pay(order, "payment-a", APPROVE)).andReturn().getResponse().getStatus(),
                () -> http.perform(pay(order, "payment-a", DECLINE)).andReturn().getResponse().getStatus());
        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        boolean approved = statuses.get(0) == 200;
        assertThat(stock("croissant")).isEqualTo(approved ? 7 : 8);
        assertThat(call(get(path(order)), 200).get("status").asText())
                .isEqualTo(approved ? "PAID" : "PENDING_PAYMENT");
    }

    @Test
    void productDisabledBetweenOrderAndPaymentRollsBack() throws Exception {
        var order = create(CREATE_KEY);
        db.update("UPDATE product SET enabled=false WHERE id='croissant'");
        call(pay(order, "payment-a", APPROVE), 409);
        assertThat(stock("cappuccino")).isEqualTo(10);
        assertThat(call(get(path(order)), 200)).isEqualTo(order);
        assertThat(call(get("/api/v1/menu"), 200).get("comboOffers").size()).isZero();
    }


    @Test
    void sixOperationsMatchTheSubmittedContract() throws Exception {
        var spec = OpenApiInteractionValidator.createForSpecificationUrl(
                Path.of("openapi.yaml").toUri().toString()).build();
        var valid = openApi().isValid(spec);
        http.perform(get("/api/v1/menu")).andExpect(valid);
        var created = http.perform(send(ORDERS, CREATE_KEY, fixture.get("createOrderRequest").toString()))
                .andExpect(status().isCreated()).andExpect(valid).andReturn().getResponse();
        var order = json.readTree(created.getContentAsByteArray());
        http.perform(get(path(order))).andExpect(valid);
        http.perform(get(path(order) + "/receipt")).andExpect(status().isConflict()).andExpect(valid);
        http.perform(pay(order, "contract-decline", DECLINE)).andExpect(valid);
        http.perform(pay(order, "contract-approve", APPROVE)).andExpect(valid);
        http.perform(get(path(order) + "/receipt")).andExpect(status().isOk()).andExpect(valid);
        http.perform(queue("coffee-demo").param("status", "PAID")).andExpect(status().isOk()).andExpect(valid);
    }

    @Test
    void lockTimeoutRollsBackTheClaimAndCanBeRetried() throws Exception {
        var order = create(CREATE_KEY);
        try (var blocker = db.getDataSource().getConnection()) {
            blocker.setAutoCommit(false);
            try (var sql = blocker.prepareStatement("SELECT stock FROM product WHERE id='croissant' FOR UPDATE")) {
                sql.executeQuery().close();
                var error = call(pay(order, "payment-a", APPROVE), 503);
                assertThat(error.path("code").asText()).isEqualTo("DATABASE_UNAVAILABLE");
                assertThat(stock("cappuccino")).isEqualTo(10);
                assertThat(call(get(path(order)), 200)).isEqualTo(order);
            } finally {
                blocker.rollback();
            }
        }
        call(pay(order, "payment-a", APPROVE), 200);
        assertThat(stock("cappuccino")).isEqualTo(8);
        assertThat(stock("croissant")).isEqualTo(7);
    }

    @Test
    void lostPaymentResponseCanBeRecoveredWithTheOriginalKey() throws Exception {
        var order = create(CREATE_KEY);
        // Discard the response after the server has committed.
        http.perform(pay(order, "payment-a", APPROVE)).andReturn();
        var committed = call(get(path(order)), 200);
        assertThat(committed.get("status").asText()).isEqualTo("PAID");
        assertThat(call(pay(order, "payment-a", APPROVE), 200).get("order")).isEqualTo(committed);
        assertThat(stock("croissant")).isEqualTo(7);
    }

    @Test
    void everyRequestHasItsOwnTraceIdIncludingUnauthorizedRequests() throws Exception {
        var first = http.perform(get(QUEUE)).andExpect(status().isUnauthorized()).andReturn().getResponse();
        var second = http.perform(get("/api/v1/menu")).andReturn().getResponse();
        assertThat(first.getHeader("X-Request-Id")).isNotBlank().isNotEqualTo(second.getHeader("X-Request-Id"));
        assertThat(second.getHeader("X-Request-Id")).isNotBlank();
    }


    @Test
    void expiredSnapshotsReplayWithoutCreatingOrdersOrPaymentAttempts() throws Exception {
        var order = create(CREATE_KEY);
        var declined = call(pay(order, "payment-a", DECLINE), 200);
        var paid = call(pay(order, "payment-b", APPROVE), 200);
        call(pay(order, "payment-c", APPROVE), 200);

        db.update("UPDATE request_log SET cache_until=CURRENT_TIMESTAMP - INTERVAL 1 SECOND");
        requestLog.expireResponses();
        assertThat(db.queryForObject("SELECT COUNT(response) FROM request_log", Integer.class)).isZero();
        assertThat(create(CREATE_KEY)).isEqualTo(order);
        assertThat(call(pay(order, "payment-a", DECLINE), 200)).isEqualTo(declined);
        assertThat(call(pay(order, "payment-b", APPROVE), 200)).isEqualTo(paid);
        call(pay(order, "payment-a", APPROVE), 409);
        assertThat(countOrders()).isOne();
        assertThat(stock("croissant")).isEqualTo(7);
        assertThat(db.queryForList("SELECT outcome FROM payment_attempt ORDER BY id", String.class))
                .containsExactly("DECLINED", "APPROVED");
    }

    @Test
    void deadlockVictimRetriesWithAWholeNewTransactionAndABound() {
        var calls = new AtomicInteger();
        var deadlock = new PessimisticLockingFailureException("simulated victim",
                new SQLException("deadlock", "40001", 1213));
        int result = transactions.execute(Isolation.READ_COMMITTED, () -> {
            db.update("UPDATE product SET stock=stock-1 WHERE id='croissant'");
            if (calls.incrementAndGet() == 1) throw deadlock;
            return stock("croissant");
        });
        assertThat(result).isEqualTo(7);
        calls.set(0);
        assertThatThrownBy(() -> transactions.execute(Isolation.READ_COMMITTED, () -> {
            calls.incrementAndGet();
            throw deadlock;
        })).isSameAs(deadlock);
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void rejectUnacceptableRepresentationBeforeAnyWrite() throws Exception {
        var cart = fixture.get("createOrderRequest").toString();
        call(send(ORDERS, CREATE_KEY, cart).accept("text/plain"), 406);
        assertThat(countOrders()).isZero();
        var order = create(CREATE_KEY);
        call(pay(order, "payment-a", APPROVE).accept("text/plain"), 406);
        assertThat(stock("croissant")).isEqualTo(8);
        assertThat(call(get(path(order)), 200)).isEqualTo(order);
        call(get(path(order) + "/unknown"), 404);
    }

}
