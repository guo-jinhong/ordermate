package com.ecommerce.integration;

import com.ecommerce.dto.CreateOrderDTO;
import com.ecommerce.dto.OrderItemDTO;
import com.ecommerce.dto.v2.ConfirmationDtos;
import com.ecommerce.dto.v2.ConversationDtos;
import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.dto.v2.RunDtos;
import com.ecommerce.dto.v2.TaskDtos;
import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.SelectionTaskStatus;
import com.ecommerce.exception.BusinessException;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.service.OrderService;
import com.ecommerce.service.v2.AgentConfirmationService;
import com.ecommerce.service.v2.AgentConversationService;
import com.ecommerce.service.v2.AgentPlanService;
import com.ecommerce.service.v2.AgentRunService;
import com.ecommerce.service.v2.AgentTaskService;
import com.ecommerce.service.v2.ArchiveCleanupService;
import com.ecommerce.service.v2.V2Outcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * C 批真实 MySQL 验证：确认准备、单事务下单、结果核实、保留意图保护与归档物理清理。
 * 对应 J06—J09，并复核 J04 的改版与批准竞争、J10 的归档与清理。
 * 只在 ORDERMATE_MYSQL_CHECK=1 时执行，使用工程脚本提供的唯一临时库。
 */
@EnabledIfEnvironmentVariable(named = "ORDERMATE_MYSQL_CHECK", matches = "1")
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.show-sql=false",
        "spring.flyway.enabled=true",
        "agent.run-lease-seconds=600",
        "agent.service-token=integration-test-service-token-0123456789abcdef"
})
class LocalV2ConfirmationFlowTest {

    static final String DATABASE = System.getenv().getOrDefault("ORDERMATE_MYSQL_TEST_SCHEMA",
            "ordermate_check_" + UUID.randomUUID().toString().replace("-", ""));
    static final String BASE = System.getenv("ORDERMATE_MYSQL_JDBC_BASE");
    static final String USER = System.getenv("ORDERMATE_MYSQL_USER");
    static final String PASSWORD = System.getenv("ORDERMATE_MYSQL_PASSWORD");

    static final String SCHEMA = """
            {"schemaVersion":1,"productTypes":["phone","charger"],"attributes":{
              "product_type":{"type":"enum","values":["phone","charger"]},
              "brand":{"type":"bounded_string","maxLength":20},
              "charging_port":{"type":"enum","values":["usb_c","lightning"]},
              "connector_type":{"type":"enum","values":["usb_c","lightning"]}}}
            """;

    /** 记录本次是否由本类创建临时库；由本类创建时在结束时删除，避免影响其它测试类的建库约定。 */
    static boolean createdDatabase;

    static {
        if ("1".equals(System.getenv("ORDERMATE_MYSQL_CHECK")) && BASE != null && USER != null) {
            if (!DATABASE.matches("ordermate_check_[a-f0-9]{32}")) {
                throw new IllegalArgumentException("Invalid isolated test database name");
            }
            try (Connection connection = DriverManager.getConnection(
                    BASE + "/?useSSL=false&allowPublicKeyRetrieval=true", USER, PASSWORD);
                 Statement statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE `" + DATABASE + "` CHARACTER SET utf8mb4");
                createdDatabase = true;
            } catch (Exception e) {
                throw new IllegalStateException("准备临时测试库失败", e);
            }
        }
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> BASE + "/" + DATABASE
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
        registry.add("spring.datasource.username", () -> USER);
        registry.add("spring.datasource.password", () -> PASSWORD);
    }

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    AgentConversationService conversations;
    @Autowired
    AgentRunService runs;
    @Autowired
    AgentTaskService tasks;
    @Autowired
    AgentPlanService plans;
    @Autowired
    AgentConfirmationService confirmations;
    @Autowired
    ArchiveCleanupService cleanup;
    @Autowired
    OrderService orderService;
    @Autowired
    OrderRepository orders;
    @Autowired
    org.springframework.transaction.PlatformTransactionManager transactionManager;
    @org.springframework.boot.test.mock.mockito.SpyBean
    com.ecommerce.service.ShoppingCartService shoppingCart;

    @AfterAll
    static void releaseOwnDatabase() {
        // 本类先于其它测试类执行并自建临时库时，结束后删除，恢复共享库由首个测试类创建的约定。
        if (!createdDatabase || BASE == null) {
            return;
        }
        try (Connection connection = DriverManager.getConnection(
                BASE + "/?useSSL=false&allowPublicKeyRetrieval=true", USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS `" + DATABASE + "`");
        } catch (Exception e) {
            throw new IllegalStateException("回收临时测试库失败", e);
        }
    }

    // ---------- J06/J07/J09：准备、批准、重放与只读恢复 ----------

    @Test
    void approveCreatesSingleOrderAndReplaysCommittedResult() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);

        assertThat(pending.status()).isEqualTo(ConfirmationStatus.PENDING);
        assertThat(pending.token()).startsWith("om2_").hasSize(47);
        assertThat(pending.totalAmount()).isEqualTo("2100.00");
        assertThat(pending.shippingSummary().phone()).isEqualTo("138****5678");
        assertThat(pending.items()).hasSize(2);

        ConfirmationDtos.DecisionView executed = confirmations.decide(fixture.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true)).require();
        assertThat(executed.status()).isEqualTo(ConfirmationStatus.EXECUTED);
        assertThat(executed.orderSummary().orderId()).isNotNull();
        assertThat(executed.orderSummary().totalAmount()).isEqualTo("2100.00");

        assertThat(stock(fixture.phoneId())).isEqualTo(4);
        assertThat(soldCount(fixture.phoneId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shopping_carts WHERE user_id = ? AND product_id = ?",
                Integer.class, fixture.userId(), fixture.phoneId())).isZero();
        Map<String, Object> taskRow = jdbc.queryForMap(
                "SELECT status, order_id, version, active_confirmation_id, purchase_intent_key "
                        + "FROM om_selection_tasks WHERE id = ?", fixture.taskId());
        assertThat(taskRow.get("status")).isEqualTo("COMPLETED");
        assertThat(taskRow.get("order_id")).isNotNull();
        assertThat(taskRow.get("active_confirmation_id")).isNull();
        assertThat(taskRow.get("purchase_intent_key")).isEqualTo(intentOf(fixture.userId()));

        // 重复批准：原 token 与原意图返回同一订单，不新增订单或库存扣减。
        ConfirmationDtos.DecisionView replay = confirmations.decide(fixture.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true)).require();
        assertThat(replay.status()).isEqualTo(ConfirmationStatus.EXECUTED);
        assertThat(replay.orderSummary().orderId()).isEqualTo(executed.orderSummary().orderId());
        assertThat(orderCount(fixture.userId())).isEqualTo(1);
        assertThat(stock(fixture.phoneId())).isEqualTo(4);

        // 只读恢复：按原 token 读取最新已提交结果，无写入。
        ConfirmationDtos.ResultView result = confirmations.get(fixture.userId(), pending.token(),
                fixture.conversationId());
        assertThat(result.confirmation().status()).isEqualTo(ConfirmationStatus.EXECUTED);
        assertThat(result.orderSummary().orderId()).isEqualTo(executed.orderSummary().orderId());
        assertThat(result.expired()).isFalse();

        // 已完成任务不能再准备新确认。
        assertThatThrownBy(() -> confirmations.prepare(fixture.userId(), fixture.taskId(),
                new ConfirmationDtos.CreateRequest(taskVersion(fixture.taskId()), fixture.planId(),
                        fixture.addressId(), "DEMO", null),
                fixture.runId(), fixture.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(error -> assertThat(((V2ApiException) error).getErrorCode()).isEqualTo("TASK_CLOSED"));
    }

    @Test
    void declineKeepsPlanReadyAndAllowsNewConfirmation() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        long versionAfterPrepare = taskVersion(fixture.taskId());

        ConfirmationDtos.DecisionView cancelled = confirmations.decide(fixture.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(fixture.conversationId(), false)).require();
        assertThat(cancelled.status()).isEqualTo(ConfirmationStatus.CANCELLED);
        assertThat(taskVersion(fixture.taskId())).isEqualTo(versionAfterPrepare);
        assertThat(jdbc.queryForObject("SELECT active_confirmation_id FROM om_selection_tasks WHERE id = ?",
                String.class, fixture.taskId())).isNull();
        assertThat(jdbc.queryForObject("SELECT status FROM om_selection_tasks WHERE id = ?",
                String.class, fixture.taskId())).isEqualTo("PLAN_READY");
        assertThat(orderCount(fixture.userId())).isZero();

        ConfirmationDtos.ConfirmationView again = prepare(fixture);
        assertThat(again.token()).isNotEqualTo(pending.token());
        assertThat(again.status()).isEqualTo(ConfirmationStatus.PENDING);

        // 放弃后的旧 token 再次批准返回已取消终态。
        V2Outcome<ConfirmationDtos.DecisionView> stale = confirmations.decide(fixture.userId(),
                pending.token(), new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true));
        assertThat(stale.errorCode()).isEqualTo("CONFIRMATION_CANCELLED");
    }

    @Test
    void expiredConfirmationIsRejectedAndReadOnlyGetDerivesExpiry() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        expire(pending.id());

        V2Outcome<ConfirmationDtos.DecisionView> outcome = confirmations.decide(fixture.userId(),
                pending.token(), new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true));
        assertThat(outcome.errorCode()).isEqualTo("CONFIRMATION_EXPIRED");
        assertThat(confirmationStatus(pending.id())).isEqualTo("EXPIRED");
        assertThat(orderCount(fixture.userId())).isZero();

        // 新确认 PENDING 但已过期：GET 派生 EXPIRED，数据库不改写。
        ConfirmationDtos.ConfirmationView again = prepare(fixture);
        expire(again.id());
        ConfirmationDtos.ResultView result = confirmations.get(fixture.userId(), again.token(),
                fixture.conversationId());
        assertThat(result.expired()).isTrue();
        assertThat(result.confirmation().status()).isEqualTo(ConfirmationStatus.EXPIRED);
        assertThat(result.errorCode()).isEqualTo("CONFIRMATION_EXPIRED");
        assertThat(confirmationStatus(again.id())).isEqualTo("PENDING");
        assertThat(orderCount(fixture.userId())).isZero();
    }

    // ---------- J06：价格、属性、地址、库存变化拒绝旧确认 ----------

    @Test
    void priceChangeInvalidatesConfirmationBeforeOrder() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        jdbc.update("UPDATE products SET price = ? WHERE id = ?", new BigDecimal("2100.00"), fixture.phoneId());

        V2Outcome<ConfirmationDtos.DecisionView> outcome = confirmations.decide(fixture.userId(),
                pending.token(), new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true));
        assertThat(outcome.errorCode()).isEqualTo("PRICE_CHANGED");
        assertThat(confirmationStatus(pending.id())).isEqualTo("INVALIDATED");
        assertThat(jdbc.queryForObject("SELECT status FROM om_selection_tasks WHERE id = ?",
                String.class, fixture.taskId())).isEqualTo("READY_TO_PLAN");
        assertThat(jdbc.queryForObject("SELECT current_plan_id FROM om_selection_tasks WHERE id = ?",
                String.class, fixture.taskId())).isNull();
        assertThat(jdbc.queryForObject("SELECT invalidation_code FROM om_selection_plans WHERE id = ?",
                String.class, fixture.planId())).isEqualTo("PRICE_CHANGED");
        assertThat(orderCount(fixture.userId())).isZero();
        assertThat(stock(fixture.phoneId())).isEqualTo(5);
    }

    @Test
    void attributeVersionChangeInvalidatesConfirmation() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        jdbc.update("UPDATE products SET attributes_version = attributes_version + 1 WHERE id = ?",
                fixture.chargerId());

        V2Outcome<ConfirmationDtos.DecisionView> outcome = confirmations.decide(fixture.userId(),
                pending.token(), new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true));
        assertThat(outcome.errorCode()).isEqualTo("PLAN_STALE");
        assertThat(confirmationStatus(pending.id())).isEqualTo("INVALIDATED");
        assertThat(orderCount(fixture.userId())).isZero();
    }

    @Test
    void addressChangeInvalidatesConfirmation() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        jdbc.update("UPDATE addresses SET phone = ? WHERE id = ?", "13900000000", fixture.addressId());

        V2Outcome<ConfirmationDtos.DecisionView> outcome = confirmations.decide(fixture.userId(),
                pending.token(), new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true));
        assertThat(outcome.errorCode()).isEqualTo("ADDRESS_CHANGED");
        assertThat(confirmationStatus(pending.id())).isEqualTo("INVALIDATED");
        assertThat(orderCount(fixture.userId())).isZero();
    }

    @Test
    void insufficientStockRejectsWholeOrderWithoutPartialDeduction() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        jdbc.update("UPDATE products SET stock = 0 WHERE id = ?", fixture.chargerId());

        V2Outcome<ConfirmationDtos.DecisionView> outcome = confirmations.decide(fixture.userId(),
                pending.token(), new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true));
        assertThat(outcome.errorCode()).isEqualTo("STOCK_CHANGED");
        assertThat(confirmationStatus(pending.id())).isEqualTo("INVALIDATED");
        assertThat(orderCount(fixture.userId())).isZero();
        // 第一件商品未被扣减，证明整单未写入。
        assertThat(stock(fixture.phoneId())).isEqualTo(5);
        assertThat(soldCount(fixture.phoneId())).isZero();
    }

    // ---------- J04/J07：并发批准与改版竞争 ----------

    @Test
    void concurrentApprovalProducesExactlyOneOrder() throws Exception {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Callable<String> call = () -> {
                start.await(10, TimeUnit.SECONDS);
                try {
                    confirmations.decide(fixture.userId(), pending.token(),
                            new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true)).require();
                    return "OK";
                } catch (V2ApiException ex) {
                    return ex.getErrorCode();
                }
            };
            futures.add(pool.submit(call));
        }
        start.countDown();
        List<String> results = new ArrayList<>();
        for (Future<String> future : futures) {
            results.add(future.get(60, TimeUnit.SECONDS));
        }
        pool.shutdownNow();

        assertThat(results).anyMatch("OK"::equals);
        assertThat(orderCount(fixture.userId())).isEqualTo(1);
        assertThat(stock(fixture.phoneId())).isEqualTo(4);
        assertThat(confirmationStatus(pending.id())).isEqualTo("EXECUTED");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM om_purchase_confirmations WHERE id = ? AND order_id IS NOT NULL",
                Integer.class, pending.id())).isEqualTo(1);
        // 失败的一方只能是可判定的并发/终态原因，不能产生第二笔订单。
        assertThat(results).allMatch(result -> result.equals("OK")
                || result.equals("LOCK_CONFLICT")
                || result.equals("CONFIRMATION_INVALIDATED")
                || result.equals("CONFIRMATION_EXPIRED"));
    }

    @Test
    void requirementChangeBeforeApprovalConvergesToInvalidated() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        long version = taskVersion(fixture.taskId());
        tasks.update(fixture.userId(), fixture.taskId(),
                new TaskDtos.UpdateRequest(version, "5000.00", fixture.requirements()),
                fixture.runId(), fixture.runOwner());

        V2Outcome<ConfirmationDtos.DecisionView> outcome = confirmations.decide(fixture.userId(),
                pending.token(), new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true));
        assertThat(outcome.errorCode()).isEqualTo("CONFIRMATION_INVALIDATED");
        assertThat(taskStatus(fixture.taskId())).isEqualTo("READY_TO_PLAN");
        assertThat(orderCount(fixture.userId())).isZero();
    }

    // ---------- J02/J07：归属与保留意图 ----------

    @Test
    void crossAccountTokenIsHidden() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        long otherUser = user();

        assertThatThrownBy(() -> confirmations.decide(otherUser, pending.token(),
                new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(error -> {
                    assertThat(((V2ApiException) error).getStatus()).isEqualTo(404);
                    assertThat(((V2ApiException) error).getErrorCode()).isEqualTo("RESOURCE_NOT_FOUND");
                });
        assertThatThrownBy(() -> confirmations.get(otherUser, pending.token(), fixture.conversationId()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(error -> assertThat(((V2ApiException) error).getStatus()).isEqualTo(404));
    }

    @Test
    void publicOrderEntryRejectsReservedIntentKey() {
        Fixture fixture = fixture();
        String reserved = "om2_" + UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        CreateOrderDTO request = CreateOrderDTO.builder()
                .addressId(fixture.addressId())
                .paymentMethod("DEMO")
                .idempotencyKey(reserved)
                .items(List.of(OrderItemDTO.builder().productId(fixture.phoneId()).quantity(1).build()))
                .build();
        // 公开下单入口拒绝 om2_ 命名空间；内部受信流程可直接使用任务的稳定意图。
        org.springframework.security.core.Authentication authentication =
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        fixture.userId(), null, List.of());
        assertThatThrownBy(() -> new com.ecommerce.controller.OrderController(orderService)
                .createOrder(authentication, request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("reserved");
        assertThat(orderCount(fixture.userId())).isZero();
    }

    // ---------- J10：归档收敛与 30 天物理清理 ----------

    @Test
    void archiveCancelsPendingConfirmation() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        conversations.archive(fixture.userId(), fixture.conversationId());

        V2Outcome<ConfirmationDtos.DecisionView> outcome = confirmations.decide(fixture.userId(),
                pending.token(), new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true));
        assertThat(outcome.errorCode()).isEqualTo("CONFIRMATION_CANCELLED");
        assertThat(orderCount(fixture.userId())).isZero();
    }

    @Test
    void purgeDeletesArchivedConversationAfterRetentionAndKeepsOrder() {
        Fixture fixture = fixture();
        ConfirmationDtos.ConfirmationView pending = prepare(fixture);
        confirmations.decide(fixture.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(fixture.conversationId(), true)).require();
        String intent = intentOf(fixture.userId());
        conversations.archive(fixture.userId(), fixture.conversationId());

        // 未满保留期不清理。
        assertThat(cleanup.purgeExpiredArchives(Instant.now(), 30, 100)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_conversations WHERE id = ?",
                Integer.class, fixture.conversationId())).isEqualTo(1);

        jdbc.update("UPDATE om_conversations SET archived_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 31 DAY) "
                + "WHERE id = ?", fixture.conversationId());
        assertThat(cleanup.purgeExpiredArchives(Instant.now(), 30, 100)).isEqualTo(1);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_conversations WHERE id = ?",
                Integer.class, fixture.conversationId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_messages WHERE conversation_id = ?",
                Integer.class, fixture.conversationId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_selection_tasks WHERE id = ?",
                Integer.class, fixture.taskId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_selection_plans WHERE id = ?",
                Integer.class, fixture.planId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_purchase_confirmations WHERE id = ?",
                Integer.class, pending.id())).isZero();
        // 原订单与幂等键继续保留。
        assertThat(orderCount(fixture.userId())).isEqualTo(1);
        assertThat(intentOf(fixture.userId())).isEqualTo(intent);
        assertThat(orders.findByUserIdAndIdempotencyKey(fixture.userId(), intent)).isPresent();
    }

    // ---------- 夹具 ----------

    @Test
    void duplicateDeclineReturnsSameSuccessfulCancellation() {
        Fixture f = fixture();
        var pending = prepare(f);
        var request = new ConfirmationDtos.DecisionRequest(f.conversationId(), false);
        confirmations.decide(f.userId(), pending.token(), request).require();
        assertThat(confirmations.decide(f.userId(), pending.token(), request).require().status())
                .isEqualTo(ConfirmationStatus.CANCELLED);
        assertThat(orderCount(f.userId())).isZero();
    }

    @Test
    void approvalWaitingForProductLockMustRecheckExpiry() throws Exception {
        Fixture f = fixture();
        var pending = prepare(f);
        jdbc.update("UPDATE om_purchase_confirmations SET expires_at=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 2 SECOND) WHERE id=?", pending.id());
        ExecutorService pool = Executors.newSingleThreadExecutor();
        var result = new java.util.concurrent.atomic.AtomicReference<Future<V2Outcome<ConfirmationDtos.DecisionView>>>();
        try {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM products WHERE id=? FOR UPDATE", Long.class, f.phoneId());
                result.set(pool.submit(() -> confirmations.decide(f.userId(), pending.token(),
                        new ConfirmationDtos.DecisionRequest(f.conversationId(), true))));
                assertThatThrownBy(() -> result.get().get(500, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                try { Thread.sleep(1800); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new RuntimeException(ex); }
            });
            assertThat(result.get().get(15, TimeUnit.SECONDS).errorCode()).isEqualTo("CONFIRMATION_EXPIRED");
            assertThat(confirmationStatus(pending.id())).isEqualTo("EXPIRED");
            assertThat(orderCount(f.userId())).isZero();
            assertThat(stock(f.phoneId())).isEqualTo(5);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void mixedCaseReservedIntentCannotBypassPublicController() {
        Fixture f = fixture();
        var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(f.userId(), null, List.of());
        var request = orderRequest(f, "OM2_" + "a".repeat(48));
        assertThatThrownBy(() -> new com.ecommerce.controller.OrderController(orderService).createOrder(auth, request))
                .isInstanceOf(BusinessException.class).hasMessageContaining("reserved");
        assertThat(orderCount(f.userId())).isZero();
    }

    @Test
    void matchingIntentWithDifferentShippingTermsIsRejected() {
        Fixture f = fixture();
        var pending = prepare(f);
        String key = taskIntent(f.taskId());
        CreateOrderDTO other = orderRequest(f, key);
        other.setRemark("其他下单意图的备注");
        orderService.createOrder(f.userId(), other);
        var result = confirmations.decide(f.userId(), pending.token(), new ConfirmationDtos.DecisionRequest(f.conversationId(), true));
        assertThat(result.errorCode()).isEqualTo("INTENT_CONFLICT");
        assertThat(confirmationStatus(pending.id())).isNotEqualTo("EXECUTED");
        assertThat(orderCount(f.userId())).isEqualTo(1);
    }

    @Test
    void matchingCommittedOrderRecoversWithoutRecheckingConsumedStock() {
        Fixture f = fixture();
        var pending = prepare(f);
        var original = orderService.createOrder(f.userId(), orderRequest(f, taskIntent(f.taskId())));
        jdbc.update("UPDATE products SET stock=0 WHERE id=?", f.phoneId());
        var recovered = confirmations.decide(f.userId(), pending.token(), new ConfirmationDtos.DecisionRequest(f.conversationId(), true)).require();
        assertThat(recovered.orderSummary().orderId()).isEqualTo(original.getId());
        assertThat(orderCount(f.userId())).isEqualTo(1);
        assertThat(soldCount(f.phoneId())).isEqualTo(1);
    }

    @Test
    void failureAfterOrderPersistenceRollsBackEveryBusinessWrite() {
        Fixture f = fixture();
        var pending = prepare(f);
        org.mockito.Mockito.doThrow(new IllegalStateException("injected failure after saving order"))
                .when(shoppingCart).removeProductsFromCart(org.mockito.ArgumentMatchers.eq(f.userId()), org.mockito.ArgumentMatchers.anyList());
        assertThatThrownBy(() -> confirmations.decide(f.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(f.conversationId(), true)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(orderCount(f.userId())).isZero();
        assertThat(stock(f.phoneId())).isEqualTo(5);
        assertThat(soldCount(f.phoneId())).isZero();
        assertThat(confirmationStatus(pending.id())).isEqualTo("PENDING");
        assertThat(taskStatus(f.taskId())).isEqualTo("PLAN_READY");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shopping_carts WHERE user_id=?", Integer.class, f.userId())).isEqualTo(1);
    }

    @Test
    void concurrentRequirementChangeAndApprovalConvergeLegally() throws Exception {
        Fixture f = fixture();
        var pending = prepare(f);
        long version = taskVersion(f.taskId());
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> update = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    tasks.update(f.userId(), f.taskId(), new TaskDtos.UpdateRequest(version, "5000.00", f.requirements()), f.runId(), f.runOwner());
                    return "UPDATED";
                } catch (V2ApiException ex) { return ex.getErrorCode(); }
            });
            Future<String> approve = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                var result = confirmations.decide(f.userId(), pending.token(), new ConfirmationDtos.DecisionRequest(f.conversationId(), true));
                return result.failed() ? result.errorCode() : result.value().status().name();
            });
            start.countDown();
            String edit = update.get(20, TimeUnit.SECONDS);
            String decision = approve.get(20, TimeUnit.SECONDS);
            if (decision.equals("EXECUTED")) {
                assertThat(edit).isEqualTo("TASK_CLOSED");
                assertThat(orderCount(f.userId())).isEqualTo(1);
                assertThat(taskStatus(f.taskId())).isEqualTo("COMPLETED");
            } else {
                assertThat(edit).isEqualTo("UPDATED");
                assertThat(decision).isEqualTo("CONFIRMATION_INVALIDATED");
                assertThat(orderCount(f.userId())).isZero();
                assertThat(taskStatus(f.taskId())).isEqualTo("READY_TO_PLAN");
            }
        } finally { pool.shutdownNow(); }
    }

    private String taskIntent(String taskId) {
        return jdbc.queryForObject("SELECT purchase_intent_key FROM om_selection_tasks WHERE id=?", String.class, taskId);
    }

    @Test
    void confirmationIdRestoresOwnedInteractionAndRejectsCrossAccount() {
        Fixture f = fixture();
        var pending = prepare(f);
        var restored = confirmations.get(f.userId(), pending.id(), f.conversationId());
        assertThat(restored.confirmation().token()).isEqualTo(pending.token());
        assertThat(restored.confirmation().status()).isEqualTo(ConfirmationStatus.PENDING);
        assertThatThrownBy(() -> confirmations.get(user(), pending.id(), f.conversationId()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException)e).getStatus()).isEqualTo(404));
        confirmations.decide(f.userId(), pending.token(), new ConfirmationDtos.DecisionRequest(f.conversationId(), false)).require();
        assertThat(confirmations.get(f.userId(), pending.id(), f.conversationId()).confirmation().status())
                .isEqualTo(ConfirmationStatus.CANCELLED);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"SCHEMA", "PRODUCT_OFF", "CATEGORY_OFF", "ADDRESS_DELETED"})
    void changedBusinessConditionsRejectOldConfirmation(String change) {
        Fixture f = fixture();
        var pending = prepare(f);
        switch (change) {
            case "SCHEMA" -> jdbc.update("UPDATE categories SET attribute_schema_version=attribute_schema_version+1 WHERE id=?", f.categoryId());
            case "PRODUCT_OFF" -> jdbc.update("UPDATE products SET status=0 WHERE id=?", f.phoneId());
            case "CATEGORY_OFF" -> jdbc.update("UPDATE categories SET status=0 WHERE id=?", f.categoryId());
            case "ADDRESS_DELETED" -> jdbc.update("DELETE FROM addresses WHERE id=?", f.addressId());
        }
        var result = confirmations.decide(f.userId(), pending.token(), new ConfirmationDtos.DecisionRequest(f.conversationId(), true));
        assertThat(result.errorCode()).isEqualTo(change.equals("ADDRESS_DELETED") ? "ADDRESS_CHANGED" : "PLAN_STALE");
        assertThat(orderCount(f.userId())).isZero();
        assertThat(stock(f.phoneId())).isEqualTo(5);
    }

    private CreateOrderDTO orderRequest(Fixture f, String intent) {
        return CreateOrderDTO.builder().addressId(f.addressId()).paymentMethod("DEMO").idempotencyKey(intent)
                .items(List.of(OrderItemDTO.builder().productId(f.phoneId()).quantity(1).build(),
                        OrderItemDTO.builder().productId(f.chargerId()).quantity(1).build())).build();
    }

    private record Fixture(long userId, long addressId, long categoryId, long phoneId, long chargerId,
                           String conversationId, String runId, String runOwner, String taskId, String planId,
                           UUID phoneRequirement, UUID chargerRequirement, Map<String, Object> requirements) {
    }

    private Fixture fixture() {
        long userId = user();
        long addressId = insert("INSERT INTO addresses(user_id, name, phone, province, city, district, address, "
                + "is_default) VALUES (?,?,?,?,?,?,?,1)", userId, "张三", "13812345678", "广东省", "深圳市",
                "南山区", "科技园南路 88 号 3 栋 501");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        long categoryId = insert("INSERT INTO categories(name, status, attribute_schema, attribute_schema_version) "
                + "VALUES (?,1,CAST(? AS JSON),1)", "v2confirm-" + suffix, SCHEMA);
        long phoneId = insert("INSERT INTO products(name, price, stock, sold_count, status, category_id, attributes, "
                        + "attributes_version) VALUES (?,?,?,0,1,?,CAST(? AS JSON),1)",
                "Phone " + suffix, new BigDecimal("2000.00"), 5, categoryId,
                "{\"product_type\":\"phone\",\"brand\":\"Nova\",\"charging_port\":\"usb_c\"}");
        long chargerId = insert("INSERT INTO products(name, price, stock, sold_count, status, category_id, "
                        + "attributes, attributes_version) VALUES (?,?,?,0,1,?,CAST(? AS JSON),1)",
                "Charger " + suffix, new BigDecimal("100.00"), 5, categoryId,
                "{\"product_type\":\"charger\",\"brand\":\"Nova\",\"connector_type\":\"usb_c\"}");
        insert("INSERT INTO shopping_carts(user_id, product_id, quantity) VALUES (?,?,1)", userId, phoneId);

        String conversationId = UUID.randomUUID().toString();
        conversations.create(userId, new ConversationDtos.CreateRequest(conversationId, "确认测试"));
        RunDtos.StartResponse run = runs.start(userId, conversationId,
                new RunDtos.StartRequest(UUID.randomUUID().toString(), "帮我买手机和充电器"));
        UUID phoneRequirement = UUID.randomUUID();
        UUID chargerRequirement = UUID.randomUUID();
        Map<String, Object> requirements = Map.of(
                "schemaVersion", 1,
                "items", List.of(
                        Map.of("requirementId", phoneRequirement.toString(), "categoryId", categoryId,
                                "productType", "phone", "quantity", 1),
                        Map.of("requirementId", chargerRequirement.toString(), "categoryId", categoryId,
                                "productType", "charger", "quantity", 1)),
                "compatibilityRules", List.of(Map.of("type", "CHARGING_CONNECTOR_MATCH",
                        "deviceRequirementId", phoneRequirement.toString(),
                        "accessoryRequirementId", chargerRequirement.toString())),
                "ranking", "PRICE_ASC");

        TaskDtos.TaskView task = tasks.create(userId, conversationId,
                new TaskDtos.CreateRequest(UUID.randomUUID().toString(), "5000.00", requirements),
                run.runId(), run.runOwner());
        PlanDtos.PlanView plan = plans.create(userId, task.id(), new PlanDtos.CreateRequest(
                        UUID.randomUUID().toString(), task.version(),
                        List.of(new PlanDtos.ItemRequest(phoneId, List.of(
                                        new PlanDtos.AllocationRequest(phoneRequirement, 1))),
                                new PlanDtos.ItemRequest(chargerId, List.of(
                                        new PlanDtos.AllocationRequest(chargerRequirement, 1)))),
                        null),
                run.runId(), run.runOwner());

        return new Fixture(userId, addressId, categoryId, phoneId, chargerId, conversationId,
                run.runId(), run.runOwner(), task.id(), plan.id(),
                phoneRequirement, chargerRequirement, requirements);
    }

    private ConfirmationDtos.ConfirmationView prepare(Fixture fixture) {
        return confirmations.prepare(fixture.userId(), fixture.taskId(),
                        new ConfirmationDtos.CreateRequest(taskVersion(fixture.taskId()), fixture.planId(),
                                fixture.addressId(), "DEMO", null),
                        fixture.runId(), fixture.runOwner())
                .require();
    }

    private long user() {
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        return insert("INSERT INTO users(username, password, email, role, status) VALUES (?,?,?,0,1)",
                "v2conf_" + suffix, "x", "v2conf_" + suffix + "@example.com");
    }

    private long insert(String sql, Object... args) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int index = 0; index < args.length; index++) {
                statement.setObject(index + 1, args[index]);
            }
            return statement;
        }, keys);
        return keys.getKey().longValue();
    }

    private long taskVersion(String taskId) {
        return jdbc.queryForObject("SELECT version FROM om_selection_tasks WHERE id = ?", Long.class, taskId);
    }

    private String taskStatus(String taskId) {
        return jdbc.queryForObject("SELECT status FROM om_selection_tasks WHERE id = ?", String.class, taskId);
    }

    private String confirmationStatus(String confirmationId) {
        return jdbc.queryForObject("SELECT status FROM om_purchase_confirmations WHERE id = ?",
                String.class, confirmationId);
    }

    private void expire(String confirmationId) {
        jdbc.update("UPDATE om_purchase_confirmations SET expires_at = DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND) "
                + "WHERE id = ?", confirmationId);
    }

    private int stock(long productId) {
        return jdbc.queryForObject("SELECT stock FROM products WHERE id = ?", Integer.class, productId);
    }

    private int soldCount(long productId) {
        return jdbc.queryForObject("SELECT sold_count FROM products WHERE id = ?", Integer.class, productId);
    }

    private int orderCount(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id = ?", Integer.class, userId);
    }

    private String intentOf(long userId) {
        return jdbc.queryForObject("SELECT idempotency_key FROM orders WHERE user_id = ?", String.class, userId);
    }
}
