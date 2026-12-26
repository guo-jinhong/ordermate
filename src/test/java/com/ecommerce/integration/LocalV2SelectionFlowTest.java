package com.ecommerce.integration;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.dto.v2.AdminDtos;
import com.ecommerce.dto.v2.CatalogDtos;
import com.ecommerce.dto.v2.ConversationDtos;
import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.dto.v2.TaskDtos;
import com.ecommerce.entity.SelectionTaskStatus;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.service.impl.ProductServiceImpl;
import com.ecommerce.service.v2.AdminCatalogService;
import com.ecommerce.service.v2.AgentCatalogService;
import com.ecommerce.service.v2.AgentConversationService;
import com.ecommerce.service.v2.AgentPlanService;
import com.ecommerce.service.v2.AgentTaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 第二层 B 在真实 MySQL 上的验收：任务版本 CAS、方案金额与约束重算、重放语义、
 * 归档取消关联任务、管理员 schema/属性条件更新及候选检索。
 */
@EnabledIfEnvironmentVariable(named = "ORDERMATE_MYSQL_CHECK", matches = "1")
@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "logging.level.root=WARN",
        "logging.level.com.ecommerce=WARN"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({com.ecommerce.service.v2.LegacyOptionBindingService.class, AgentConversationService.class, com.ecommerce.service.v2.AgentRunService.class,
        AgentTaskService.class, AgentPlanService.class, AgentCatalogService.class,
        AdminCatalogService.class, ProductServiceImpl.class,
        LocalV2SelectionFlowTest.TestBeans.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LocalV2SelectionFlowTest {

    static final String DATABASE = System.getenv().getOrDefault("ORDERMATE_MYSQL_TEST_SCHEMA",
            "ordermate_check_" + UUID.randomUUID().toString().replace("-", ""));
    static final String BASE = System.getenv("ORDERMATE_MYSQL_JDBC_BASE");
    static final String USER = System.getenv("ORDERMATE_MYSQL_USER");
    static final String PASSWORD = System.getenv("ORDERMATE_MYSQL_PASSWORD");
    static final String PHONE = "11111111-1111-4111-8111-111111111111";
    static final String HEADPHONES = "22222222-2222-4222-8222-222222222222";
    static final String CHARGER = "33333333-3333-4333-8333-333333333333";
    static boolean created;

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    AgentConversationService conversations;
    @Autowired
    com.ecommerce.service.v2.AgentRunService runs;
    private com.ecommerce.dto.v2.RunDtos.StartResponse activeRun;
    @Autowired
    AgentTaskService tasks;
    @Autowired
    AgentPlanService plans;
    @Autowired
    AgentCatalogService catalog;
    @Autowired
    AdminCatalogService admin;
    @Autowired
    org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired
    ProductServiceImpl legacyProducts;

    @TestConfiguration
    static class TestBeans {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        AgentProperties agentProperties() {
            AgentProperties properties = new AgentProperties();
            properties.setServiceToken("integration-test-service-token-0123456789");
            return properties;
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        if (!DATABASE.matches("ordermate_check_[a-f0-9]{32}")) {
            throw new IllegalArgumentException("Invalid isolated test database name");
        }
        try (var connection = DriverManager.getConnection(BASE + "/?useSSL=false&allowPublicKeyRetrieval=true", USER, PASSWORD);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + DATABASE + "`");
            created = true;
        }
        registry.add("spring.datasource.url", () -> BASE + "/" + DATABASE
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
        registry.add("spring.datasource.username", () -> USER);
        registry.add("spring.datasource.password", () -> PASSWORD);
    }

    @AfterAll
    static void cleanupOnlyOwnedTestDatabase() throws Exception {
        if (created && DATABASE.matches("ordermate_check_[a-f0-9]{32}")) {
            try (var connection = DriverManager.getConnection(BASE + "/?useSSL=false&allowPublicKeyRetrieval=true", USER, PASSWORD);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE `" + DATABASE + "`");
            }
        }
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM om_purchase_confirmations");
        jdbc.update("DELETE FROM om_selection_plan_items");
        jdbc.update("DELETE FROM om_selection_plans");
        jdbc.update("DELETE FROM om_selection_tasks");
        jdbc.update("DELETE FROM om_messages");
        jdbc.update("DELETE FROM om_conversations");
        jdbc.update("DELETE FROM order_items");
        jdbc.update("DELETE FROM orders");
        jdbc.update("DELETE FROM shopping_carts");
        jdbc.update("DELETE FROM addresses");
        jdbc.update("DELETE FROM products");
        jdbc.update("DELETE FROM categories");
        jdbc.update("DELETE FROM users");
        jdbc.update("INSERT INTO users(id,username,password,email,role,status) "
                + "VALUES (1,'v2user','unused','v2user@example.test',0,1)");
        jdbc.update("INSERT INTO users(id,username,password,email,role,status) "
                + "VALUES (2,'v2admin','unused','v2admin@example.test',1,1)");
        jdbc.update("INSERT INTO categories(id,name,status,attribute_schema,attribute_schema_version) "
                + "VALUES (1,'Electronics',1,?,1)", schemaJson(1));
        seedProduct(2, "Smartphone X", "2999.00", 30,
                "{\"product_type\":\"smartphone\",\"brand\":\"Nova\",\"charging_port\":\"usb_c\"}");
        seedProduct(1, "Wireless Headphones", "799.00", 49,
                "{\"product_type\":\"headphones\",\"brand\":\"SoundWave\",\"wireless\":true}");
        seedProduct(103, "USB-C Charger", "89.00", 100,
                "{\"product_type\":\"charger\",\"brand\":\"Volt\",\"connector_type\":\"usb_c\"}");
        seedProduct(104, "Lightning Charger", "99.00", 100,
                "{\"product_type\":\"charger\",\"brand\":\"Volt\",\"connector_type\":\"lightning\"}");
    }

    @Test
    void planRecomputesAmountsAndKeepsVersionsImmutable() {
        String conversationId = newConversation();
        TaskDtos.TaskView task = tasks.create(1L, conversationId, createTaskRequest("4000.00", threeItems()),
                activeRun.runId(), activeRun.runOwner());
        assertThat(task.status()).isEqualTo(SelectionTaskStatus.READY_TO_PLAN);
        assertThat(task.version()).isZero();
        String taskId = task.id();

        PlanDtos.CreateRequest firstRequest = planRequest(
                List.of(item(2, PHONE, 1), item(1, HEADPHONES, 1), item(103, CHARGER, 1)), 0);
        PlanDtos.PlanView first = plans.create(1L, taskId, firstRequest, activeRun.runId(), activeRun.runOwner());
        assertThat(first.totalAmount()).isEqualTo("3887.00");
        assertThat(first.planVersion()).isEqualTo(1);
        assertThat(first.taskVersion()).isEqualTo(1L);
        assertThat(first.isCurrent()).isTrue();
        assertThat(first.items()).hasSize(3);
        assertThat(first.items()).anySatisfy(view -> {
            assertThat(view.productId()).isEqualTo(2L);
            assertThat(view.unitPrice()).isEqualTo("2999.00");
            assertThat(view.lineAmount()).isEqualTo("2999.00");
        });
        assertThat(first.validation()).containsKey("hardConstraints");
        assertThat(first.validation()).containsKey("compatibilityChecks");
        assertThat(first.validation().toString()).contains("AGENT_REPORTED");

        // 重放同一请求：返回原方案，不新增版本，也不恢复指针。
        PlanDtos.PlanView replay = plans.create(1L, taskId, firstRequest, activeRun.runId(), activeRun.runOwner());
        assertThat(replay.id()).isEqualTo(first.id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_selection_plans WHERE task_id = ?",
                Long.class, taskId)).isEqualTo(1L);

        PlanDtos.PlanView second = plans.create(1L, taskId, planRequest(
                List.of(item(2, PHONE, 1), item(1, HEADPHONES, 1), item(103, CHARGER, 1)), 1), activeRun.runId(), activeRun.runOwner());
        assertThat(second.planVersion()).isEqualTo(2);
        assertThat(second.taskVersion()).isEqualTo(2L);
        assertThat(second.isCurrent()).isTrue();
        assertThat(jdbc.queryForObject("SELECT invalidation_code FROM om_selection_plans WHERE id = ?",
                String.class, first.id())).isEqualTo("SUPERSEDED");

        TaskDtos.Detail detail = tasks.detail(1L, taskId);
        assertThat(detail.plan().id()).isEqualTo(second.id());
        assertThat(detail.task().version()).isEqualTo(2L);
    }

    @Test
    void rejectsOverBudgetAllocationMismatchAndCompatibilityFailure() {
        String conversationId = newConversation();
        String taskId = tasks.create(1L, conversationId, createTaskRequest("3000.00", threeItems()),
                activeRun.runId(), activeRun.runOwner()).id();

        assertThatThrownBy(() -> plans.create(1L, taskId, planRequest(
                List.of(item(2, PHONE, 1), item(1, HEADPHONES, 1), item(103, CHARGER, 1)), 0), activeRun.runId(), activeRun.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("BUDGET_EXCEEDED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_selection_plans WHERE task_id = ?",
                Long.class, taskId)).isZero();

        // 换一个预算足够的会话，单独验证分配与兼容规则
        String roomyConversation = newConversation();
        String roomyTask = tasks.create(1L, roomyConversation,
                createTaskRequest("4000.00", threeItems()), activeRun.runId(), activeRun.runOwner()).id();

        // 分配数量与需求数量不一致
        assertThatThrownBy(() -> plans.create(1L, roomyTask, planRequest(
                List.of(item(2, PHONE, 2), item(1, HEADPHONES, 1), item(103, CHARGER, 1)), 0), activeRun.runId(), activeRun.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getStatus()).isEqualTo(400));

        // 充电器接口不匹配（lightning 对 usb_c）
        assertThatThrownBy(() -> plans.create(1L, roomyTask, planRequest(
                List.of(item(2, PHONE, 1), item(1, HEADPHONES, 1), item(104, CHARGER, 1)), 0), activeRun.runId(), activeRun.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("CONSTRAINT_VIOLATED"));
    }

    @Test
    void taskVersionCasSerializesConcurrentUpdates() throws Exception {
        String conversationId = newConversation();
        String taskId = tasks.create(1L, conversationId, createTaskRequest("4000.00", threeItems()),
                activeRun.runId(), activeRun.runOwner()).id();

        CountDownLatch startLine = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Callable<Object> update = () -> {
                startLine.await(5, TimeUnit.SECONDS);
                try {
                    return tasks.update(1L, taskId,
                            new TaskDtos.UpdateRequest(0L, "4200.00", requirements(threeItems())), activeRun.runId(), activeRun.runOwner());
                } catch (V2ApiException e) {
                    return e;
                }
            };
            Future<Object> left = pool.submit(update);
            Future<Object> right = pool.submit(update);
            startLine.countDown();

            List<Object> results = List.of(left.get(30, TimeUnit.SECONDS), right.get(30, TimeUnit.SECONDS));
            long success = results.stream().filter(TaskDtos.TaskView.class::isInstance).count();
            long conflicts = results.stream()
                    .filter(V2ApiException.class::isInstance)
                    .map(V2ApiException.class::cast)
                    .filter(e -> "TASK_VERSION_CONFLICT".equals(e.getErrorCode())).count();
            assertThat(success).isEqualTo(1L);
            assertThat(conflicts).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT version FROM om_selection_tasks WHERE id = ?",
                    Long.class, taskId)).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void requirementChangeInvalidatesPlanAndCancelClosesTask() {
        String conversationId = newConversation();
        String taskId = tasks.create(1L, conversationId, createTaskRequest("4000.00", threeItems()),
                activeRun.runId(), activeRun.runOwner()).id();
        PlanDtos.PlanView plan = plans.create(1L, taskId, planRequest(
                List.of(item(2, PHONE, 1), item(1, HEADPHONES, 1), item(103, CHARGER, 1)), 0), activeRun.runId(), activeRun.runOwner());

        TaskDtos.TaskView updated = tasks.update(1L, taskId,
                new TaskDtos.UpdateRequest(1L, "5000.00", requirements(threeItems())), activeRun.runId(), activeRun.runOwner());
        assertThat(updated.version()).isEqualTo(2L);
        assertThat(updated.currentPlanId()).isNull();
        assertThat(jdbc.queryForObject("SELECT invalidation_code FROM om_selection_plans WHERE id = ?",
                String.class, plan.id())).isEqualTo("REQUIREMENTS_CHANGED");

        TaskDtos.TaskView cancelled = tasks.cancel(1L, taskId, new TaskDtos.CancelRequest(2L), activeRun.runId(), activeRun.runOwner());
        assertThat(cancelled.status()).isEqualTo(SelectionTaskStatus.CANCELLED);
        assertThatThrownBy(() -> tasks.cancel(1L, taskId, new TaskDtos.CancelRequest(3L), activeRun.runId(), activeRun.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("TASK_CLOSED"));
    }

    @Test
    void archiveCancelsOpenTaskAndBlocksFurtherWrites() {
        String conversationId = newConversation();
        String taskId = tasks.create(1L, conversationId, createTaskRequest("4000.00", threeItems()),
                activeRun.runId(), activeRun.runOwner()).id();
        conversations.archive(1L, conversationId);

        assertThat(jdbc.queryForObject("SELECT status FROM om_selection_tasks WHERE id = ?",
                String.class, taskId)).isEqualTo("CANCELLED");
        assertThatThrownBy(() -> tasks.update(1L, taskId,
                new TaskDtos.UpdateRequest(1L, "4000.00", requirements(threeItems())), activeRun.runId(), activeRun.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("CONVERSATION_ARCHIVED"));
    }

    @Test
    void activeRunRequiresMatchingLeaseForTaskWrites() {
        String conversationId = newConversation();
        var run = activeRun;

        assertThatThrownBy(() -> tasks.create(1L, conversationId,
                createTaskRequest("4000.00", threeItems()), null, null))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("RUN_LEASE_LOST"));

        TaskDtos.TaskView created = tasks.create(1L, conversationId,
                createTaskRequest("4000.00", threeItems()), run.runId(), run.runOwner());
        assertThat(created.status()).isEqualTo(SelectionTaskStatus.READY_TO_PLAN);
    }

    @Test
    void adminUpdatesSchemaAndAttributesWithVersionChecks() {
        // 非管理员被拒绝
        assertThatThrownBy(() -> admin.updateAttributes(1L, 2L,
                new AdminDtos.AttributesUpdateRequest(0L, Map.of("product_type", "smartphone"))))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("ADMIN_REQUIRED"));

        AdminDtos.AttributesView updated = admin.updateAttributes(2L, 2L, new AdminDtos.AttributesUpdateRequest(
                0L, Map.of("product_type", "smartphone", "brand", "Nova",
                        "storage_gb", 256, "charging_port", "usb_c")));
        assertThat(updated.attributesVersion()).isEqualTo(1);

        assertThatThrownBy(() -> admin.updateAttributes(2L, 2L, new AdminDtos.AttributesUpdateRequest(
                0L, Map.of("product_type", "smartphone", "storage_gb", 256))))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("VERSION_CONFLICT"));

        // 未知属性与类型错误被拒绝
        assertThatThrownBy(() -> admin.updateAttributes(2L, 2L, new AdminDtos.AttributesUpdateRequest(
                1L, Map.of("product_type", "smartphone", "unknown_attr", true))))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("ATTRIBUTE_UNKNOWN"));

        // schema 更新递增版本，旧版本再次提交冲突
        CatalogDtos.CategoryView schemaView = admin.updateSchema(2L, 1L,
                new AdminDtos.SchemaUpdateRequest(1L, schemaMap()));
        assertThat(schemaView.schemaVersion()).isEqualTo(2);
        assertThatThrownBy(() -> admin.updateSchema(2L, 1L,
                new AdminDtos.SchemaUpdateRequest(1L, schemaMap())))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("VERSION_CONFLICT"));
    }

    @Test
    void catalogFiltersByProductTypeAndPrice() {
        CatalogDtos.ProductPage chargers = catalog.products(1L, "charger", null, null, null, true, 0, 10);
        assertThat(chargers.products()).hasSize(2);
        assertThat(chargers.products()).extracting(CatalogDtos.ProductCandidate::productId)
                .containsExactly(103L, 104L);
        assertThat(chargers.products().get(0).price()).isEqualTo("89.00");

        CatalogDtos.ProductPage priceRange = catalog.products(1L, null, null,
                new BigDecimal("100.00"), new BigDecimal("1000.00"), null, 0, 10);
        assertThat(priceRange.products()).extracting(CatalogDtos.ProductCandidate::productId)
                .containsExactly(1L);

        CatalogDtos.CategoryList categories = catalog.categories();
        assertThat(categories.items()).hasSize(1);
        assertThat(categories.items().get(0).productTypes()).contains("smartphone", "charger");
    }

    private String newConversation() {
        String id = UUID.randomUUID().toString();
        conversations.create(1L, new ConversationDtos.CreateRequest(id, "选购"));
        activeRun = runs.start(1L, id, new com.ecommerce.dto.v2.RunDtos.StartRequest(UUID.randomUUID().toString(), "选购"));
        return id;
    }

    @Test
    void supersedingPlanClosesPendingConfirmation() {
        String cid = newConversation();
        var run = activeRun;
        var task = tasks.create(1L, cid, createTaskRequest("4000.00", threeItems()), run.runId(), run.runOwner());
        var first = plans.create(1L, task.id(), planRequest(List.of(item(2, PHONE, 1), item(1, HEADPHONES, 1),
                item(103, CHARGER, 1)), 0), run.runId(), run.runOwner());
        String confirmation = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO om_purchase_confirmations(id,token,task_id,user_id,plan_id,bound_task_version,"
                + "status,address_id,address_hash,address_snapshot,payment_method,snapshot_hash,total_amount,expires_at) "
                + "VALUES (?,?,?,1,?,1,'PENDING',1,?,'{}','DEMO',?,3887.00,DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 3 MINUTE))",
                confirmation, "om2_" + UUID.randomUUID(), task.id(), first.id(), "a".repeat(64), "b".repeat(64));
        jdbc.update("UPDATE om_selection_tasks SET active_confirmation_id = ? WHERE id = ?", confirmation, task.id());
        plans.create(1L, task.id(), planRequest(List.of(item(2, PHONE, 1), item(1, HEADPHONES, 1),
                item(103, CHARGER, 1)), 1), run.runId(), run.runOwner());
        assertThat(jdbc.queryForObject("SELECT status FROM om_purchase_confirmations WHERE id = ?",
                String.class, confirmation)).isEqualTo("INVALIDATED");
        assertThat(jdbc.queryForObject("SELECT active_confirmation_id FROM om_selection_tasks WHERE id = ?",
                String.class, task.id())).isNull();
    }

    @Test
    void unavailableStockCannotProduceCurrentPlan() {
        String cid = newConversation();
        var run = activeRun;
        var task = tasks.create(1L, cid, createTaskRequest("4000.00", threeItems()), run.runId(), run.runOwner());
        jdbc.update("UPDATE products SET stock = 0 WHERE id = 1");
        assertThatThrownBy(() -> plans.create(1L, task.id(), planRequest(List.of(item(2, PHONE, 1),
                item(1, HEADPHONES, 1), item(103, CHARGER, 1)), 0), run.runId(), run.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("STOCK_CHANGED"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_selection_plans", Long.class)).isZero();
    }

    @Test
    void planWaitsForCategoryUpdateAndSnapshotsLatestSchema() throws Exception {
        String cid = newConversation();
        var run = activeRun;
        var task = tasks.create(1L, cid, createTaskRequest("4000.00", threeItems()), run.runId(), run.runOwner());
        ExecutorService pool = Executors.newSingleThreadExecutor();
        java.util.concurrent.atomic.AtomicReference<Future<PlanDtos.PlanView>> result = new java.util.concurrent.atomic.AtomicReference<>();
        try {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM categories WHERE id = 1 FOR UPDATE", Long.class);
                result.set(pool.submit(() -> plans.create(1L, task.id(), planRequest(List.of(item(2, PHONE, 1),
                        item(1, HEADPHONES, 1), item(103, CHARGER, 1)), 0), run.runId(), run.runOwner())));
                assertThatThrownBy(() -> result.get().get(1, TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                jdbc.update("UPDATE categories SET attribute_schema_version=2,attribute_schema=? WHERE id=1", schemaJson(2));
            });
            var plan = result.get().get(10, TimeUnit.SECONDS);
            assertThat(jdbc.queryForList("SELECT category_schema_version FROM om_selection_plan_items WHERE plan_id=?",
                    Integer.class, plan.id())).containsOnly(2);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    private TaskDtos.CreateRequest createTaskRequest(String budget, List<Map<String, Object>> items) {
        return new TaskDtos.CreateRequest(UUID.randomUUID().toString(), budget, requirements(items));
    }

    @Test
    void finishedRunBlocksAgentWritesButAllowsReadOnlyReplayAndDirectCancel() {
        String cid = newConversation();
        var run = activeRun;
        var task = tasks.create(1L, cid, createTaskRequest("4000.00", threeItems()), run.runId(), run.runOwner());
        var request = planRequest(List.of(item(2, PHONE, 1), item(1, HEADPHONES, 1), item(103, CHARGER, 1)), 0);
        var plan = plans.create(1L, task.id(), request, run.runId(), run.runOwner());
        runs.finish(1L, cid, run.runId(), run.runId(), run.runOwner(),
                new com.ecommerce.dto.v2.RunDtos.FinishRequest("COMPLETED", "方案已生成", null));
        assertThatThrownBy(() -> tasks.update(1L, task.id(),
                new TaskDtos.UpdateRequest(1L, "5000.00", requirements(threeItems())), run.runId(), run.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException)e).getErrorCode()).isEqualTo("RUN_LEASE_LOST"));
        assertThatThrownBy(() -> plans.create(1L, task.id(), planRequest(request.items(), 1), null, null))
                .isInstanceOf(V2ApiException.class);
        assertThatThrownBy(() -> tasks.cancel(1L, task.id(), new TaskDtos.CancelRequest(1L), run.runId(), run.runOwner()))
                .isInstanceOf(V2ApiException.class);
        assertThat(plans.create(1L, task.id(), request, null, null).id()).isEqualTo(plan.id());
        assertThat(tasks.detail(1L, task.id()).task().version()).isEqualTo(1);
        assertThat(tasks.cancel(1L, task.id(), new TaskDtos.CancelRequest(1L), null, null).status())
                .isEqualTo(SelectionTaskStatus.CANCELLED);
        assertThatThrownBy(() -> tasks.create(1L, cid, createTaskRequest("4000.00", threeItems()), null, null))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void changingLegacyProductCategoryClearsOldAttributesAndIncrementsVersion() {
        jdbc.update("INSERT INTO categories(id,name,status) VALUES (2,'Other',1)");
        legacyProducts.updateProduct(2L, com.ecommerce.dto.ProductDTO.builder().categoryId(2L).build());
        assertThat(jdbc.queryForObject("SELECT attributes FROM products WHERE id=2", String.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT attributes_version FROM products WHERE id=2", Integer.class)).isEqualTo(1);
    }

    @Test
    void nullPlanItemsAndAllocationsReturnInvalidArgument() {
        String cid = newConversation();
        var run = activeRun;
        var task = tasks.create(1L, cid, createTaskRequest("4000.00", threeItems()), run.runId(), run.runOwner());
        var badItems = java.util.Arrays.asList((PlanDtos.ItemRequest) null);
        var badAllocation = List.of(new PlanDtos.ItemRequest(2L,
                java.util.Arrays.asList((PlanDtos.AllocationRequest) null)));
        for (var items : List.of(badItems, badAllocation)) {
            assertThatThrownBy(() -> plans.create(1L, task.id(), planRequest(items, 0), run.runId(), run.runOwner()))
                    .isInstanceOf(V2ApiException.class)
                    .satisfies(e -> assertThat(((V2ApiException)e).getErrorCode()).isEqualTo("INVALID_ARGUMENT"));
        }
    }

    @Test
    void legacyEditDoesNotOverwriteConcurrentAttributeUpdate() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        var result = new java.util.concurrent.atomic.AtomicReference<Future<?>>();
        try {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT id FROM products WHERE id=2 FOR UPDATE", Long.class);
                result.set(pool.submit(() -> legacyProducts.updateProduct(2L,
                        com.ecommerce.dto.ProductDTO.builder().stock(25).build())));
                assertThatThrownBy(() -> result.get().get(1, TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                jdbc.update("UPDATE products SET attributes=JSON_SET(attributes,'$.brand','Updated'), attributes_version=1 WHERE id=2");
            });
            result.get().get(10, TimeUnit.SECONDS);
            assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(attributes,'$.brand')) FROM products WHERE id=2",
                    String.class)).isEqualTo("Updated");
            assertThat(jdbc.queryForObject("SELECT attributes_version FROM products WHERE id=2", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT stock FROM products WHERE id=2", Integer.class)).isEqualTo(25);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void demoBootstrapPreservesManagedSchemasAndAttributes() throws Exception {
        jdbc.update("DELETE FROM products WHERE id >= 100");
        String schemaBefore = jdbc.queryForObject("SELECT attribute_schema FROM categories WHERE id=1", String.class);
        String attributesBefore = jdbc.queryForObject("SELECT attributes FROM products WHERE id=2", String.class);
        assertThat(runDemoSeed()).isZero();
        assertThat(jdbc.queryForObject("SELECT attribute_schema FROM categories WHERE id=1", String.class)).isEqualTo(schemaBefore);
        assertThat(jdbc.queryForObject("SELECT attributes FROM products WHERE id=2", String.class)).isEqualTo(attributesBefore);
    }

    @Test
    void demoBootstrapIdConflictFailsWithoutPartialWrites() throws Exception {
        jdbc.update("DELETE FROM products WHERE id >= 100");
        jdbc.update("INSERT INTO products(id,name,price,stock,sold_count,category_id,status) VALUES (101,'User product',10,5,0,1,1)");
        String before = jdbc.queryForObject("SELECT attribute_schema FROM categories WHERE id=1", String.class);
        assertThat(runDemoSeed()).isNotZero();
        assertThat(jdbc.queryForObject("SELECT attribute_schema FROM categories WHERE id=1", String.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM products WHERE id BETWEEN 102 AND 105", Long.class)).isZero();
    }

    private int runDemoSeed() throws Exception {
        java.nio.file.Path root = java.nio.file.Path.of("").toAbsolutePath();
        var builder = new ProcessBuilder(root.resolve("agent-service/.venv/Scripts/python.exe").toString(),
                root.resolve("scripts/seed-v2-demo-catalog.py").toString(), "--apply");
        builder.environment().put("DB_USERNAME", USER);
        builder.environment().put("DB_PASSWORD", PASSWORD);
        builder.environment().put("MYSQL_DATABASE", DATABASE);
        builder.environment().put("MYSQL_HOST", BASE.substring("jdbc:mysql://".length()).split(":")[0]);
        builder.environment().put("MYSQL_PORT", BASE.substring(BASE.lastIndexOf(':') + 1));
        builder.environment().put("PYTHONUTF8", "1");
        builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        try {
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("演示脚本未在测试预算内完成");
            }
            return process.exitValue();
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }

    private PlanDtos.CreateRequest planRequest(List<PlanDtos.ItemRequest> items, long expectedTaskVersion) {
        return new PlanDtos.CreateRequest(UUID.randomUUID().toString(), expectedTaskVersion, items,
                Map.of("searchComplete", true, "requirements", List.of(
                        Map.of("requirementId", PHONE, "returnedCount", 2, "retainedCount", 2, "truncated", false))));
    }

    private PlanDtos.ItemRequest item(long productId, String requirementId, int quantity) {
        return new PlanDtos.ItemRequest(productId, List.of(
                new PlanDtos.AllocationRequest(UUID.fromString(requirementId), quantity)));
    }

    private List<Map<String, Object>> threeItems() {
        return List.of(
                Map.of("requirementId", PHONE, "categoryId", 1, "productType", "smartphone", "quantity", 1,
                        "constraints", List.of(Map.of("attribute", "brand", "operator", "eq", "value", "Nova")),
                        "preferences", List.of()),
                Map.of("requirementId", HEADPHONES, "categoryId", 1, "productType", "headphones", "quantity", 1,
                        "constraints", List.of(), "preferences", List.of()),
                Map.of("requirementId", CHARGER, "categoryId", 1, "productType", "charger", "quantity", 1,
                        "constraints", List.of(), "preferences", List.of()));
    }

    private Map<String, Object> requirements(List<Map<String, Object>> items) {
        return Map.of("schemaVersion", 1, "items", items,
                "compatibilityRules", List.of(Map.of("type", "CHARGING_CONNECTOR_MATCH",
                        "deviceRequirementId", PHONE, "accessoryRequirementId", CHARGER)),
                "ranking", "PRICE_ASC");
    }

    private Map<String, Object> schemaMap() {
        return Map.of("productTypes", List.of("smartphone", "headphones", "charger"),
                "attributes", Map.of(
                        "product_type", Map.of("type", "enum",
                                "values", List.of("smartphone", "headphones", "charger")),
                        "brand", Map.of("type", "bounded_string", "maxLength", 40),
                        "wireless", Map.of("type", "boolean"),
                        "storage_gb", Map.of("type", "integer", "min", 32, "max", 4096),
                        "charging_port", Map.of("type", "enum", "values", List.of("usb_c", "lightning")),
                        "connector_type", Map.of("type", "enum", "values", List.of("usb_c", "lightning"),
                                "productTypes", List.of("charger"))));
    }

    private String schemaJson(int version) {
        Map<String, Object> schema = new java.util.LinkedHashMap<>(schemaMap());
        schema.put("schemaVersion", version);
        try {
            return new ObjectMapper().writeValueAsString(schema);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void seedProduct(long id, String name, String price, int stock, String attributes) {
        jdbc.update("INSERT INTO products(id,name,price,stock,sold_count,category_id,status,attributes,"
                + "attributes_version) VALUES (?,?,?,?,0,1,1,?,0)", id, name, new BigDecimal(price), stock,
                attributes);
    }
}
