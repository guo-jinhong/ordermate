package com.ecommerce.integration;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.dto.v2.ConversationDtos;
import com.ecommerce.dto.v2.MessageDtos;
import com.ecommerce.dto.v2.RunDtos;
import com.ecommerce.dto.v2.SummaryDtos;
import com.ecommerce.entity.ConversationStatus;
import com.ecommerce.entity.MessageGenerationState;
import com.ecommerce.entity.MessageRole;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.service.v2.AgentConversationService;
import com.ecommerce.service.v2.AgentRunService;
import com.ecommerce.service.v2.AgentTaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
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
 * v2 会话与消息在真实 MySQL 上的行为验证：V3/V4 迁移、序号分配、租期并发、摘要 CAS、
 * 归档以及非 UTC JVM 下的时间往返。仅在 ORDERMATE_MYSQL_CHECK=1 时启用。
 */
@EnabledIfEnvironmentVariable(named = "ORDERMATE_MYSQL_CHECK", matches = "1")
@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "logging.level.root=WARN",
        "logging.level.com.ecommerce=WARN"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({com.ecommerce.service.v2.LegacyOptionBindingService.class, AgentConversationService.class, AgentRunService.class, AgentTaskService.class,
        LocalV2ConversationFlowTest.TestBeans.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LocalV2ConversationFlowTest {

    static final String DATABASE = System.getenv().getOrDefault("ORDERMATE_MYSQL_TEST_SCHEMA",
            "ordermate_check_" + UUID.randomUUID().toString().replace("-", ""));
    static final String BASE = System.getenv("ORDERMATE_MYSQL_JDBC_BASE");
    static final String USER = System.getenv("ORDERMATE_MYSQL_USER");
    static final String PASSWORD = System.getenv("ORDERMATE_MYSQL_PASSWORD");
    static boolean created;

    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    AgentConversationService conversations;
    @Autowired
    AgentRunService runs;
    @Autowired
    AgentProperties properties;
    @Autowired
    com.ecommerce.repository.ProductRepository products;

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
        jdbc.update("DELETE FROM om_messages");
        jdbc.update("DELETE FROM om_conversations");
        jdbc.update("DELETE FROM order_items");
        jdbc.update("DELETE FROM orders");
        jdbc.update("DELETE FROM shopping_carts");
        jdbc.update("DELETE FROM addresses");
        jdbc.update("DELETE FROM products");
        jdbc.update("DELETE FROM users");
        jdbc.update("INSERT INTO users(id,username,password,email) VALUES (1,'v2user','unused','v2user@example.test')");
    }

    @Test
    void migrationCreatesV2TablesAndColumns() {
        Integer tables = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables "
                + "WHERE table_schema = DATABASE() AND table_name IN ('om_conversations','om_messages')", Integer.class);
        Integer productColumn = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                + "WHERE table_schema = DATABASE() AND table_name = 'products' AND column_name = 'attributes_version'",
                Integer.class);
        assertThat(tables).isEqualTo(2);
        assertThat(productColumn).isEqualTo(1);
    }

    @Test
    void fullRunLifecyclePersistsMessagesAndReplaysIdempotently() {
        String conversationId = UUID.randomUUID().toString();
        ConversationDtos.ConversationView created = conversations.create(1L,
                new ConversationDtos.CreateRequest(conversationId, "多品类选购"));
        assertThat(created.status()).isEqualTo(ConversationStatus.ACTIVE);
        assertThat(created.title()).isEqualTo("多品类选购");

        String requestId = UUID.randomUUID().toString();
        RunDtos.StartResponse first = runs.start(1L, conversationId,
                new RunDtos.StartRequest(requestId, "帮我配 4000 以内的手机和耳机"));
        assertThat(first.created()).isTrue();
        assertThat(first.messageIds()).hasSize(2);
        assertThat(first.leaseExpiresAt()).isNotNull();

        // 同请求重放：不新增消息，也不返回新的持有者。
        RunDtos.StartResponse replay = runs.start(1L, conversationId,
                new RunDtos.StartRequest(requestId, "帮我配 4000 以内的手机和耳机"));
        assertThat(replay.created()).isFalse();
        assertThat(replay.runId()).isEqualTo(first.runId());
        assertThat(replay.runOwner()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_messages WHERE conversation_id = ?",
                Long.class, conversationId)).isEqualTo(2L);

        MessageDtos.MessageView finished = runs.finish(1L, conversationId, first.runId(), first.runId(),
                first.runOwner(), new RunDtos.FinishRequest("COMPLETED", "推荐两个候选",
                        java.util.Map.of("schemaVersion", 1,
                                "cards", java.util.List.of(java.util.Map.of("type", "product")))));
        assertThat(finished.generationState()).isEqualTo(MessageGenerationState.COMPLETED);
        assertThat(finished.seq()).isEqualTo(2L);
        assertThat(finished.cardPayload()).containsEntry("schemaVersion", 1);

        // 第二轮的摘要只能覆盖第一轮已闭合的消息。
        RunDtos.StartResponse second = runs.start(1L, conversationId,
                new RunDtos.StartRequest(UUID.randomUUID().toString(), "换成便宜一点的"));
        SummaryDtos.View summary = runs.updateSummary(1L, conversationId, second.runId(), second.runOwner(),
                new SummaryDtos.UpdateRequest(0L, 2L, "用户先要手机加耳机，预算 4000。"));
        assertThat(summary.summaryVersion()).isEqualTo(1L);
        assertThat(summary.throughSeq()).isEqualTo(2L);

        MessageDtos.MessagePage page = conversations.messages(1L, conversationId, null, 50);
        assertThat(page.items()).extracting(MessageDtos.MessageView::seq).containsExactly(1L, 2L, 3L, 4L);
        assertThat(page.items()).extracting(MessageDtos.MessageView::role)
                .containsExactly(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER, MessageRole.ASSISTANT);
        assertThat(page.nextBeforeSeq()).isNull();
        // JSON 列往返：助手消息的卡片快照从数据库读回后结构不变。
        assertThat(page.items().get(1).cardPayload()).containsEntry("schemaVersion", 1);

        ConversationDtos.ConversationDetailView detail = conversations.detail(1L, conversationId);
        assertThat(detail.lastSeq()).isEqualTo(4L);
        assertThat(detail.summaryVersion()).isEqualTo(1L);
        assertThat(detail.summary()).isEqualTo("用户先要手机加耳机，预算 4000。");
    }

    @Test
    void concurrentRunStartOnlyCreatesOnce() throws Exception {
        String conversationId = UUID.randomUUID().toString();
        conversations.create(1L, new ConversationDtos.CreateRequest(conversationId, null));

        CountDownLatch startLine = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Object> task = () -> {
                startLine.await(5, TimeUnit.SECONDS);
                try {
                    return runs.start(1L, conversationId,
                            new RunDtos.StartRequest(UUID.randomUUID().toString(), "并发生成"));
                } catch (V2ApiException e) {
                    return e;
                }
            };
            Future<Object> left = pool.submit(task);
            Future<Object> right = pool.submit(task);
            startLine.countDown();

            List<Object> results = List.of(left.get(30, TimeUnit.SECONDS), right.get(30, TimeUnit.SECONDS));
            long createdCount = results.stream()
                    .filter(RunDtos.StartResponse.class::isInstance)
                    .map(RunDtos.StartResponse.class::cast)
                    .filter(RunDtos.StartResponse::created).count();
            long busyCount = results.stream()
                    .filter(V2ApiException.class::isInstance)
                    .map(V2ApiException.class::cast)
                    .filter(e -> "RUN_BUSY".equals(e.getErrorCode())).count();
            assertThat(createdCount).isEqualTo(1L);
            assertThat(busyCount).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_messages WHERE conversation_id = ?",
                    Long.class, conversationId)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT seq) FROM om_messages WHERE conversation_id = ?",
                    Long.class, conversationId)).isEqualTo(2L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiredLeaseHasSingleSuccessorAndRejectsOldOwnerWrites() throws Exception {
        String cid = UUID.randomUUID().toString();
        conversations.create(1L, new ConversationDtos.CreateRequest(cid, null));
        RunDtos.StartResponse old;
        properties.setRunLeaseSeconds(1);
        try {
            old = runs.start(1L, cid, new RunDtos.StartRequest(UUID.randomUUID().toString(), "第一轮"));
        } finally {
            properties.setRunLeaseSeconds(90);
        }
        // 等实际短租期届满，数据库时间和事务逻辑均不替换为 mock。
        long remaining = java.time.Duration.between(Instant.now(), old.leaseExpiresAt()).toMillis();
        Thread.sleep(Math.max(0, remaining) + 100);
        assertThatThrownBy(() -> runs.finish(1L, cid, old.runId(), old.runId(), old.runOwner(),
                new RunDtos.FinishRequest("COMPLETED", "过期回写", null)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("RUN_LEASE_LOST"));

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Object> takeOver = () -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    return runs.start(1L, cid, new RunDtos.StartRequest(UUID.randomUUID().toString(), "接管"));
                } catch (V2ApiException e) {
                    return e;
                }
            };
            Future<Object> left = pool.submit(takeOver);
            Future<Object> right = pool.submit(takeOver);
            start.countDown();
            List<Object> results = List.of(left.get(30, TimeUnit.SECONDS), right.get(30, TimeUnit.SECONDS));
            List<RunDtos.StartResponse> winners = results.stream().filter(RunDtos.StartResponse.class::isInstance)
                    .map(RunDtos.StartResponse.class::cast).toList();
            assertThat(winners).hasSize(1);
            assertThat(results.stream().filter(V2ApiException.class::isInstance)
                    .map(V2ApiException.class::cast).map(V2ApiException::getErrorCode).toList())
                    .containsExactly("RUN_BUSY");
            var winner = winners.get(0);
            assertThat(jdbc.queryForObject("SELECT generation_state FROM om_messages WHERE id = ?",
                    String.class, old.runId())).isEqualTo("INTERRUPTED");
            assertThatThrownBy(() -> runs.updateSummary(1L, cid, old.runId(), old.runOwner(),
                    new SummaryDtos.UpdateRequest(0L, 1L, "旧持有者摘要")))
                    .isInstanceOf(V2ApiException.class)
                    .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("RUN_LEASE_LOST"));
            assertThatThrownBy(() -> runs.finish(1L, cid, old.runId(), old.runId(), old.runOwner(),
                    new RunDtos.FinishRequest("COMPLETED", "迟到回写", null)))
                    .isInstanceOf(V2ApiException.class);
            assertThat(jdbc.queryForObject("SELECT active_run_id FROM om_conversations WHERE id = ?",
                    String.class, cid)).isEqualTo(winner.runId());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_messages WHERE conversation_id = ?",
                    Long.class, cid)).isEqualTo(4L);
            assertThat(runs.finish(1L, cid, winner.runId(), winner.runId(), winner.runOwner(),
                    new RunDtos.FinishRequest("COMPLETED", "接管成功", null)).generationState())
                    .isEqualTo(MessageGenerationState.COMPLETED);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void archiveInterruptsPendingRunAndBlocksFurtherWrites() {
        String conversationId = UUID.randomUUID().toString();
        conversations.create(1L, new ConversationDtos.CreateRequest(conversationId, null));
        RunDtos.StartResponse run = runs.start(1L, conversationId,
                new RunDtos.StartRequest(UUID.randomUUID().toString(), "请求"));

        ConversationDtos.ConversationView archived = conversations.archive(1L, conversationId);
        assertThat(archived.status()).isEqualTo(ConversationStatus.ARCHIVED);
        assertThat(jdbc.queryForObject("SELECT generation_state FROM om_messages WHERE id = ?",
                String.class, run.runId())).isEqualTo("INTERRUPTED");
        assertThat(jdbc.queryForObject("SELECT active_run_id FROM om_conversations WHERE id = ?",
                String.class, conversationId)).isNull();

        assertThatThrownBy(() -> runs.start(1L, conversationId,
                new RunDtos.StartRequest(UUID.randomUUID().toString(), "归档后继续")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("CONVERSATION_ARCHIVED"));
    }

    @Test
    void timestampsAreStoredAsUtcRegardlessOfJvmZone() {
        int offsetSeconds = java.time.ZoneId.systemDefault().getRules().getOffset(Instant.now()).getTotalSeconds();
        assertThat(offsetSeconds).as("仅在非 UTC 的 JVM 时区下验证才有意义").isNotZero();

        String conversationId = UUID.randomUUID().toString();
        ConversationDtos.ConversationView created = conversations.create(1L,
                new ConversationDtos.CreateRequest(conversationId, null));

        String stored = jdbc.queryForObject(
                "SELECT DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s.%f') FROM om_conversations WHERE id = ?",
                String.class, conversationId);
        String expected = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS")
                .withZone(ZoneOffset.UTC).format(created.createdAt());
        assertThat(stored).isEqualTo(expected);

        // 读取往返：JPA 读回的时间与写入相同，且不受 JVM 默认时区影响。
        ConversationDtos.ConversationDetailView detail = conversations.detail(1L, conversationId);
        assertThat(detail.createdAt()).isEqualTo(created.createdAt());
    }

    /** B 批会依赖商品属性 JSON 的读写；本批先确认映射在真实库可用。 */
    @Test
    void productAttributesJsonRoundTrips() {
        jdbc.update("INSERT INTO categories(id,name,status) VALUES (1,'Electronics',1)");
        jdbc.update("INSERT INTO products(id,name,price,stock,sold_count,category_id,status) "
                + "VALUES (10,'Wireless Headphones',799.00,49,0,1,1)");

        com.ecommerce.entity.Product product = products.findById(10L).orElseThrow();
        product.setAttributes(java.util.Map.of("product_type", "headphones", "wireless", true));
        product.setAttributesVersion(1);
        products.saveAndFlush(product);

        String raw = jdbc.queryForObject("SELECT attributes FROM products WHERE id = 10", String.class);
        assertThat(raw).contains("headphones").contains("wireless");

        com.ecommerce.entity.Product reloaded = products.findById(10L).orElseThrow();
        assertThat(reloaded.getAttributes()).containsEntry("product_type", "headphones");
        assertThat(reloaded.getAttributesVersion()).isEqualTo(1);
    }
}
