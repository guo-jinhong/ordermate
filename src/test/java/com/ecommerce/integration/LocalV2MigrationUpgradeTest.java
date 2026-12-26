package com.ecommerce.integration;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/**
 * J01 的 V3/V4 部分：在已有 V2 数据的库里增量迁移，旧数据保留、V1/V2 校验和不变。
 * 只在 ORDERMATE_MYSQL_CHECK=1 时启用，每个用例使用独立临时库并在结束后删除。
 */
@EnabledIfEnvironmentVariable(named = "ORDERMATE_MYSQL_CHECK", matches = "1")
class LocalV2MigrationUpgradeTest {

    private static final String BASE = System.getenv("ORDERMATE_MYSQL_JDBC_BASE");
    private static final String USER = System.getenv("ORDERMATE_MYSQL_USER");
    private static final String PASSWORD = System.getenv("ORDERMATE_MYSQL_PASSWORD");

    private String database;
    private String url;

    @BeforeEach
    void createDatabase() throws Exception {
        database = "ordermate_check_" + UUID.randomUUID().toString().replace("-", "");
        if (!database.matches("ordermate_check_[a-f0-9]{32}")) {
            fail("Invalid isolated test database name");
        }
        url = BASE + "/" + database + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
        try (Connection connection = adminConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "`");
        }
    }

    @AfterEach
    void dropDatabase() throws Exception {
        if (database == null || !database.matches("ordermate_check_[a-f0-9]{32}")) {
            return;
        }
        try (Connection connection = adminConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
        }
    }

    @Test
    void migratesExistingV2DatabaseToLatestWithoutTouchingLegacyData() throws Exception {
        migrateTo("2");
        seedLegacyV2Data();
        Map<String, Integer> checksumsBefore = checksums();

        migrateTo(null);
        Map<String, Integer> checksumsAfter = checksums();

        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            assertThat(scalar(statement, "SELECT price FROM products WHERE id = 2")).isEqualTo("2999.00");
            assertThat(scalar(statement, "SELECT stock FROM products WHERE id = 2")).isEqualTo("30");
            assertThat(scalar(statement, "SELECT attributes_version FROM products WHERE id = 2")).isEqualTo("0");
            assertThat(scalar(statement, "SELECT IF(attributes IS NULL, 'NULL', 'SET') FROM products WHERE id = 2"))
                    .isEqualTo("NULL");
            assertThat(scalar(statement, "SELECT attribute_schema_version FROM categories WHERE id = 1"))
                    .isEqualTo("0");
            assertThat(scalar(statement, "SELECT IF(attribute_schema IS NULL, 'NULL', 'SET') FROM categories WHERE id = 1"))
                    .isEqualTo("NULL");
            assertThat(scalar(statement, "SELECT order_no FROM orders WHERE id = 1")).isEqualTo("LEGACY-1");
            assertThat(scalar(statement, "SELECT IF(idempotency_key IS NULL, 'NULL', 'SET') FROM orders WHERE id = 1"))
                    .isEqualTo("NULL");
            assertThat(scalar(statement, "SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema = DATABASE() AND table_name IN ('om_conversations','om_messages')"))
                    .isEqualTo("2");
            // V5：任务、方案、方案项与确认快照四张表就位
            assertThat(scalar(statement, "SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema = DATABASE() AND table_name IN "
                    + "('om_selection_tasks','om_selection_plans','om_selection_plan_items','om_purchase_confirmations')"))
                    .isEqualTo("4");
            assertThat(scalar(statement, "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 0"))
                    .isEqualTo("0");
        }

        assertThat(checksumsAfter).containsEntry("1", checksumsBefore.get("1"))
                .containsEntry("2", checksumsBefore.get("2"))
                .containsKeys("3", "4", "5");
    }

    @Test
    void migratesLegacySelectionDataToMultiOptionSchemaWithoutRevivingConfirmations() throws Exception {
        migrateTo("5");
        seedLegacyV5SelectionData();
        Map<String, Integer> checksumsBefore = checksums();

        migrateTo(null);
        Map<String, Integer> checksumsAfter = checksums();

        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            // 旧任务一律 LEGACY，旧 CAS 版本原样保留
            assertThat(scalar(statement, "SELECT recommendation_mode FROM om_selection_tasks "
                    + "WHERE id = '11111111-1111-4111-8111-111111111111'")).isEqualTo("LEGACY");
            assertThat(scalar(statement, "SELECT version FROM om_selection_tasks "
                    + "WHERE id = '11111111-1111-4111-8111-111111111111'")).isEqualTo("3");
            assertThat(scalar(statement, "SELECT requirements_version FROM om_selection_tasks "
                    + "WHERE id = '11111111-1111-4111-8111-111111111111'")).isEqualTo("1");
            // selection_version 取原 task.version，旧有效确认因此仍可按新绑定核验
            assertThat(scalar(statement, "SELECT selection_version FROM om_selection_tasks "
                    + "WHERE id = '11111111-1111-4111-8111-111111111111'")).isEqualTo("3");
            // 合法旧 current_plan_id 建兼容组与槽位 1，选择指针同时有值
            assertThat(scalar(statement, "SELECT COUNT(*) FROM om_option_groups WHERE task_id = "
                    + "'11111111-1111-4111-8111-111111111111'")).isEqualTo("1");
            assertThat(scalar(statement, "SELECT slot_no FROM om_plan_options WHERE current_plan_id = 'p1'"))
                    .isEqualTo("1");
            assertThat(scalar(statement, "SELECT IF(selected_option_id IS NOT NULL AND option_group_id IS NOT NULL,"
                    + "'YES','NO') FROM om_selection_tasks WHERE id = '11111111-1111-4111-8111-111111111111'"))
                    .isEqualTo("YES");
            // 方案绑定需求版本与槽位版本，旧金额与业务快照不变
            assertThat(scalar(statement, "SELECT requirements_version FROM om_selection_plans WHERE id = 'p1'"))
                    .isEqualTo("1");
            assertThat(scalar(statement, "SELECT option_revision FROM om_selection_plans WHERE id = 'p1'"))
                    .isEqualTo("1");
            // 其余历史方案不绑定槽位
            assertThat(scalar(statement, "SELECT IF(option_id IS NULL,'NULL','SET') FROM om_selection_plans "
                    + "WHERE id = 'p2'")).isEqualTo("NULL");
            assertThat(scalar(statement, "SELECT total_amount FROM om_selection_plans WHERE id = 'p1'"))
                    .isEqualTo("100.00");
            assertThat(scalar(statement, "SELECT validation_snapshot->>'$.schemaVersion' FROM om_selection_plans "
                    + "WHERE id = 'p1'")).isEqualTo("1");
            // 原失效方案保持 INVALIDATED，原失效确认不复活
            assertThat(scalar(statement, "SELECT status FROM om_plan_options WHERE current_plan_id = 'p3'"))
                    .isEqualTo("INVALIDATED");
            assertThat(scalar(statement, "SELECT status FROM om_purchase_confirmations WHERE id = 'k2'"))
                    .isEqualTo("INVALIDATED");
            assertThat(scalar(statement, "SELECT status FROM om_purchase_confirmations WHERE id = 'k1'"))
                    .isEqualTo("PENDING");
            assertThat(scalar(statement, "SELECT bound_requirements_version FROM om_purchase_confirmations "
                    + "WHERE id = 'k1'")).isEqualTo("1");
            assertThat(scalar(statement, "SELECT bound_selection_version FROM om_purchase_confirmations "
                    + "WHERE id = 'k1'")).isEqualTo("3");
            assertThat(scalar(statement, "SELECT option_revision FROM om_purchase_confirmations WHERE id = 'k1'"))
                    .isEqualTo("1");
            // 不回算旧订单、意图键与库存
            assertThat(scalar(statement, "SELECT order_no FROM orders WHERE id = 1")).isEqualTo("LEGACY-1");
            assertThat(scalar(statement, "SELECT purchase_intent_key FROM om_selection_tasks WHERE id = "
                    + "'11111111-1111-4111-8111-111111111111'")).isEqualTo("ik1");
            assertThat(scalar(statement, "SELECT stock FROM products WHERE id = 1")).isEqualTo("10");
            assertThat(scalar(statement, "SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema = DATABASE() AND table_name IN "
                    + "('om_option_groups','om_plan_options','om_task_mutations')")).isEqualTo("3");
        }
        assertThat(checksumsAfter).containsEntry("1", checksumsBefore.get("1"))
                .containsEntry("2", checksumsBefore.get("2"))
                .containsEntry("3", checksumsBefore.get("3"))
                .containsEntry("4", checksumsBefore.get("4"))
                .containsEntry("5", checksumsBefore.get("5"))
                .containsKey("6");
    }

    @Test
    void abortsV6WhenTaskPointsToDanglingOrCrossTaskPlan() throws Exception {
        migrateTo("5");
        seedLegacyV5SelectionData();
        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE om_selection_tasks SET current_plan_id = 'missing-plan' "
                    + "WHERE id = '11111111-1111-4111-8111-111111111111'");
        }
        assertThatThrownBy(() -> migrateTo(null)).isInstanceOf(Exception.class);
        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            assertThat(scalar(statement, "SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema = DATABASE() AND table_name = 'om_option_groups'")).isEqualTo("0");
            // 自检先于 DDL，失败时库仍停在 V5；MySQL 非事务 DDL 下 Flyway 把失败记为 success=0 留痕，
            // 需要人工 repair 后再重跑，这是「失败并报告」的预期行为。
            assertThat(scalar(statement, "SELECT COUNT(*) FROM flyway_schema_history "
                    + "WHERE success = 0 AND version = '6'")).isEqualTo("1");
            assertThat(scalar(statement, "SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history "
                    + "WHERE success = 1")).isEqualTo("5");
        }
    }

    private void seedLegacyV5SelectionData() throws Exception {
        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO users(id,username,password,email) "
                    + "VALUES (901,'probe','unused','probe@example.test')");
            statement.executeUpdate("INSERT INTO categories(id,name,status) VALUES (1,'Electronics',1)");
            statement.executeUpdate("INSERT INTO products(id,name,price,stock,sold_count,category_id,status) "
                    + "VALUES (1,'Earphone A',100.00,10,0,1,1)");
            statement.executeUpdate("INSERT INTO orders(id,order_no,user_id,total_amount,discount_amount,"
                    + "final_amount,status,payment_status) VALUES (1,'LEGACY-1',901,80.00,0,80.00,0,0)");
            statement.executeUpdate("INSERT INTO om_conversations(id,user_id,status) "
                    + "VALUES ('c1',901,'ACTIVE'),('c2',901,'ACTIVE')");
            statement.executeUpdate("INSERT INTO om_selection_tasks (id, conversation_id, user_id, "
                    + "create_request_id, create_request_hash, version, next_plan_version, status, budget, "
                    + "requirements, requirements_hash, current_plan_id, active_confirmation_id, "
                    + "purchase_intent_key, order_id) VALUES "
                    + "('11111111-1111-4111-8111-111111111111','c1',901,"
                    + "'11111111-1111-4111-8111-aaaaaaaaaaaa',REPEAT('a',64),3,2,'PLAN_READY',500.00,"
                    + "JSON_OBJECT('schemaVersion',1,'items',JSON_ARRAY(),'rules',JSON_ARRAY(),"
                    + "'ranking','PRICE_ASC'),REPEAT('b',64),'p1','k1','ik1',NULL),"
                    + "('22222222-2222-4222-8222-222222222222','c2',901,"
                    + "'22222222-2222-4222-8222-bbbbbbbbbbbb',REPEAT('c',64),1,2,'PLAN_READY',300.00,"
                    + "JSON_OBJECT('schemaVersion',1,'items',JSON_ARRAY(),'rules',JSON_ARRAY(),"
                    + "'ranking','PRICE_ASC'),REPEAT('d',64),'p3','k2','ik2',NULL)");
            statement.executeUpdate("INSERT INTO om_selection_plans (id, task_id, plan_version, "
                    + "based_on_task_version, create_request_id, create_request_hash, requirements_hash, "
                    + "total_amount, validation_snapshot, invalidated_at, invalidation_code) VALUES "
                    + "('p1','11111111-1111-4111-8111-111111111111',1,0,"
                    + "'33333333-3333-4333-8333-333333333333',REPEAT('e',64),REPEAT('b',64),100.00,"
                    + "JSON_OBJECT('schemaVersion',1),NULL,NULL),"
                    + "('p2','11111111-1111-4111-8111-111111111111',2,2,"
                    + "'44444444-4444-4444-8444-444444444444',REPEAT('f',64),REPEAT('b',64),120.00,"
                    + "JSON_OBJECT('schemaVersion',1),NOW(6),'SUPERSEDED'),"
                    + "('p3','22222222-2222-4222-8222-222222222222',1,0,"
                    + "'55555555-5555-4555-8555-555555555555',REPEAT('g',64),REPEAT('d',64),80.00,"
                    + "JSON_OBJECT('schemaVersion',1),NOW(6),'REQUIREMENTS_CHANGED')");
            statement.executeUpdate("INSERT INTO om_purchase_confirmations (id, token, task_id, user_id, "
                    + "plan_id, bound_task_version, status, address_id, address_hash, address_snapshot, "
                    + "payment_method, snapshot_hash, total_amount, expires_at) VALUES "
                    + "('k1','om2_PENDING','11111111-1111-4111-8111-111111111111',901,'p1',3,'PENDING',1,"
                    + "REPEAT('h',64),JSON_OBJECT('name','A'),'DEMO',REPEAT('i',64),100.00,"
                    + "NOW(6) + INTERVAL 10 MINUTE),"
                    + "('k2','om2_INVALIDATED','22222222-2222-4222-8222-222222222222',901,'p3',1,"
                    + "'INVALIDATED',1,REPEAT('j',64),JSON_OBJECT('name','A'),'DEMO',REPEAT('k',64),80.00,"
                    + "NOW(6) + INTERVAL 10 MINUTE)");
        }
    }

    @Test
    void rejectsConversationRowWithUnknownStatusOnLatestSchema() throws Exception {        migrateTo(null);
        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO users(id,username,password,email) "
                    + "VALUES (900,'checkuser','unused','checkuser@example.test')");
            String id = UUID.randomUUID().toString();
            assertThatThrownBy(() -> statement.executeUpdate("INSERT INTO om_conversations(id,user_id,status) "
                    + "VALUES ('" + id + "', 900, 'BROKEN')"))
                    .isInstanceOf(SQLException.class);
        }
    }

    private Connection adminConnection() throws Exception {
        return DriverManager.getConnection(BASE + "/?useSSL=false&allowPublicKeyRetrieval=true", USER, PASSWORD);
    }

    private void migrateTo(String version) {
        var configuration = Flyway.configure()
                .dataSource(url, USER, PASSWORD)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0");
        if (version != null) {
            configuration = configuration.target(MigrationVersion.fromVersion(version));
        }
        configuration.load().migrate();
    }

    private void seedLegacyV2Data() throws Exception {
        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO users(id,username,password,email) "
                    + "VALUES (1,'legacy','unused','legacy@example.test')");
            statement.executeUpdate("INSERT INTO categories(id,name,status) VALUES (1,'Electronics',1)");
            statement.executeUpdate("INSERT INTO products(id,name,price,stock,sold_count,category_id,status) "
                    + "VALUES (2,'Smartphone X',2999.00,30,0,1,1)");
            statement.executeUpdate("INSERT INTO orders(id,order_no,user_id,total_amount,discount_amount,"
                    + "final_amount,status,payment_status) VALUES (1,'LEGACY-1',1,2999.00,0,2999.00,0,0)");
        }
    }

    private Map<String, Integer> checksums() throws Exception {
        Map<String, Integer> result = new HashMap<>();
        try (Connection connection = DriverManager.getConnection(url, USER, PASSWORD);
             Statement statement = connection.createStatement();
             var rows = statement.executeQuery(
                     "SELECT version, checksum FROM flyway_schema_history WHERE version IS NOT NULL")) {
            while (rows.next()) {
                result.put(rows.getString(1), rows.getInt(2));
            }
        }
        return result;
    }

    private String scalar(Statement statement, String sql) throws Exception {
        try (var rows = statement.executeQuery(sql)) {
            return rows.next() ? rows.getString(1) : null;
        }
    }
}
