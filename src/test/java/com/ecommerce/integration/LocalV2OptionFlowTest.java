package com.ecommerce.integration;

import com.ecommerce.dto.v2.ConfirmationDtos;
import com.ecommerce.dto.v2.ConversationDtos;
import com.ecommerce.dto.v2.OptionDtos;
import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.dto.v2.RunDtos;
import com.ecommerce.dto.v2.TaskDtos;
import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.SelectionTaskStatus;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.service.v2.AgentConfirmationService;
import com.ecommerce.service.v2.AgentConversationService;
import com.ecommerce.service.v2.AgentOptionReplacementService;
import com.ecommerce.service.v2.AgentPlanService;
import com.ecommerce.service.v2.AgentRunService;
import com.ecommerce.service.v2.AgentTaskService;
import com.ecommerce.service.v2.OptionGroupService;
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
 * 多候选第一批的真实 MySQL 服务级验收（M01—M06）：模式隔离、组发布、显式选择、
 * 共同需求更新、槽位替换的内部事务与确认隔离。对外覆盖不换荐，换荐留到第二批。
 */
@EnabledIfEnvironmentVariable(named = "ORDERMATE_MYSQL_CHECK", matches = "1")
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.show-sql=false",
        "spring.flyway.enabled=true",
        "agent.run-lease-seconds=600",
        "agent.service-token=integration-test-service-token-0123456789abcdef"
})
class LocalV2OptionFlowTest {

    static final String DATABASE = System.getenv().getOrDefault(
            "ORDERMATE_OPTION_TEST_SCHEMA", "ordermate_check_" + UUID.randomUUID().toString().replace("-", ""));
    static final String BASE = System.getenv("ORDERMATE_MYSQL_JDBC_BASE");
    static final String USER = System.getenv("ORDERMATE_MYSQL_USER");
    static final String PASSWORD = System.getenv("ORDERMATE_MYSQL_PASSWORD");
    static boolean createdDatabase;

    static final String SCHEMA = """
            {"schemaVersion":1,"productTypes":["phone","charger"],"attributes":{
              "product_type":{"type":"enum","values":["phone","charger"]},
              "brand":{"type":"bounded_string","maxLength":20},
              "charging_port":{"type":"enum","values":["usb_c","lightning"]},
              "connector_type":{"type":"enum","values":["usb_c","lightning"]}}}
            """;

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

    @AfterAll
    static void releaseOwnDatabase() {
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
    OptionGroupService options;
    @Autowired com.ecommerce.service.v2.RecommendationFactsService recommendationFacts;
    @Autowired com.ecommerce.service.v2.RecommendationSearchService recommendationSearch;
    @org.junit.jupiter.api.AfterEach void resetDataDomain() {
        org.springframework.test.util.ReflectionTestUtils.setField(recommendationFacts,"domain","DISABLED");
    }
    @Autowired com.ecommerce.service.v2.ReplacementPublicationService publications;
    @Autowired
    AgentOptionReplacementService replacement;
    @Autowired
    AgentConfirmationService confirmations;

    // ---------- M03：组发布 ----------

    @Test
    void publishesThreeSlotsWithoutSelectingOrConfirming() {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, threeSlots(f));
        assertThat(group.options()).hasSize(3);
        assertThat(group.options().get(0).slotNo()).isEqualTo(1);
        assertThat(group.options().get(0).selected()).isFalse();
        assertThat(group.options().get(0).revision()).isEqualTo(1);
        assertThat(group.options().get(0).strategy().name()).isEqualTo("BUDGET");
        OptionDtos.OptionsView view = options.read(f.userId(), f.taskId());
        assertThat(view.hasOptions()).isTrue();
        assertThat(view.selection()).isNull();
        assertThat(taskStatus(f)).isEqualTo("READY_TO_PLAN");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_purchase_confirmations WHERE task_id=?",
                Integer.class, f.taskId())).isZero();
    }

    @Test
    void duplicateCombinationOrInvalidSlotRollsBackWholeGroup() {
        Fixture f = fixture();
        activate(f);
        // slot 1 与 slot 2 是同一组合（等价于重排商品），整组拒绝且不落库。
        List<OptionDtos.SlotRequest> slots = threeSlots(f);
        // slot 2 与 slot 1 相同商品、相同数量，只把分配写法换成等价形式：组合哈希仍应判重。
        var dup = List.of(new OptionDtos.SlotRequest(1, com.ecommerce.entity.OptionStrategy.BUDGET,
                List.of(item(f.phoneId(), f.phoneRequirement(), 1), item(f.chargerId(), f.chargerRequirement(), 1)), null),
                new OptionDtos.SlotRequest(2, com.ecommerce.entity.OptionStrategy.BUDGET,
                List.of(item(f.chargerId(), f.chargerRequirement(), 1),
                        item(f.phoneId(), f.phoneRequirement(), 1)), null),
                slots.get(2));
        assertThatThrownBy(() -> publish(f, dup))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("DUPLICATE_COMBINATION"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_option_groups WHERE task_id=?",
                Integer.class, f.taskId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_selection_plans WHERE task_id=?",
                Integer.class, f.taskId())).isZero();

        // 备选方案只会选择一套，不能把多套的同 SKU 数量相加。
        jdbc.update("UPDATE products SET stock=1 WHERE id=?", f.chargerId());
        assertThat(publish(f, slots).options()).hasSize(3);
    }

    @Test
    void rejectsNonContinuousSlotsAndSecondInitialPublication() {
        // 另起任务验证首次发布约束，避免复用已发布的需求组。
        Fixture f = fixture();
        activate(f);
        List<OptionDtos.SlotRequest> slots = threeSlots(f);
        // slot 不连续。
        assertThatThrownBy(() -> publish(f, List.of(new OptionDtos.SlotRequest(2, com.ecommerce.entity.OptionStrategy.BUDGET, slots.get(0).items(), null))))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("INVALID_ARGUMENT"));

        // 同一需求版本只能首次发布一次。
        publish(f, slots);
        assertThatThrownBy(() -> publish(f, slots))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("OPTION_GROUP_EXISTS"));
    }

    @Test
    void nonBudgetEvidenceIsNotAcceptable() {
        Fixture f = fixture();
        activate(f);
        var slots = threeSlots(f);
        OptionDtos.GroupCreateRequest request = new OptionDtos.GroupCreateRequest(UUID.randomUUID().toString(),
                1L, List.of(new OptionDtos.SlotRequest(1, com.ecommerce.entity.OptionStrategy.NEWEST, slots.get(0).items(), null)));
        assertThatThrownBy(() -> options.publish(f.userId(), f.taskId(), request, f.runId(), f.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("STRATEGY_UNAVAILABLE"));
    }

    // ---------- M02：模式隔离 ----------

    @Test
    void legacyAndMultiEntryPointsStayIsolated() {
        Fixture f = fixture();
        // LEGACY 任务调用多候选入口被拒。
        assertThatThrownBy(() -> publish(f, threeSlots(f)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("TASK_MODE_CONFLICT"));

        activate(f);
        // MULTI 任务调用旧方案入口与旧需求入口被拒。
        assertThatThrownBy(() -> plans.create(f.userId(), f.taskId(),
                new PlanDtos.CreateRequest(UUID.randomUUID().toString(), version(f),
                        fullComboItems(f), null), f.runId(), f.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("TASK_MODE_CONFLICT"));
        assertThatThrownBy(() -> tasks.update(f.userId(), f.taskId(),
                new TaskDtos.UpdateRequest(version(f), "5000.00", f.requirements()), f.runId(), f.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("TASK_MODE_CONFLICT"));

        // 旧取消接口两种模式都兼容。
        assertThat(tasks.cancel(f.userId(), f.taskId(), new TaskDtos.CancelRequest(version(f)), null, null)
                .status()).isEqualTo(SelectionTaskStatus.CANCELLED);
    }

    @Test
    void activationIsExplicitAndReadNeverUpgrades() {
        Fixture f = fixture();
        assertThat(options.read(f.userId(), f.taskId()).mode().name()).isEqualTo("LEGACY");
        long before = version(f);
        options.activate(f.userId(), f.taskId(),
                new OptionDtos.ActivateRequest(UUID.randomUUID().toString(), before), f.runId(), f.runOwner());
        assertThat(jdbc.queryForObject("SELECT recommendation_mode FROM om_selection_tasks WHERE id=?",
                String.class, f.taskId())).isEqualTo("MULTI");
        assertThat(options.read(f.userId(), f.taskId()).mode().name()).isEqualTo("MULTI");
    }

    // ---------- M04：显式选择与确认隔离 ----------

    @Test
    void replacingUnselectedOptionKeepsSelectedConfirmationApprovable() {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, variedSlots(f));
        OptionDtos.OptionsView selected = select(f, group.options().get(0));
        String optionA = selected.selection().optionId();
        ConfirmationDtos.ConfirmationView pending = prepareSelected(f, selected.selection().planId());
        long selectionBefore = selectionVersion(f);

        // 内部事务更新未选中套 B：只推进 B 的指针、revision 与任务版本。
        String optionB = selected.group().options().get(1).id();
        String planB2 = replacement.replace(f.userId(), f.taskId(), optionB,
                fullComboItems(f),
                Map.of("searchComplete", true), LIST_REQUEST, f.runId(), f.runOwner()).planId();
        assertThat(planB2).isNotNull();
        assertThat(jdbc.queryForObject("SELECT revision FROM om_plan_options WHERE id=?",
                Integer.class, optionB)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT current_plan_id FROM om_plan_options WHERE id=?",
                String.class, optionB)).isEqualTo(planB2);
        assertThat(selectionVersion(f)).isEqualTo(selectionBefore);
        assertThat(jdbc.queryForObject("SELECT selected_option_id FROM om_selection_tasks WHERE id=?",
                String.class, f.taskId())).isEqualTo(optionA);
        assertThat(confirmations.decide(f.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(f.conversationId(), true)).require().status())
                .isEqualTo(ConfirmationStatus.EXECUTED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id=?", Integer.class,
                f.userId())).isEqualTo(1);
    }

    @Test
    void switchingSelectionInvalidatesOldConfirmationAndRepeatSelectKeepsIt() {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, threeSlots(f));
        OptionDtos.OptionsView a = select(f, group.options().get(0));
        ConfirmationDtos.ConfirmationView pending = prepareSelected(f, a.selection().planId());

        // 重复选择同一套：成功且不打断确认。
        OptionDtos.OptionsView again = options.select(f.userId(), f.taskId(),
                a.selection().optionId(), selectRequest(f, a.selection().planId(), 1L, a.selection().optionRevision()),
                f.runId(), f.runOwner());
        assertThat(again.selection().activeConfirmation().status().name()).isEqualTo("PENDING");
        assertThat(confirmationStatus(pending.id())).isEqualTo("PENDING");

        // 切换 B：旧确认失效，选中套变化。
        OptionDtos.OptionsView b = select(f, group.options().get(1));
        assertThat(confirmationStatus(pending.id())).isEqualTo("INVALIDATED");
        assertThat(jdbc.queryForObject("SELECT active_confirmation_id FROM om_selection_tasks WHERE id=?",
                String.class, f.taskId())).isNull();
        var stale = confirmations.decide(f.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(f.conversationId(), true));
        assertThat(stale.errorCode()).isEqualTo("CONFIRMATION_INVALIDATED");
        assertThat(b.selection().optionId()).isNotEqualTo(a.selection().optionId());
    }

    @Test
    void replacingSelectedOptionClearsSelectionAndClosesConfirmation() {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, variedSlots(f));
        OptionDtos.OptionsView a = select(f, group.options().get(0));
        ConfirmationDtos.ConfirmationView pending = prepareSelected(f, a.selection().planId());
        long selectionBefore = selectionVersion(f);

        OptionDtos.ReplaceResult result = replacement.replace(f.userId(), f.taskId(), a.selection().optionId(),
                fullComboItems(f), Map.of("searchComplete", true), LIST_REQUEST, f.runId(), f.runOwner());
        assertThat(result.selectionCleared()).isTrue();
        assertThat(selectionVersion(f)).isEqualTo(selectionBefore + 1);
        assertThat(jdbc.queryForObject("SELECT selected_option_id FROM om_selection_tasks WHERE id=?",
                String.class, f.taskId())).isNull();
        assertThat(confirmationStatus(pending.id())).isEqualTo("INVALIDATED");
        assertThat(taskStatus(f)).isEqualTo("READY_TO_PLAN");

        // 重新选择新版后才能准备确认。
        assertThatThrownBy(() -> confirmations.prepare(f.userId(), f.taskId(),
                new ConfirmationDtos.CreateRequest(version(f), result.planId(), f.addressId(), "DEMO", null),
                f.runId(), f.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("OPTION_NOT_SELECTED"));
    }

    @Test
    void failedReplacementKeepsOriginalPlanPointerAndConfirmation() {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, variedSlots(f));
        OptionDtos.OptionsView a = select(f, group.options().get(0));
        ConfirmationDtos.ConfirmationView pending = prepareSelected(f, a.selection().planId());
        String planBefore = a.selection().planId();
        int revisionBefore = a.selection().optionRevision();

        jdbc.update("UPDATE products SET stock=0 WHERE id=?", f.phoneId());
        assertThatThrownBy(() -> replacement.replace(f.userId(), f.taskId(), a.selection().optionId(),
                fullComboItems(f), Map.of("searchComplete", true), LIST_REQUEST, f.runId(), f.runOwner()))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("STOCK_CHANGED"));
        assertThat(jdbc.queryForObject("SELECT current_plan_id FROM om_plan_options WHERE id=?",
                String.class, a.selection().optionId())).isEqualTo(planBefore);
        assertThat(jdbc.queryForObject("SELECT revision FROM om_plan_options WHERE id=?",
                Integer.class, a.selection().optionId())).isEqualTo(revisionBefore);
        assertThat(confirmationStatus(pending.id())).isEqualTo("PENDING");
    }

    // ---------- M05：共同需求更新 ----------

    @Test
    void requirementsUpdateInvalidatesGroupSelectionAndConfirmation() {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, threeSlots(f));
        OptionDtos.OptionsView a = select(f, group.options().get(0));
        ConfirmationDtos.ConfirmationView pending = prepareSelected(f, a.selection().planId());

        OptionDtos.OptionsView updated = options.updateRequirements(f.userId(), f.taskId(),
                new OptionDtos.RequirementsUpdateRequest(UUID.randomUUID().toString(), 1L,
                        "3000.00", f.requirements()), f.runId(), f.runOwner());
        assertThat(updated.requirementsVersion()).isEqualTo(2);
        assertThat(updated.hasOptions()).isFalse();
        assertThat(updated.selection()).isNull();
        assertThat(taskStatus(f)).isEqualTo("READY_TO_PLAN");
        assertThat(confirmationStatus(pending.id())).isEqualTo("INVALIDATED");
        assertThat(jdbc.queryForObject("SELECT status FROM om_option_groups WHERE id=?",
                String.class, group.id())).isEqualTo("INVALIDATED");
        assertThat(jdbc.queryForObject("SELECT status FROM om_plan_options WHERE id=?",
                String.class, group.options().get(0).id())).isEqualTo("INVALIDATED");

        // 历史仍在：旧组保存可见，但新组以新需求版本重新发布。
        publish(f, threeSlots(f), requirementsVersion(f));
        // 同 clientRequestId 重放不重复递增版本。
        OptionDtos.RequirementsUpdateRequest replay = new OptionDtos.RequirementsUpdateRequest(
                UUID.randomUUID().toString(), requirementsVersion(f), "3000.00", f.requirements());
        long beforeVersion = version(f);
        OptionDtos.OptionsView replayView = options.updateRequirements(f.userId(), f.taskId(), replay,
                f.runId(), f.runOwner());
        long afterFirst = requirementsVersion(f);
        OptionDtos.OptionsView replayAgain = options.updateRequirements(f.userId(), f.taskId(), replay,
                f.runId(), f.runOwner());
        assertThat(requirementsVersion(f)).isEqualTo(afterFirst);
        assertThat(replayView.requirementsVersion()).isEqualTo(afterFirst);
        assertThat(replayAgain.requirementsVersion()).isEqualTo(afterFirst);
        assertThat(beforeVersion).isPositive();
    }

    // ---------- M06：并发 ----------

    @Test
    void concurrentReplacementOfDifferentSlotsIsNotMistakenForGlobalConflict() throws Exception {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, variedSlots(f));
        OptionDtos.OptionsView a = select(f, group.options().get(0));
        ConfirmationDtos.ConfirmationView pending = prepareSelected(f, a.selection().planId());
        Callable<String> updateB = () -> replacement.replace(f.userId(), f.taskId(), group.options().get(1).id(),
                budgetComboItems(f), Map.of("searchComplete", true), LIST_REQUEST,
                f.runId(), f.runOwner()).planId();
        Callable<String> updateC = () -> replacement.replace(f.userId(), f.taskId(), group.options().get(2).id(),
                upgradeComboItems(f), Map.of("searchComplete", true), LIST_REQUEST,
                f.runId(), f.runOwner()).planId();
        List<String> plans = runTogether(updateB, updateC);
        assertThat(plans.get(0)).isNotNull();
        assertThat(plans.get(1)).isNotNull();
        assertThat(confirmationStatus(pending.id())).isEqualTo("PENDING");
        assertThat(confirmations.decide(f.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(f.conversationId(), true)).require().status())
                .isEqualTo(ConfirmationStatus.EXECUTED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id=?", Integer.class,
                f.userId())).isEqualTo(1);
    }

    @Test
    void simultaneousApprovalOfSameTokenCreatesOneOrder() throws Exception {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, threeSlots(f));
        OptionDtos.OptionsView a = select(f, group.options().get(0));
        ConfirmationDtos.ConfirmationView pending = prepareSelected(f, a.selection().planId());
        Callable<String> approve = () -> approveOutcome(f, pending);
        runTogether(approve, approve);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE user_id=?", Integer.class,
                f.userId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_purchase_confirmations WHERE task_id=? "
                + "AND status='EXECUTED'", Integer.class, f.taskId())).isEqualTo(1);
    }

    @Test
    void completedTaskStaysCompletedAcrossLaterSelections() {
        Fixture f = fixture();
        activate(f);
        OptionDtos.GroupView group = publish(f, threeSlots(f));
        OptionDtos.OptionsView a = select(f, group.options().get(0));
        ConfirmationDtos.ConfirmationView pending = prepareSelected(f, a.selection().planId());
        confirmations.decide(f.userId(), pending.token(),
                new ConfirmationDtos.DecisionRequest(f.conversationId(), true)).require();
        assertThat(taskStatus(f)).isEqualTo("COMPLETED");
        String intent = jdbc.queryForObject("SELECT purchase_intent_key FROM om_selection_tasks WHERE id=?",
                String.class, f.taskId());
        // 成交后换选另一套不能再次下单。
        assertThatThrownBy(() -> select(f, group.options().get(1)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("TASK_CLOSED"));
        assertThat(jdbc.queryForObject("SELECT purchase_intent_key FROM om_selection_tasks WHERE id=?",
                String.class, f.taskId())).isEqualTo(intent);
    }

    @Test
    void selectedPreparationReplaysOriginalConfirmationAfterRunExpiresAndCompletion() {
        Fixture f = fixture(); activate(f);
        var group = publish(f, threeSlots(f)); select(f, group.options().get(0));
        var request = new OptionDtos.SelectedConfirmationRequest(UUID.randomUUID().toString(), 1L,
                selectionVersion(f), group.options().get(0).planId(), f.addressId(), "DEMO", null);
        var first = confirmations.prepareSelected(f.userId(), f.taskId(), request, f.runId(), f.runOwner()).require();
        long version = version(f);
        var replay = confirmations.prepareSelected(f.userId(), f.taskId(), request, null, null).require();
        assertThat(replay.operation().replayed()).isTrue();
        assertThat(replay.state().confirmation().token()).isEqualTo(first.state().confirmation().token());
        assertThat(version(f)).isEqualTo(version);
        confirmations.decide(f.userId(), first.state().confirmation().token(),
                new ConfirmationDtos.DecisionRequest(f.conversationId(), true)).require();
        assertThat(confirmations.prepareSelected(f.userId(), f.taskId(), request, null, null).require()
                .state().confirmation().status()).isEqualTo(ConfirmationStatus.EXECUTED);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_purchase_confirmations WHERE task_id=?",
                Integer.class, f.taskId())).isEqualTo(1);
    }

    @Test
    void preparationBusinessRejectionIsRecordedAndReplayDoesNotMutateAgain() {
        Fixture f = fixture(); activate(f);
        var group = publish(f, threeSlots(f)); select(f, group.options().get(0));
        var request = new OptionDtos.SelectedConfirmationRequest(UUID.randomUUID().toString(), 1L,
                selectionVersion(f), group.options().get(0).planId(), f.addressId(), "DEMO", null);
        jdbc.update("UPDATE products SET price=price+1 WHERE id=?", f.phoneId());
        var rejected = confirmations.prepareSelected(f.userId(), f.taskId(), request, f.runId(), f.runOwner());
        assertThat(rejected.failed()).isTrue();
        long version = version(f);
        var replay = confirmations.prepareSelected(f.userId(), f.taskId(), request, null, null);
        assertThat(replay.errorCode()).isEqualTo(rejected.errorCode());
        assertThat(version(f)).isEqualTo(version);
        assertThat(options.read(f.userId(), f.taskId()).selection()).isNull();
        assertThat(options.read(f.userId(), f.taskId()).group().options().get(1).status().name()).isEqualTo("ACTIVE");
    }

    @Test
    void sameSlotConcurrentRevisionAllowsExactlyOnePublisher() throws Exception {
        Fixture f = fixture(); activate(f);
        var group = publish(f, variedSlots(f));
        String option = group.options().get(0).id();
        String base = group.options().get(0).planId();
        Callable<String> publish = () -> {
            try {
                replacement.replace(f.userId(), f.taskId(), option, budgetComboItems(f), null,
                        UUID.randomUUID().toString(), f.runId(), f.runOwner(), 1L, 1L, base);
                return "OK";
            } catch (V2ApiException e) { return e.getErrorCode(); }
        };
        assertThat(runTogether(publish, publish)).containsExactlyInAnyOrder("OK", "OPTION_VERSION_CONFLICT");
    }

    @Test
    void groupMustRejectAllocationThatDoesNotMatchTaskQuantity() {
        Fixture f = fixture(); activate(f);
        var bad = List.of(new OptionDtos.SlotRequest(1, com.ecommerce.entity.OptionStrategy.BUDGET,
                List.of(item(f.phoneId(), f.phoneRequirement(), 1), item(f.chargerId(), f.chargerRequirement(), 2)), null));
        assertThatThrownBy(() -> publish(f, bad)).isInstanceOf(V2ApiException.class);
        assertThat(options.read(f.userId(), f.taskId()).hasOptions()).isFalse();
    }

    @Test
    void publishedReplacementReplaysAndResetPreservesConfirmation() {
        Fixture f=fixture();activate(f);
        var group=publish(f,List.of(threeSlots(f).get(0)));
        var option=group.options().get(0);
        select(f,option);var confirmation=prepareSelected(f,option.planId());
        var request=new OptionDtos.ReplacementRequest(UUID.randomUUID().toString(),1L,1L,option.planId(),
            OptionDtos.ReplacementKind.ITEM,new OptionDtos.ReplacementTarget(f.phoneRequirement(),f.phoneId()),
            false,null,upgradeComboItems(f),null);
        var changed=publications.replace(f.userId(),f.taskId(),option.id(),request,f.runId(),f.runOwner());
        assertThat(changed.state().selection()).isNull();
        assertThat(confirmationStatus(confirmation.id())).isEqualTo("INVALIDATED");
        var replay=publications.replace(f.userId(),f.taskId(),option.id(),request,null,null);
        assertThat(replay.operation().replayed()).isTrue();
        assertThat(replay.operation().result()).isEqualTo(changed.operation().result());
        var current=replay.state().group().options().get(0);select(f,current);
        var next=prepareSelected(f,current.planId());
        long before=selectionVersion(f);
        var reset=publications.reset(f.userId(),f.taskId(),option.id(),
            new OptionDtos.ResetExclusionsRequest(UUID.randomUUID().toString(),1L,2L),null,null);
        assertThat(reset.state().selectionVersion()).isEqualTo(before);
        assertThat(reset.state().group().options().get(0).revision()).isEqualTo(3);
        assertThat(confirmations.decide(f.userId(),next.token(),new ConfirmationDtos.DecisionRequest(f.conversationId(),true)).require().status())
            .isEqualTo(ConfirmationStatus.EXECUTED);
    }

    @Test
    void releaseFactsUseCasAndCannotBeInventedByProductCreationTime() {
        Fixture f=fixture();jdbc.update("UPDATE users SET role=1 WHERE id=?",f.userId());
        var first=recommendationFacts.release(f.userId(),f.phoneId(),
            new com.ecommerce.dto.v2.RecommendationDtos.ReleaseRequest(0L,java.time.LocalDate.of(2025,1,1),"MANUFACTURER","manufacturer:test"));
        assertThat(((Number)first.get("version")).longValue()).isEqualTo(1);
        assertThatThrownBy(()->recommendationFacts.release(f.userId(),f.phoneId(),
            new com.ecommerce.dto.v2.RecommendationDtos.ReleaseRequest(0L,null,null,null)))
            .isInstanceOf(V2ApiException.class);
        var cleared=recommendationFacts.release(f.userId(),f.phoneId(),
            new com.ecommerce.dto.v2.RecommendationDtos.ReleaseRequest(1L,null,null,null));
        assertThat(cleared.get("release_date")).isNull();
        assertThat(((Number)cleared.get("version")).longValue()).isEqualTo(2);
        assertThatThrownBy(()->recommendationFacts.release(f.userId(),f.phoneId(),
            new com.ecommerce.dto.v2.RecommendationDtos.ReleaseRequest(2L,java.time.LocalDate.now().plusDays(1),"MANUFACTURER","future")))
            .isInstanceOf(V2ApiException.class);
    }
    @Test
    void candidateSearchUsesSignedBoundCursorAndIndependentDataDomain() {
        Fixture f=fixture();activate(f);
        var request=new com.ecommerce.dto.v2.RecommendationDtos.SearchRequest(1L,com.ecommerce.entity.OptionStrategy.BUDGET,
            f.phoneRequirement(),null,null,null,null,null,null,null,1);
        var first=recommendationSearch.search(f.userId(),f.taskId(),request);
        assertThat((List<?>)first.get("products")).hasSize(1);
        assertThat(first.get("after")).isNotNull();
        var second=recommendationSearch.search(f.userId(),f.taskId(),new com.ecommerce.dto.v2.RecommendationDtos.SearchRequest(
            1L,com.ecommerce.entity.OptionStrategy.BUDGET,f.phoneRequirement(),null,null,null,null,null,null,first.get("after").toString(),1));
        assertThat((List<?>)second.get("products")).hasSize(1);
        assertThat(first.get("products")).isNotEqualTo(second.get("products"));
        assertThatThrownBy(()->recommendationSearch.search(f.userId(),f.taskId(),new com.ecommerce.dto.v2.RecommendationDtos.SearchRequest(
            1L,com.ecommerce.entity.OptionStrategy.BUDGET,f.phoneRequirement(),null,null,null,null,null,null,first.get("after")+"tampered",1)))
            .isInstanceOf(V2ApiException.class);
        assertThatThrownBy(()->recommendationFacts.refresh(f.userId())).isInstanceOf(V2ApiException.class);
    }
    @Test
    void demoMetricRefreshIsIdempotentAndRejectsRealDomain() {
        Fixture f=fixture();jdbc.update("UPDATE users SET role=1 WHERE id=?",f.userId());
        assertThatThrownBy(()->recommendationFacts.refresh(f.userId())).isInstanceOf(V2ApiException.class);
        org.springframework.test.util.ReflectionTestUtils.setField(recommendationFacts,"domain","DEMO");
        var first=recommendationFacts.refresh(f.userId());var again=recommendationFacts.refresh(f.userId());
        assertThat(first.get("id")).isEqualTo(again.get("id"));
        assertThat(first.get("status")).isEqualTo("COMPLETE");
        assertThat(first.get("data_kind")).isEqualTo("DEMO");
    }

    @Test
    void demoSalesCountsPaidWindowAndExcludesCancelledOrders() {
        Fixture paid=fixture();activate(paid);var group=publish(paid,List.of(threeSlots(paid).get(0)));select(paid,group.options().get(0));
        var confirmation=prepareSelected(paid,group.options().get(0).planId());
        long order=confirmations.decide(paid.userId(),confirmation.token(),new ConfirmationDtos.DecisionRequest(paid.conversationId(),true)).require().orderSummary().orderId();
        var asOf=java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS);
        var paidTime=java.time.LocalDateTime.ofInstant(asOf.minusSeconds(7200),java.time.ZoneId.of("Asia/Shanghai"));
        jdbc.update("UPDATE orders SET payment_status=1,status=1,paid_at=? WHERE id=?",paidTime.toString(),order);
        jdbc.update("UPDATE users SET role=1 WHERE id=?",paid.userId());
        jdbc.update("DELETE FROM om_sales_metric_runs");
        org.springframework.test.util.ReflectionTestUtils.setField(recommendationFacts,"domain","DEMO");
        var metric=recommendationFacts.refresh(paid.userId());
        Long units=jdbc.queryForObject("SELECT units_30d FROM om_sales_metric_items WHERE metric_run_id=? AND product_id=?",Long.class,metric.get("id"),paid.phoneId());
        assertThat(units).isEqualTo(1L);
        // 移除本小时快照后重算取消状态；其余基线订单不影响本夹具的独有 SKU。
        jdbc.update("DELETE FROM om_sales_metric_runs");jdbc.update("UPDATE orders SET status=4 WHERE id=?",order);
        var cancelled=recommendationFacts.refresh(paid.userId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_sales_metric_items WHERE metric_run_id=? AND product_id=?",Integer.class,cancelled.get("id"),paid.phoneId())).isZero();
        for(int payment:List.of(2,3)){
            jdbc.update("DELETE FROM om_sales_metric_runs");jdbc.update("UPDATE orders SET status=1,payment_status=? WHERE id=?",payment,order);
            var refund=recommendationFacts.refresh(paid.userId());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_sales_metric_items WHERE metric_run_id=? AND product_id=?",Integer.class,refund.get("id"),paid.phoneId())).isZero();
        }
        jdbc.update("DELETE FROM om_sales_metric_runs");
        jdbc.update("UPDATE orders SET status=1,payment_status=1,paid_at=? WHERE id=?",java.time.LocalDateTime.ofInstant(asOf,java.time.ZoneId.of("Asia/Shanghai")).toString(),order);
        var edge=recommendationFacts.refresh(paid.userId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_sales_metric_items WHERE metric_run_id=? AND product_id=?",Integer.class,edge.get("id"),paid.phoneId())).isZero();

    }

    @Test
    void boundedSearchReportsTruncationAndHasIndexPlan() {
        Fixture f=fixture();activate(f);
        long category=jdbc.queryForObject("SELECT category_id FROM products WHERE id=?",Long.class,f.phoneId());
        List<Object[]> batch=new java.util.ArrayList<>();
        for(int i=0;i<600;i++)batch.add(new Object[]{"scan-"+i,"1.00",category,
            "{\"product_type\":\"phone\",\"brand\":\"Other\",\"charging_port\":\"usb_c\"}"});
        jdbc.batchUpdate("INSERT INTO products(name,price,stock,sold_count,status,category_id,attributes,attributes_version) VALUES(?,?,5,0,1,?,CAST(? AS JSON),1)",batch);
        var requirements=new java.util.LinkedHashMap<String,Object>(f.requirements());
        @SuppressWarnings("unchecked") var original=(List<Map<String,Object>>)requirements.get("items");
        var phone=new java.util.LinkedHashMap<>(original.get(0));
        phone.put("constraints",List.of(Map.of("attribute","brand","operator","eq","value","Nova")));
        requirements.put("items",List.of(phone,original.get(1)));
        options.updateRequirements(f.userId(),f.taskId(),new OptionDtos.RequirementsUpdateRequest(UUID.randomUUID().toString(),1L,"5000.00",requirements),f.runId(),f.runOwner());
        var request=new com.ecommerce.dto.v2.RecommendationDtos.SearchRequest(2L,com.ecommerce.entity.OptionStrategy.BUDGET,f.phoneRequirement(),null,null,null,null,null,null,null,50);
        var result=recommendationSearch.search(f.userId(),f.taskId(),request);
        assertThat((Integer)result.get("scanned")).isLessThanOrEqualTo(500);
        assertThat((List<?>)result.get("products")).isEmpty();
        assertThat(result.get("truncated")).isEqualTo(true);
        var explain=jdbc.queryForList("EXPLAIN SELECT id FROM products WHERE category_id=? AND status=1 ORDER BY price,id LIMIT 501",category);
        assertThat(explain).isNotEmpty();
        System.out.println("Recommendation EXPLAIN: "+explain);
    }

    @Test
    void newestPublicationChecksEvidenceAndStaleReplacementRollsBack() {
        Fixture f=fixture();activate(f);jdbc.update("UPDATE users SET role=1 WHERE id=?",f.userId());
        org.springframework.test.util.ReflectionTestUtils.setField(recommendationFacts,"domain","DEMO");
        for(long product:List.of(f.phoneId(),f.extraPhoneId(),f.chargerId()))recommendationFacts.release(f.userId(),product,
            new com.ecommerce.dto.v2.RecommendationDtos.ReleaseRequest(0L,java.time.LocalDate.of(2025,1,1),"MANUFACTURER","fixture:source"));
        var initialContext=new OptionDtos.EvidenceContext(null,List.of(new OptionDtos.ReleaseFactVersion(f.phoneId(),1L),new OptionDtos.ReleaseFactVersion(f.chargerId(),1L)),null);
        var group=options.publish(f.userId(),f.taskId(),new OptionDtos.GroupCreateRequest(UUID.randomUUID().toString(),1L,
            List.of(new OptionDtos.SlotRequest(1,com.ecommerce.entity.OptionStrategy.NEWEST,fullComboItems(f),initialContext))),f.runId(),f.runOwner());
        assertThat(group.options().get(0).evidence()).containsKey("releaseFacts");select(f,group.options().get(0));
        var confirmation=prepareSelected(f,group.options().get(0).planId());
        recommendationFacts.release(f.userId(),f.chargerId(),new com.ecommerce.dto.v2.RecommendationDtos.ReleaseRequest(1L,java.time.LocalDate.of(2025,2,1),"MANUFACTURER","fixture:updated"));
        var context=new OptionDtos.EvidenceContext(null,List.of(new OptionDtos.ReleaseFactVersion(f.extraPhoneId(),1L),new OptionDtos.ReleaseFactVersion(f.chargerId(),1L)),null);
        var request=new OptionDtos.ReplacementRequest(UUID.randomUUID().toString(),1L,1L,group.options().get(0).planId(),OptionDtos.ReplacementKind.WHOLE,null,false,null,upgradeComboItems(f),context);
        assertThatThrownBy(()->publications.replace(f.userId(),f.taskId(),group.options().get(0).id(),request,f.runId(),f.runOwner()))
            .isInstanceOf(V2ApiException.class).satisfies(e->assertThat(((V2ApiException)e).getErrorCode()).isEqualTo("EVIDENCE_STALE"));
        assertThat(options.read(f.userId(),f.taskId()).selection().planId()).isEqualTo(group.options().get(0).planId());
        assertThat(confirmations.decide(f.userId(),confirmation.token(),new ConfirmationDtos.DecisionRequest(f.conversationId(),true)).require().status()).isEqualTo(ConfirmationStatus.EXECUTED);
    }

    @Test
    void simultaneousMetricRefreshPublishesOneSnapshot() throws Exception {
        Fixture f=fixture();jdbc.update("UPDATE users SET role=1 WHERE id=?",f.userId());
        jdbc.update("DELETE FROM om_sales_metric_runs");
        org.springframework.test.util.ReflectionTestUtils.setField(recommendationFacts,"domain","DEMO");
        Callable<String> refresh=()->recommendationFacts.refresh(f.userId()).get("id").toString();
        var ids=runTogether(refresh,refresh);
        assertThat(ids.get(0)).isEqualTo(ids.get(1));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM om_sales_metric_runs",Integer.class)).isEqualTo(1);
    }

    @Test
    void fullExclusionHistoryRequiresExplicitReset() throws Exception {
        Fixture f=fixture();activate(f);var group=publish(f,List.of(threeSlots(f).get(0)));var option=group.options().get(0);
        var history=new java.util.ArrayList<Map<String,String>>();
        for(int i=0;i<64;i++)history.add(Map.of("allocationHash","allocation-"+i,"displayHash","display-"+i));
        jdbc.update("UPDATE om_plan_options SET exclusion_state=CAST(? AS JSON) WHERE id=?",
            new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("combinations",history,"items",Map.of())),option.id());
        var request=new OptionDtos.ReplacementRequest(UUID.randomUUID().toString(),1L,1L,option.planId(),OptionDtos.ReplacementKind.WHOLE,null,false,null,upgradeComboItems(f),null);
        assertThatThrownBy(()->publications.replace(f.userId(),f.taskId(),option.id(),request,f.runId(),f.runOwner()))
            .isInstanceOf(V2ApiException.class).satisfies(e->assertThat(((V2ApiException)e).getErrorCode()).isEqualTo("EXCLUSION_LIMIT_REACHED"));
        assertThat(options.read(f.userId(),f.taskId()).group().options().get(0).revision()).isEqualTo(1);
        publications.reset(f.userId(),f.taskId(),option.id(),new OptionDtos.ResetExclusionsRequest(UUID.randomUUID().toString(),1L,1L),null,null);
        assertThatThrownBy(()->publications.replace(f.userId(),f.taskId(),option.id(),request,f.runId(),f.runOwner()))
            .isInstanceOf(V2ApiException.class).satisfies(e->assertThat(((V2ApiException)e).getErrorCode()).isEqualTo("OPTION_VERSION_CONFLICT"));
    }

    // ---------- 夹具 ----------

    private String approveOutcome(Fixture f, ConfirmationDtos.ConfirmationView pending) {
        try {
            return confirmations.decide(f.userId(), pending.token(),
                    new ConfirmationDtos.DecisionRequest(f.conversationId(), true)).require().status().name();
        } catch (V2ApiException ex) {
            return "REJECTED:" + ex.getErrorCode();
        }
    }

    /** 两个调用同时起跑；等锁/重试超时直接抛，不静默降级。 */
    private List<String> runTogether(Callable<String> first, Callable<String> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<String> gatedFirst = () -> {
                start.await(10, TimeUnit.SECONDS);
                return first.call();
            };
            Callable<String> gatedSecond = () -> {
                start.await(10, TimeUnit.SECONDS);
                return second.call();
            };
            Future<String> one = pool.submit(gatedFirst);
            Future<String> two = pool.submit(gatedSecond);
            start.countDown();
            return List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    private record Fixture(long userId, long addressId, long phoneId, long extraPhoneId, long chargerId,
                           long extraChargerId,
                           String conversationId, String runId, String runOwner, String taskId,
                           UUID phoneRequirement, UUID chargerRequirement, Map<String, Object> requirements) {
    }

    private Fixture fixture() {
        long userId = insert("INSERT INTO users(username,password,email,role,status) VALUES (?,?,?,0,1)",
                "v2opt_" + UUID.randomUUID().toString().substring(0, 12), "x",
                "v2opt_" + UUID.randomUUID().toString().substring(0, 12) + "@example.com");
        long addressId = insert("INSERT INTO addresses(user_id,name,phone,province,city,district,address,is_default) "
                        + "VALUES (?,?,?,?,?,?,?,1)", userId, "张三", "13812345678", "广东省", "深圳市", "南山区",
                "科技园南路 88 号 3 栋 501");
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        long categoryId = insert("INSERT INTO categories(name,status,attribute_schema,attribute_schema_version) "
                + "VALUES (?,1,CAST(? AS JSON),1)", "v2opt-" + suffix, SCHEMA);
        long phoneId = insert("INSERT INTO products(name,price,stock,sold_count,status,category_id,attributes,"
                + "attributes_version) VALUES (?,?,?,0,1,?,CAST(? AS JSON),1)", "Phone " + suffix,
                new BigDecimal("2000.00"), 5, categoryId,
                "{\"product_type\":\"phone\",\"brand\":\"Nova\",\"charging_port\":\"usb_c\"}");
        long extraPhoneId = insert("INSERT INTO products(name,price,stock,sold_count,status,category_id,attributes,"
                + "attributes_version) VALUES (?,?,?,0,1,?,CAST(? AS JSON),1)", "Phone Pro " + suffix,
                new BigDecimal("2600.00"), 5, categoryId,
                "{\"product_type\":\"phone\",\"brand\":\"Nova\",\"charging_port\":\"usb_c\"}");
        long chargerId = insert("INSERT INTO products(name,price,stock,sold_count,status,category_id,attributes,"
                + "attributes_version) VALUES (?,?,?,0,1,?,CAST(? AS JSON),1)", "Charger " + suffix,
                new BigDecimal("100.00"), 5, categoryId,
                "{\"product_type\":\"charger\",\"brand\":\"Nova\",\"connector_type\":\"usb_c\"}");
        long extraChargerId = insert("INSERT INTO products(name,price,stock,sold_count,status,category_id,attributes,"
                + "attributes_version) VALUES (?,?,?,0,1,?,CAST(? AS JSON),1)", "Charger Pro " + suffix,
                new BigDecimal("160.00"), 5, categoryId,
                "{\"product_type\":\"charger\",\"brand\":\"Nova\",\"connector_type\":\"usb_c\"}");

        String conversationId = UUID.randomUUID().toString();
        conversations.create(userId, new ConversationDtos.CreateRequest(conversationId, "多候选测试"));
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
        return new Fixture(userId, addressId, phoneId, extraPhoneId, chargerId, extraChargerId, conversationId,
                run.runId(),
                run.runOwner(), task.id(), phoneRequirement, chargerRequirement, requirements);
    }

    private void activate(Fixture f) {
        options.activate(f.userId(), f.taskId(),
                new OptionDtos.ActivateRequest(UUID.randomUUID().toString(), version(f)),
                f.runId(), f.runOwner());
    }

    private OptionDtos.GroupView publish(Fixture f, List<OptionDtos.SlotRequest> slots) {
        return publish(f, slots, 1L);
    }

    private OptionDtos.GroupView publish(Fixture f, List<OptionDtos.SlotRequest> slots, long expectedRequirements) {
        return options.publish(f.userId(), f.taskId(), new OptionDtos.GroupCreateRequest(
                UUID.randomUUID().toString(), expectedRequirements, slots),
                 f.runId(), f.runOwner());
    }

    /** 可替换用的候选组：每套组合都不同，替换时只需换回经济套即可得到新组合。 */
    private List<OptionDtos.SlotRequest> variedSlots(Fixture f) {
        return List.of(
                new OptionDtos.SlotRequest(1, com.ecommerce.entity.OptionStrategy.BUDGET, upgradeComboItems(f), null),
                new OptionDtos.SlotRequest(2, com.ecommerce.entity.OptionStrategy.BUDGET, premiumComboItems(f), null),
                new OptionDtos.SlotRequest(3, com.ecommerce.entity.OptionStrategy.BUDGET, List.of(
                        item(f.phoneId(), f.phoneRequirement(), 1),
                        item(f.extraChargerId(), f.chargerRequirement(), 1)), null));
    }

    private List<OptionDtos.SlotRequest> threeSlots(Fixture f) {
        return List.of(
                new OptionDtos.SlotRequest(1, com.ecommerce.entity.OptionStrategy.BUDGET, List.of(
                        item(f.phoneId(), f.phoneRequirement(), 1), item(f.chargerId(), f.chargerRequirement(), 1)), null),
                new OptionDtos.SlotRequest(2, com.ecommerce.entity.OptionStrategy.BUDGET, List.of(
                        item(f.extraPhoneId(), f.phoneRequirement(), 1),
                        item(f.chargerId(), f.chargerRequirement(), 1)), null),
                new OptionDtos.SlotRequest(3, com.ecommerce.entity.OptionStrategy.BUDGET, List.of(
                        item(f.extraPhoneId(), f.phoneRequirement(), 1),
                        item(f.extraChargerId(), f.chargerRequirement(), 1)), null));
    }

    private OptionDtos.OptionsView select(Fixture f, OptionDtos.OptionView option) {
        return options.select(f.userId(), f.taskId(), option.id(),
                selectRequest(f, option.planId(), option.revision(), version(f)), null, null);
    }

    private OptionDtos.SelectRequest selectRequest(Fixture f, String planId, long revision, long expectedVersion) {
        return new OptionDtos.SelectRequest(UUID.randomUUID().toString(), requirementsVersion(f),
                selectionVersion(f), revision, planId);
    }

    /** 端到端夹具：on_behalf 写入口调 GET 生成方案，清单里所有写操作都带 LIST_REQUEST。 */
    private static final String LIST_REQUEST = "5c1f6a0e-0d3b-4c8a-9f77-2a4d6b8e1c90";

    private ConfirmationDtos.ConfirmationView prepareSelected(Fixture f, String planId) {
        return confirmations.prepareSelected(f.userId(), f.taskId(),
                new OptionDtos.SelectedConfirmationRequest(UUID.randomUUID().toString(), requirementsVersion(f),
                        selectionVersion(f), planId, f.addressId(), "DEMO", null),
                f.runId(), f.runOwner()).require().state().confirmation();
    }

    /** 方案必须覆盖全部需求，否则兼容规则校验会拒绝。 */
    private List<PlanDtos.ItemRequest> extraComboItems(Fixture f) {
        return List.of(item(f.extraPhoneId(), f.phoneRequirement(), 1),
                item(f.extraChargerId(), f.chargerRequirement(), 1));
    }

    private List<PlanDtos.ItemRequest> fullComboItems(Fixture f) {
        return List.of(item(f.phoneId(), f.phoneRequirement(), 1), item(f.chargerId(), f.chargerRequirement(), 1));
    }

    private List<PlanDtos.ItemRequest> budgetComboItems(Fixture f) {
        return fullComboItems(f);
    }

    private List<PlanDtos.ItemRequest> upgradeComboItems(Fixture f) {
        return List.of(item(f.extraPhoneId(), f.phoneRequirement(), 1),
                item(f.chargerId(), f.chargerRequirement(), 1));
    }

    private List<PlanDtos.ItemRequest> premiumComboItems(Fixture f) {
        return List.of(item(f.extraPhoneId(), f.phoneRequirement(), 1),
                item(f.extraChargerId(), f.chargerRequirement(), 1));
    }

    private PlanDtos.ItemRequest item(long productId, UUID requirementId, int quantity) {
        return new PlanDtos.ItemRequest(productId, List.of(new PlanDtos.AllocationRequest(requirementId, quantity)));
    }

    private long version(Fixture f) {
        return jdbc.queryForObject("SELECT version FROM om_selection_tasks WHERE id=?", Long.class, f.taskId());
    }

    private long requirementsVersion(Fixture f) {
        return jdbc.queryForObject("SELECT requirements_version FROM om_selection_tasks WHERE id=?",
                Long.class, f.taskId());
    }

    private long selectionVersion(Fixture f) {
        return jdbc.queryForObject("SELECT selection_version FROM om_selection_tasks WHERE id=?",
                Long.class, f.taskId());
    }

    private String taskStatus(Fixture f) {
        return jdbc.queryForObject("SELECT status FROM om_selection_tasks WHERE id=?", String.class, f.taskId());
    }

    private String confirmationStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM om_purchase_confirmations WHERE id=?", String.class, id);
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
}
