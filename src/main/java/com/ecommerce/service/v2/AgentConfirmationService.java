package com.ecommerce.service.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.dto.CreateOrderDTO;
import com.ecommerce.dto.OrderDTO;
import com.ecommerce.dto.OrderItemDTO;
import com.ecommerce.dto.v2.ConfirmationDtos;
import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.dto.v2.OptionDtos;
import com.ecommerce.entity.OmTaskMutation;
import com.ecommerce.repository.OmTaskMutationRepository;
import com.ecommerce.dto.v2.TaskDtos;
import com.ecommerce.entity.Address;
import com.ecommerce.entity.Category;
import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.ConversationStatus;
import com.ecommerce.entity.OmConversation;
import com.ecommerce.entity.OmPurchaseConfirmation;
import com.ecommerce.entity.OmSelectionPlan;
import com.ecommerce.entity.OmSelectionPlanItem;
import com.ecommerce.entity.OmPlanOption;
import com.ecommerce.entity.OmSelectionTask;
import com.ecommerce.entity.Order;
import com.ecommerce.entity.PlanOptionStatus;
import com.ecommerce.entity.OrderItem;
import com.ecommerce.entity.Product;
import com.ecommerce.entity.SelectionTaskStatus;
import com.ecommerce.exception.BusinessException;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.AddressRepository;
import com.ecommerce.repository.CategoryRepository;
import com.ecommerce.repository.OmConversationRepository;
import com.ecommerce.repository.OmPurchaseConfirmationRepository;
import com.ecommerce.repository.OmSelectionPlanItemRepository;
import com.ecommerce.repository.OmSelectionPlanRepository;
import com.ecommerce.repository.OmPlanOptionRepository;
import com.ecommerce.repository.OmSelectionTaskRepository;
import com.ecommerce.repository.OrderItemRepository;
import com.ecommerce.repository.OrderRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 确认准备、批准/放弃与结果核实。
 *
 * 锁顺序统一为用户行 → 会话行 → 任务行 → 确认行 → 地址行 → 分类 ID 升序 → 商品 ID 升序，
 * 与任务、方案、归档入口保持一致，避免交叉等待。
 * 业务拒绝通过 Outcome 在事务内提交状态后映射 HTTP；意外异常整单回滚。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class AgentConfirmationService {

    static final String PAYMENT_METHOD_DEMO = "DEMO";
    private static final int MAX_REMARK_LENGTH = 500;

    private final UserRepository users;
    private final OmConversationRepository conversations;
    private final OmSelectionTaskRepository tasks;
    private final OmSelectionPlanRepository plans;
    private final OmSelectionPlanItemRepository planItems;
    private final OmPurchaseConfirmationRepository confirmations;
    private final OmPlanOptionRepository options;
    private final com.ecommerce.repository.OmOptionGroupRepository groups;
    private final AddressRepository addresses;
    private final CategoryRepository categories;
    private final ProductRepository products;
    private final OrderRepository orders;
    private final OrderItemRepository orderItems;
    private final OrderService orderService;
    private final AgentProperties properties;
    private final OptionGroupService optionGroups;
    private final OmTaskMutationRepository mutations;

    /** 同一购买准备请求只创建一次确认；重放先于租期和终态检查。 */
    public V2Outcome<OptionDtos.OperationResponse<OptionDtos.SelectedState>> prepareSelected(
            Long userId, String taskId, OptionDtos.SelectedConfirmationRequest request,
            String runId, String runOwner) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        String requestId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        String planId = V2Validation.requireUuid(request.planId(), "planId");
        Map<String,Object> content = new LinkedHashMap<>();
        content.put("contract", "multi-v1");
        content.put("operation", "SELECTED_CONFIRMATION");
        content.put("taskId", id);
        content.put("requirementsVersion", request.expectedRequirementsVersion());
        content.put("selectionVersion", request.expectedSelectionVersion());
        content.put("planId", planId);
        content.put("addressId", request.addressId());
        content.put("paymentMethod", requireDemoPayment(request.paymentMethod()));
        content.put("remark", normalizeRemark(request.remark()));
        String hash = SelectionCanonical.multiHash(content);
        V2Users.lockActive(users, userId);
        OmConversation conversation = optionGroups.lockConversation(id, userId);
        OmSelectionTask task = optionGroups.lockTask(id, userId);
        OmTaskMutation receipt = mutations.findByTaskIdAndClientRequestId(id, requestId).orElse(null);
        boolean replayed = receipt != null;
        ConfirmationDtos.ConfirmationView confirmation;
        if (replayed) {
            if (!receipt.getRequestHash().equals(hash)) {
                throw V2ApiException.conflict("REQUEST_ID_CONFLICT", "该请求标识已用于不同内容");
            }
            if (receipt.getErrorCode() != null) {
                return V2Outcome.rejected(receipt.getHttpStatus(), receipt.getErrorCode(), receipt.getErrorMessage());
            }
            OmPurchaseConfirmation original = confirmations.findById(receipt.getResourceId())
                    .orElseThrow(() -> V2ApiException.notFound("确认不存在"));
            confirmation = view(original, conversation.getId(),
                    planItems.findByPlanIdOrderByProductIdAsc(original.getPlanId()));
        } else {
            optionGroups.requireNotArchived(conversation);
            RunLeaseGuard.requireWritable(conversation, runId, runOwner);
            if (task.getRecommendationMode() != com.ecommerce.entity.RecommendationMode.MULTI) {
                throw V2ApiException.conflict("TASK_MODE_CONFLICT", "该接口只适用于 MULTI 推荐模式任务");
            }
            if (task.getStatus().isTerminal()) throw V2ApiException.conflict("TASK_CLOSED", "任务已结束");
            OptionInvariants.requireRequirementsVersion(task, request.expectedRequirementsVersion());
            OptionInvariants.requireSelectionVersion(task, request.expectedSelectionVersion());
            var outcome = prepare(userId, id, new ConfirmationDtos.CreateRequest(task.getVersion(),
                    planId, request.addressId(), request.paymentMethod(), request.remark()), runId, runOwner, true);
            optionGroups.recordMutation(task, "SELECTED_CONFIRMATION", requestId, hash,
                    outcome.failed() ? null : outcome.value().id());
            receipt = mutations.findByTaskIdAndClientRequestId(id, requestId).orElseThrow();
            if (outcome.failed()) {
                receipt.setHttpStatus(outcome.status());
                receipt.setErrorCode(outcome.errorCode());
                receipt.setErrorMessage(outcome.message());
                return V2Outcome.rejected(outcome.status(), outcome.errorCode(), outcome.message());
            }
            confirmation = outcome.value();
        }
        return V2Outcome.ok(new OptionDtos.OperationResponse<>(new OptionDtos.Operation(requestId, replayed,
                new OptionDtos.OperationResult(receipt.getResourceId(), receipt.getAppliedTaskVersion(),
                        receipt.getAppliedRequirementsVersion(), receipt.getAppliedSelectionVersion(), receipt.getResultRefs())),
                new OptionDtos.SelectedState(optionGroups.read(userId, id), confirmation)));
    }

    /**
     * 准备确认：要求有效 run 租期，绑定当前方案与任务版本，
     * 保存权威报价、地址快照与新的稳定 token，同时失效旧 PENDING 确认。
     */
    public V2Outcome<ConfirmationDtos.ConfirmationView> prepare(Long userId, String taskId,
                                                                ConfirmationDtos.CreateRequest request,
                                                                String runId, String runOwner) {
        return prepare(userId, taskId, request, runId, runOwner, true);
    }

    /** 旧确认入口：只保留 LEGACY 原语义，MULTI 任务必须改用 selected-confirmations。 */
    public V2Outcome<ConfirmationDtos.ConfirmationView> prepareLegacy(Long userId, String taskId,
                                                                      ConfirmationDtos.CreateRequest request,
                                                                      String runId, String runOwner) {
        return prepare(userId, taskId, request, runId, runOwner, false);
    }

    private V2Outcome<ConfirmationDtos.ConfirmationView> prepare(Long userId, String taskId,
                                                                ConfirmationDtos.CreateRequest request,
                                                                String runId, String runOwner,
                                                                boolean selectedEntry) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        String planId = V2Validation.requireUuid(request.planId(), "planId");
        String paymentMethod = requireDemoPayment(request.paymentMethod());
        String remark = normalizeRemark(request.remark());

        OmSelectionTaskRepository.ModeProjection mode = tasks.findModeByIdAndUserId(id, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        boolean optionMode = OptionInvariants.isMulti(mode.getRecommendationMode());

        V2Users.lockActive(users, userId);
        String conversationId = tasks.findConversationId(id, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        OmConversation conversation = conversations.findForUpdate(conversationId, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
        if (conversation.getStatus() == ConversationStatus.ARCHIVED) {
            throw V2ApiException.conflict("CONVERSATION_ARCHIVED", "会话已归档，无法继续操作");
        }
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);

        OmSelectionTask task = tasks.findForUpdate(id, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法确认下单");
        }
        if (task.getVersion().longValue() != request.expectedTaskVersion()) {
            throw V2ApiException.conflict("TASK_VERSION_CONFLICT", "任务已被修改，请重新读取后再试");
        }
        if (task.getStatus() == SelectionTaskStatus.NEEDS_INPUT) {
            throw V2ApiException.conflict("TASK_NEEDS_INPUT", "当前任务还没有可确认的方案");
        }
        OmPlanOption option = null;
        // 计划在锁任务前用投影读出，这里必须确认任务行的实际模式，避免投影与加锁读不一致。
        optionMode = OptionInvariants.isMulti(task.getRecommendationMode());
        if (optionMode && !selectedEntry) {
            throw V2ApiException.conflict("TASK_MODE_CONFLICT", "MULTI 任务请使用 selected-confirmations 入口");
        }
        if (optionMode) {
            // MULTI：确认只能基于用户显式选中的套位，未选择不得准备确认。
            if (task.getSelectedOptionId() == null || task.getOptionGroupId() == null) {
                throw V2ApiException.conflict("OPTION_NOT_SELECTED", "请先明确选中一套候选方案");
            }
            groups.findForUpdate(task.getOptionGroupId(), id).orElseThrow();
            option = options.findForUpdate(task.getSelectedOptionId(), id).orElse(null);
            if (option == null || !task.getOptionGroupId().equals(option.getGroupId())) {
                throw V2ApiException.conflict("OPTION_NOT_SELECTED", "选中方案已失效，请重新选择");
            }
            if (option.getStatus() != PlanOptionStatus.ACTIVE || option.getCurrentPlanId() == null
                    || !option.getCurrentPlanId().equals(planId)) {
                throw V2ApiException.conflict("OPTION_INVALIDATED", "所选方案已失效，请重新选择后再确认");
            }
        }
        if (task.getStatus() != SelectionTaskStatus.PLAN_READY || task.getCurrentPlanId() == null) {
            throw V2ApiException.conflict("TASK_NEEDS_INPUT", "当前任务还没有可确认的方案");
        }
        if (!task.getCurrentPlanId().equals(planId)) {
            throw V2ApiException.conflict("PLAN_STALE", "当前方案已变化，请重新读取");
        }
        OmSelectionPlan plan = plans.findByIdAndTaskId(planId, id)
                .orElseThrow(() -> V2ApiException.conflict("PLAN_STALE", "当前方案不存在"));
        if (plan.getInvalidatedAt() != null) {
            throw V2ApiException.conflict("PLAN_STALE", "当前方案已失效，请重新生成");
        }
        List<OmSelectionPlanItem> items = planItems.findByPlanIdOrderByProductIdAsc(planId);
        if (items.isEmpty()) {
            throw V2ApiException.conflict("PLAN_STALE", "当前方案没有商品");
        }

        Address address = lockOwnedAddress(userId, request.addressId());
        Instant now = V2Validation.now();
        Recheck recheck = recheck(task, items);
        now = V2Validation.now();
        // 等待分类/商品锁期间 run 也可能到期；失去租期后不能再写确认。
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        if (recheck.failed()) {
            // 报价或属性变化使旧快照失效，任务回到 READY_TO_PLAN 并提交该状态。
            confirmations.closePendingConfirmations(task.getId(), ConfirmationStatus.INVALIDATED, now);
            invalidatePlanAndTask(task, null, recheck.errorCode(), now, true, optionMode);
            return V2Outcome.rejected(409, recheck.errorCode(), recheck.message());
        }

        // 角度化关闭：MULTI 只收敛当前选中套的待确认，LEGACY 沿用任务级收敛。
        if (optionMode) {
            confirmations.closePendingConfirmationsForOption(task.getId(), option.getId(),
                    ConfirmationStatus.INVALIDATED, now);
        } else {
            confirmations.closePendingConfirmations(task.getId(), ConfirmationStatus.INVALIDATED, now);
        }

        String addressHash = ConfirmationSnapshots.addressHash(address);
        OmPurchaseConfirmation confirmation = new OmPurchaseConfirmation();
        confirmation.setId(UUID.randomUUID().toString());
        confirmation.setToken(ConfirmationSnapshots.newToken());
        confirmation.setTaskId(task.getId());
        confirmation.setUserId(userId);
        confirmation.setPlanId(plan.getId());
        // 准备确认同时递增任务版本，批准的 boundTaskVersion 必须等于该版本。
        confirmation.setBoundTaskVersion(task.getVersion() + 1);
        // 角度化绑定：MULTI 的有效性只取决于需求版本、选择版本与选中套位版本。
        confirmation.setBoundRequirementsVersion(task.getRequirementsVersion());
        task.setSelectionVersion(task.getSelectionVersion() + 1);
        confirmation.setBoundSelectionVersion(task.getSelectionVersion());
        confirmation.setOptionId(task.getSelectedOptionId());
        confirmation.setOptionRevision(option == null ? OptionInvariants.legacyBoundRevision(task)
                : option.getRevision());
        confirmation.setStatus(ConfirmationStatus.PENDING);
        confirmation.setAddressId(address.getId());
        confirmation.setAddressHash(addressHash);
        confirmation.setAddressSnapshot(ConfirmationSnapshots.addressSnapshot(address));
        confirmation.setPaymentMethod(paymentMethod);
        confirmation.setRemark(remark);
        confirmation.setSnapshotHash(ConfirmationSnapshots.snapshotHash(userId, conversationId, task.getId(),
                plan.getId(), snapshotItems(items), addressHash, paymentMethod, remark));
        confirmation.setTotalAmount(recheck.total());
        confirmation.setExpiresAt(now.plusSeconds(properties.getConfirmationTtlSeconds()));
        confirmation.setCreatedAt(now);
        confirmations.save(confirmation);

        task.setActiveConfirmationId(confirmation.getId());
        task.setStatus(SelectionTaskStatus.PLAN_READY);
        task.setVersion(task.getVersion() + 1);
        task.setUpdatedAt(now);
        conversation.setUpdatedAt(now);

        return V2Outcome.ok(view(confirmation, conversationId, items));
    }

    /**
     * 批准或放弃。批准在同一事务内完成订单、库存、购物车、确认与任务结果；
     * 业务拒绝先提交终态，再返回对应 HTTP 状态。
     */
    public V2Outcome<ConfirmationDtos.DecisionView> decide(Long userId, String token,
                                                            ConfirmationDtos.DecisionRequest request) {
        return decide(userId, token, null, request);
    }

    /** 历史卡片可能只带 confirmationId；两者都要经过完整归属与行锁校验。 */
    public V2Outcome<ConfirmationDtos.DecisionView> decide(Long userId, String token, String confirmationId,
                                                           ConfirmationDtos.DecisionRequest request) {
        String conversationId = V2Validation.requireUuid(request.conversationId(), "conversationId");
        if (request.approved() == null) {
            throw V2ApiException.invalidArgument("approved 不能为空");
        }
        // 先按 token 读取归属，用于 404 归一；随后按锁顺序重新加锁读取。
        // 这里必须用投影：加锁前把实体读进持久化上下文会让后续锁读拿到旧快照。
        OmPurchaseConfirmationRepository.TokenIdentity located;
        if (token != null && !token.isBlank()) {
            located = confirmations.findIdentityByToken(token)
                    .orElseThrow(() -> V2ApiException.notFound("确认不存在"));
        } else {
            String id = V2Validation.requireUuid(confirmationId, "confirmationId");
            located = confirmations.findIdentityById(id)
                    .orElseThrow(() -> V2ApiException.notFound("确认不存在"));
        }
        if (!located.getUserId().equals(userId)) {
            throw V2ApiException.notFound("确认不存在");
        }

        V2Users.lockActive(users, userId);
        OmConversation conversation = conversations.findForUpdate(conversationId, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
        OmSelectionTask task = tasks.findForUpdate(located.getTaskId(), userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        if (!task.getConversationId().equals(conversation.getId())) {
            throw V2ApiException.notFound("确认不存在");
        }
        if (task.getOptionGroupId() != null) {
            groups.findForUpdate(task.getOptionGroupId(), task.getId()).orElseThrow();
            options.findByIdsForUpdate(options.findIdsByGroupId(task.getOptionGroupId()));
        }
        OmPurchaseConfirmation confirmation = confirmations.findByIdForUpdate(located.getId())
                .orElseThrow(() -> V2ApiException.notFound("确认不存在"));
        if (!confirmation.getTaskId().equals(task.getId())) {
            throw V2ApiException.notFound("确认不存在");
        }

        Instant now = V2Validation.now();
        if (confirmation.getStatus() != ConfirmationStatus.PENDING) {
            return terminalOutcome(confirmation, task, conversation, request.approved());
        }
        if (!request.approved()) {
            confirmation.setStatus(ConfirmationStatus.CANCELLED);
            confirmation.setDecidedAt(now);
            confirmation.setErrorCode("CONFIRMATION_CANCELLED");
            if (theSame(task.getActiveConfirmationId(), confirmation.getId())) {
                task.setActiveConfirmationId(null);
            }
            conversation.setUpdatedAt(now);
            return V2Outcome.ok(decision(confirmation, conversation.getId(), null,
                    "已放弃本次确认"));
        }
        return approve(userId, conversation, task, confirmation, now,
                OptionInvariants.isMulti(task.getRecommendationMode()));
    }

    private V2Outcome<ConfirmationDtos.DecisionView> approve(Long userId, OmConversation conversation,
                                                             OmSelectionTask task,
                                                             OmPurchaseConfirmation confirmation,
                                                             Instant now, boolean optionMode) {
        if (task.getStatus().isTerminal()) {
            return rejectConfirmation(confirmation, task, conversation, now,
                    "TASK_CLOSED", "任务已结束，无法确认下单");
        }
        // PENDING 必须是任务当前确认；已被更新的确认替换后只收敛本行，不改动任务。
        if (!theSame(task.getActiveConfirmationId(), confirmation.getId())) {
            confirmation.setStatus(ConfirmationStatus.INVALIDATED);
            confirmation.setDecidedAt(now);
            confirmation.setErrorCode("CONFIRMATION_INVALIDATED");
            conversation.setUpdatedAt(now);
            return V2Outcome.rejected(409, "CONFIRMATION_INVALIDATED", "本次确认已被新的确认替换");
        }
        if (task.getCurrentPlanId() == null || !theSame(task.getCurrentPlanId(), confirmation.getPlanId())) {
            return invalidateConfirmation(confirmation, task, conversation, now,
                    "PLAN_STALE", "当前方案已变化，请重新确认", true);
        }
        if (optionMode) {
            // MULTI：有效性只取决于需求版本、选择版本与选中套位版本；改动未选中套不会误伤本确认。
            String staleCode = bindingError(task, confirmation);
            if (staleCode != null) {
                return invalidateConfirmation(confirmation, task, conversation, now,
                        "PLAN_STALE", "需求或选择已变化，本次确认已失效，请重新确认", false);
            }
            OmPlanOption option = options.findByIdAndTaskId(confirmation.getOptionId(), task.getId()).orElse(null);
            if (option == null || option.getStatus() != PlanOptionStatus.ACTIVE) {
                return invalidateConfirmation(confirmation, task, conversation, now,
                        "OPTION_INVALIDATED", "所选方案已失效，请重新选择", true);
            }
        } else if (task.getVersion().longValue() != confirmation.getBoundTaskVersion().longValue()) {
            return invalidateConfirmation(confirmation, task, conversation, now,
                    "PLAN_STALE", "任务已更新，本次确认已失效，请重新确认", true);
        }
        OmSelectionPlan plan = plans.findByIdAndTaskId(confirmation.getPlanId(), task.getId()).orElse(null);
        if (plan == null || plan.getInvalidatedAt() != null) {
            return invalidateConfirmation(confirmation, task, conversation, now,
                    "PLAN_STALE", "当前方案已失效，请重新生成", true);
        }
        List<OmSelectionPlanItem> items = planItems.findByPlanIdOrderByProductIdAsc(plan.getId());
        if (items.isEmpty()) {
            return invalidateConfirmation(confirmation, task, conversation, now,
                    "PLAN_STALE", "当前方案没有商品", true);
        }

        // 先快速拒绝已过期确认；地址/分类/商品锁取得后还必须再次检查。
        if (!confirmation.getExpiresAt().isAfter(now)) {
            return expireConfirmation(confirmation, task, conversation, now);
        }

        // 已提交订单的恢复先核对完整意图和报价，不能被随后变化的库存或地址阻断。
        Optional<Long> existingId = orders.findIdForUpdateByUserAndIntent(userId, task.getPurchaseIntentKey());
        if (existingId.isPresent()) {
            Order existing = orders.findByIdForUpdate(existingId.get())
                    .orElseThrow(() -> V2ApiException.internal("订单结果读取失败"));
            if (!sameOrderAsSnapshot(existing, confirmation, items, orderRequest(task, confirmation, items))) {
                return V2Outcome.rejected(409, "INTENT_CONFLICT", "该购买意图已产生不同订单，请核实后再操作");
            }
            return markExecuted(confirmation, task, conversation, existing, V2Validation.now());
        }

        Address address;
        try {
            address = lockOwnedAddress(userId, confirmation.getAddressId());
        } catch (V2ApiException ex) {
            return invalidateConfirmation(confirmation, task, conversation, now,
                    "ADDRESS_CHANGED", "收货地址已变化，请重新确认", true);
        }
        if (!ConfirmationSnapshots.addressHash(address).equals(confirmation.getAddressHash())) {
            return invalidateConfirmation(confirmation, task, conversation, now,
                    "ADDRESS_CHANGED", "收货地址已变化，请重新确认", true);
        }

        Recheck recheck = recheck(task, items);
        // now 必须在全部地址/分类/商品锁取得之后刷新，不能复用等待前的时间。
        now = V2Validation.now();
        if (!confirmation.getExpiresAt().isAfter(now)) {
            return expireConfirmation(confirmation, task, conversation, now);
        }
        if (recheck.failed()) {
            return invalidateConfirmation(confirmation, task, conversation, now,
                    recheck.errorCode(), recheck.message(), true);
        }
        if (recheck.total().compareTo(confirmation.getTotalAmount()) != 0) {
            return invalidateConfirmation(confirmation, task, conversation, now,
                    "PRICE_CHANGED", "商品价格已变化，请重新确认", true);
        }

        CreateOrderDTO orderRequest = orderRequest(task, confirmation, items);
        OrderDTO created;
        try {
            created = orderService.createOrder(userId, orderRequest);
        } catch (BusinessException ex) {
            // 复用既有下单逻辑时出现的业务拒绝：整单回滚，保留 PENDING 供核实。
            log.warn("v2 approval rejected by order service: taskId={}, reason={}",
                    task.getId(), ex.getMessage());
            throw new V2ApiException(409, "STOCK_CHANGED", false,
                    "商品状态已变化，请核实后重新确认");
        }
        Order order = orders.findById(created.getId())
                .orElseThrow(() -> V2ApiException.internal("订单结果读取失败"));
        return markExecuted(confirmation, task, conversation, order, now);
    }

    /** 只读核实：短事务按锁顺序读取最新已提交结果，无业务写入。 */
    @Transactional
    public ConfirmationDtos.ResultView get(Long userId, String token, String conversationId) {
        String cid = V2Validation.requireUuid(conversationId, "conversationId");
        try {
            V2Users.lockActive(users, userId);
            OmConversation conversation = conversations.findForUpdate(cid, userId)
                    .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
            var identity = token != null && token.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                    ? confirmations.findIdentityById(token.toLowerCase(java.util.Locale.ROOT))
                    : confirmations.findIdentityByToken(token);
            OmPurchaseConfirmationRepository.TokenIdentity located = identity
                    .orElseThrow(() -> V2ApiException.notFound("确认不存在"));
            if (!located.getUserId().equals(userId)) {
                throw V2ApiException.notFound("确认不存在");
            }
            OmSelectionTask task = tasks.findForUpdate(located.getTaskId(), userId)
                    .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
            if (!task.getConversationId().equals(conversation.getId())) {
                throw V2ApiException.notFound("确认不存在");
            }
            OmPurchaseConfirmation confirmation = confirmations.findByIdForUpdate(located.getId())
                    .orElseThrow(() -> V2ApiException.notFound("确认不存在"));
            List<OmSelectionPlanItem> items = planItems.findByPlanIdOrderByProductIdAsc(confirmation.getPlanId());
            ConfirmationDtos.ConfirmationView view = view(confirmation, conversation.getId(), items);

            TaskDtos.OrderSummary summary = confirmation.getOrderId() == null ? null
                    : orders.findById(confirmation.getOrderId()).map(this::summary).orElse(null);
            boolean expired = confirmation.getStatus() == ConfirmationStatus.PENDING
                    && !confirmation.getExpiresAt().isAfter(V2Validation.now());
            if (expired) {
                view = new ConfirmationDtos.ConfirmationView(view.id(), view.token(), view.conversationId(),
                        view.taskId(), view.planId(), view.taskVersion(), view.optionId(), view.optionRevision(),
                        view.requirementsVersion(), view.selectionVersion(), ConfirmationStatus.EXPIRED,
                        view.expiresAt(), view.items(), view.totalAmount(), view.shippingSummary(),
                        view.paymentMethod(), view.remark());
            }
            String errorCode = expired ? "CONFIRMATION_EXPIRED" : confirmation.getErrorCode();
            String message = expired ? "确认已过期，请重新确认" : statusMessage(confirmation.getStatus());
            return new ConfirmationDtos.ResultView(view, summary, expired, errorCode, message);
        } catch (PessimisticLockingFailureException ex) {
            // 查询可重试，与写请求的业务拒绝区分。
            throw new V2ApiException(409, "LOCK_CONFLICT", true, "当前有并发操作，请稍后核实结果");
        }
    }

    private V2Outcome<ConfirmationDtos.DecisionView> terminalOutcome(OmPurchaseConfirmation confirmation,
                                                                    OmSelectionTask task,
                                                                    OmConversation conversation, boolean approved) {
        TaskDtos.OrderSummary summary = confirmation.getOrderId() == null ? null
                : orders.findByIdForUpdate(confirmation.getOrderId()).map(this::summary).orElse(null);
        ConfirmationDtos.DecisionView view = decision(confirmation, conversation.getId(), summary,
                statusMessage(confirmation.getStatus()));
        if (confirmation.getStatus() == ConfirmationStatus.EXECUTED
                || !approved && confirmation.getStatus() == ConfirmationStatus.CANCELLED) {
            return V2Outcome.ok(view);
        }
        String code = confirmation.getErrorCode() == null
                ? switch (confirmation.getStatus()) {
                    case CANCELLED -> "CONFIRMATION_CANCELLED";
                    case EXPIRED -> "CONFIRMATION_EXPIRED";
                    default -> "CONFIRMATION_INVALIDATED";
                }
                : confirmation.getErrorCode();
        return V2Outcome.rejected(409, code, statusMessage(confirmation.getStatus()));
    }

    private V2Outcome<ConfirmationDtos.DecisionView> expireConfirmation(OmPurchaseConfirmation confirmation,
                                                                       OmSelectionTask task,
                                                                       OmConversation conversation, Instant now) {
        confirmation.setStatus(ConfirmationStatus.EXPIRED);
        confirmation.setDecidedAt(now);
        confirmation.setErrorCode("CONFIRMATION_EXPIRED");
        if (theSame(task.getActiveConfirmationId(), confirmation.getId())) task.setActiveConfirmationId(null);
        conversation.setUpdatedAt(now);
        return V2Outcome.rejected(409, "CONFIRMATION_EXPIRED", "确认已过期，请重新确认");
    }

    private V2Outcome<ConfirmationDtos.DecisionView> rejectConfirmation(OmPurchaseConfirmation confirmation,
                                                                        OmSelectionTask task,
                                                                        OmConversation conversation,
                                                                        Instant now, String code, String message) {
        confirmation.setStatus(ConfirmationStatus.REJECTED);
        confirmation.setDecidedAt(now);
        confirmation.setErrorCode(code);
        // 任务已处于终态：只收敛本次确认，不改变任务状态与订单关联。
        if (theSame(task.getActiveConfirmationId(), confirmation.getId())) {
            task.setActiveConfirmationId(null);
            task.setUpdatedAt(now);
        }
        conversation.setUpdatedAt(now);
        return V2Outcome.rejected(409, code, message);
    }

    /** 快照失效：确认 INVALIDATED、方案失效、任务回到 READY_TO_PLAN 并递增版本。 */
    private V2Outcome<ConfirmationDtos.DecisionView> invalidateConfirmation(OmPurchaseConfirmation confirmation,
                                                                            OmSelectionTask task,
                                                                            OmConversation conversation,
                                                                            Instant now, String code, String message,
                                                                            boolean retirePlan) {
        confirmation.setStatus(ConfirmationStatus.INVALIDATED);
        confirmation.setDecidedAt(now);
        confirmation.setErrorCode(code);
        invalidatePlanAndTask(task, confirmation, code, now, retirePlan,
                OptionInvariants.isMulti(task.getRecommendationMode()));
        conversation.setUpdatedAt(now);
        return V2Outcome.rejected(409, code, message);
    }

    /**
     * MULTI 绑定核验：返回失效错误码，全部一致时返回 null。
     * 改动未选中套只推进任务版本，不影响这里的结果。
     */
    private String bindingError(OmSelectionTask task, OmPurchaseConfirmation confirmation) {
        if (task.getOptionGroupId() == null) {
            return "OPTION_NOT_SELECTED";
        }
        if (task.getSelectedOptionId() == null || !task.getSelectedOptionId().equals(confirmation.getOptionId())) {
            return "SELECTION_VERSION_CONFLICT";
        }
        if (task.getRequirementsVersion() != null && confirmation.getBoundRequirementsVersion() != null
                && task.getRequirementsVersion().longValue() != confirmation.getBoundRequirementsVersion().longValue()) {
            return "REQUIREMENTS_VERSION_CONFLICT";
        }
        if (task.getSelectionVersion() != null && confirmation.getBoundSelectionVersion() != null
                && task.getSelectionVersion().longValue() != confirmation.getBoundSelectionVersion().longValue()) {
            return "SELECTION_VERSION_CONFLICT";
        }
        return null;
    }

    /**
     * 失效范围分层：MULTI 只在该确认确实绑住选中方案时才推进任务的选择状态。
     * 地址问题、放弃和过期只收敛确认本身；未选中套的故障不触碰选中套与任务指针。
     */
    private void invalidatePlanAndTask(OmSelectionTask task, OmPurchaseConfirmation confirmation,
                                       String code, Instant now, boolean retirePlan, boolean optionMode) {
        String planId = task.getCurrentPlanId();
        String selectedOptionId = task.getSelectedOptionId();
        if (confirmation != null && theSame(task.getActiveConfirmationId(), confirmation.getId())) {
            task.setActiveConfirmationId(null);
        }
        if (optionMode && confirmation != null && !theSame(task.getSelectedOptionId(), confirmation.getOptionId())) {
            // 非选中套的确认失效不影响任务指针与选择版本。
            task.setUpdatedAt(now);
            return;
        }
        // 已完成任务保留 COMPLETED 与订单关联，只失效方案内容，避免破坏任务完成约束。
        if (task.getStatus() != SelectionTaskStatus.COMPLETED) {
            task.setActiveConfirmationId(null);
            task.setCurrentPlanId(null);
            task.setStatus(SelectionTaskStatus.READY_TO_PLAN);
            task.setVersion(task.getVersion() + 1);
            if (optionMode) {
                task.setSelectedOptionId(null);
                task.setSelectionVersion(task.getSelectionVersion() == null ? 1L
                        : task.getSelectionVersion() + 1);
            }
        }
        task.setUpdatedAt(now);
        if (retirePlan && planId != null) {
            plans.findByIdAndTaskId(planId, task.getId()).ifPresent(plan -> {
                if (plan.getInvalidatedAt() == null) {
                    plan.setInvalidatedAt(now);
                    plan.setInvalidationCode(code);
                }
            });
            if (optionMode) {
                options.findByIdAndTaskId(selectedOptionId, task.getId())
                        .ifPresent(option -> OptionInvariants.invalidateOption(option, null, code, now));
            }
        }
    }

    private V2Outcome<ConfirmationDtos.DecisionView> markExecuted(OmPurchaseConfirmation confirmation,
                                                                  OmSelectionTask task,
                                                                  OmConversation conversation,
                                                                  Order order, Instant now) {
        confirmation.setStatus(ConfirmationStatus.EXECUTED);
        confirmation.setOrderId(order.getId());
        confirmation.setDecidedAt(now);
        confirmation.setErrorCode(null);
        confirmation.setResultPayload(resultPayload(order));
        task.setStatus(SelectionTaskStatus.COMPLETED);
        task.setSelectionVersion(task.getSelectionVersion() + 1);
        task.setOrderId(order.getId());
        task.setActiveConfirmationId(null);
        task.setVersion(task.getVersion() + 1);
        task.setUpdatedAt(now);
        conversation.setUpdatedAt(now);
        return V2Outcome.ok(decision(confirmation, conversation.getId(), summary(order),
                "下单成功"));
    }

    private Map<String, Object> resultPayload(Order order) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("orderId", order.getId());
        payload.put("orderNo", order.getOrderNo());
        payload.put("totalAmount", SelectionMoney.text(order.getTotalAmount()));
        payload.put("status", order.getStatus());
        payload.put("paymentStatus", order.getPaymentStatus());
        return payload;
    }

    /**
     * 权威数据复核：分类升序锁 → 商品升序锁，校验状态、价格、属性/schema 版本、
     * 聚合库存、硬约束与兼容规则，返回服务端重算总额。
     */
    private Recheck recheck(OmSelectionTask task, List<OmSelectionPlanItem> items) {
        SelectionRequirements.Model model;
        try {
            model = SelectionRequirements.parse(task.getRequirements());
        } catch (V2ApiException ex) {
            return Recheck.stale("任务需求已不可解析，请重新生成方案");
        }

        Map<Long, Category> categoryCache = new LinkedHashMap<>();
        for (Long categoryId : items.stream()
                .map(OmSelectionPlanItem::getCategoryId).distinct().sorted().toList()) {
            Category category = categories.findByIdForUpdate(categoryId).orElse(null);
            if (category == null) {
                return Recheck.stale("商品分类不存在");
            }
            if (category.getStatus() == null || category.getStatus() != 1) {
                return Recheck.stale("商品分类已停用");
            }
            categoryCache.put(categoryId, category);
        }

        Map<String, AttributeSchemaSupport.Schema> schemaCache = new HashMap<>();
        Map<UUID, Map<String, Object>> attributesByRequirement = new HashMap<>();
        Map<UUID, Integer> countByRequirement = new HashMap<>();
        BigDecimal total = BigDecimal.ZERO;

        for (OmSelectionPlanItem item : items) {
            Product product = products.findByIdForUpdate(item.getProductId()).orElse(null);
            if (product == null) {
                return Recheck.stale("商品已不存在");
            }
            if (product.getStatus() == null || product.getStatus() != 1) {
                return Recheck.stale("商品已下架");
            }
            if (product.getCategory() == null
                    || !product.getCategory().getId().equals(item.getCategoryId())) {
                return Recheck.stale("商品分类已变化");
            }
            Category category = categoryCache.get(item.getCategoryId());
            if (category.getAttributeSchemaVersion() != item.getCategorySchemaVersion()) {
                return Recheck.stale("商品属性 schema 已变化");
            }
            if (product.getAttributesVersion() != item.getAttributesVersion()) {
                return Recheck.stale("商品属性已变化");
            }
            if (product.getPrice().compareTo(item.getUnitPrice()) != 0) {
                return new Recheck("PRICE_CHANGED", "商品价格已变化，请重新确认", null);
            }
            if (product.getStock() == null || product.getStock() < item.getQuantity()) {
                return new Recheck("STOCK_CHANGED", "商品可用数量不足，请重新生成方案", null);
            }
            Map<String, Object> attributes = product.getAttributes() == null
                    ? Map.of() : product.getAttributes();
            AttributeSchemaSupport.Schema schema = schemaCache.computeIfAbsent(
                    String.valueOf(category.getId()),
                    key -> AttributeSchemaSupport.parseStored(category.getAttributeSchema()));
            for (Map<String, Object> allocation : item.getRequirementAllocations()) {
                UUID requirementId;
                try {
                    requirementId = UUID.fromString(String.valueOf(allocation.get("requirementId")));
                } catch (IllegalArgumentException ex) {
                    return Recheck.stale("方案需求分配已损坏");
                }
                SelectionRequirements.Item requirement;
                try {
                    requirement = model.item(requirementId);
                    AttributeSchemaSupport.validateRequirement(requirement, schema);
                    if (!category.getId().equals(requirement.categoryId())) {
                        return Recheck.stale("商品与需求分类不一致");
                    }
                    Object productType = attributes.get(AttributeSchemaSupport.PRODUCT_TYPE);
                    if (!(productType instanceof String type) || !type.equals(requirement.productType())) {
                        return Recheck.stale("商品类型与需求不一致");
                    }
                    AttributeSchemaSupport.evaluateHardConstraints(
                            requirement, schema, attributes, product.getId());
                } catch (V2ApiException ex) {
                    return Recheck.stale("商品属性已不满足需求：" + ex.getMessage());
                }
                attributesByRequirement.putIfAbsent(requirementId, attributes);
                countByRequirement.merge(requirementId, 1, Integer::sum);
            }
            total = total.add(SelectionMoney.lineAmount(product.getPrice(), item.getQuantity()));
        }

        if (model.compatibilityRules() != null) {
            for (SelectionRequirements.Rule rule : model.compatibilityRules()) {
                Map<String, Object> device = attributesByRequirement.get(rule.deviceRequirementId());
                Map<String, Object> accessory = attributesByRequirement.get(rule.accessoryRequirementId());
                if (device == null || accessory == null) {
                    return Recheck.stale("兼容规则引用的需求没有分配商品");
                }
                if (countByRequirement.getOrDefault(rule.deviceRequirementId(), 0) > 1
                        || countByRequirement.getOrDefault(rule.accessoryRequirementId(), 0) > 1) {
                    return Recheck.stale("兼容规则要求被引用的需求只对应一个商品");
                }
                try {
                    AttributeSchemaSupport.checkChargingConnector(
                            model.item(rule.deviceRequirementId()), device,
                            model.item(rule.accessoryRequirementId()), accessory);
                } catch (V2ApiException ex) {
                    return Recheck.stale("商品属性已不满足兼容规则");
                }
            }
        }
        return new Recheck(null, null, SelectionMoney.requireTotal(total));
    }

    private Address lockOwnedAddress(Long userId, Long addressId) {
        if (addressId == null || addressId <= 0) {
            throw V2ApiException.invalidArgument("addressId 必须为正整数");
        }
        Address address = addresses.findByIdForUpdate(addressId)
                .orElseThrow(() -> new V2ApiException(409, "ADDRESS_CHANGED", false, "收货地址不存在"));
        if (address.getUser() == null || !address.getUser().getId().equals(userId)) {
            throw V2ApiException.notFound("地址不存在");
        }
        return address;
    }

    private String requireDemoPayment(String paymentMethod) {
        String value = paymentMethod == null ? "" : paymentMethod.trim();
        if (!PAYMENT_METHOD_DEMO.equals(value)) {
            throw V2ApiException.invalidArgument("首版只支持 DEMO 支付方式");
        }
        return value;
    }

    private String normalizeRemark(String remark) {
        if (remark == null || remark.isBlank()) {
            return null;
        }
        String value = remark.trim();
        if (value.length() > MAX_REMARK_LENGTH) {
            throw V2ApiException.invalidArgument("备注最多 " + MAX_REMARK_LENGTH + " 字符");
        }
        return value;
    }

    private List<Map<String, Object>> snapshotItems(List<OmSelectionPlanItem> items) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (OmSelectionPlanItem item : items) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("productId", item.getProductId());
            entry.put("quantity", item.getQuantity());
            entry.put("unitPrice", SelectionMoney.canonical(item.getUnitPrice()));
            result.add(entry);
        }
        return result;
    }

    /** 复用既有下单入口：只提交商品与数量，金额与库存由订单服务在锁内重算。 */
    private CreateOrderDTO orderRequest(OmSelectionTask task, OmPurchaseConfirmation confirmation,
                                        List<OmSelectionPlanItem> items) {
        List<OrderItemDTO> lines = new ArrayList<>();
        for (OmSelectionPlanItem item : items) {
            lines.add(OrderItemDTO.builder()
                    .productId(item.getProductId())
                    .quantity(item.getQuantity())
                    .build());
        }
        return CreateOrderDTO.builder()
                .addressId(confirmation.getAddressId())
                .paymentMethod(confirmation.getPaymentMethod())
                .remark(confirmation.getRemark())
                .idempotencyKey(task.getPurchaseIntentKey())
                .items(lines)
                .build();
    }

    private boolean sameOrderAsSnapshot(Order order, OmPurchaseConfirmation confirmation,
                                        List<OmSelectionPlanItem> items, CreateOrderDTO expected) {
        if (!java.util.Objects.equals(order.getRequestHash(), com.ecommerce.util.OrderRequestHashes.hash(expected))
                || order.getTotalAmount().compareTo(confirmation.getTotalAmount()) != 0
                || order.getFinalAmount().compareTo(confirmation.getTotalAmount()) != 0) return false;
        Map<String, Object> address = confirmation.getAddressSnapshot();
        String shippingAddress = String.valueOf(address.get("province")) + address.get("city")
                + address.get("district") + address.get("address");
        if (!java.util.Objects.equals(order.getShippingAddress(), shippingAddress)
                || !java.util.Objects.equals(order.getShippingName(), address.get("name"))
                || !java.util.Objects.equals(order.getShippingPhone(), address.get("phone"))) return false;
        List<OrderItem> existing = orderItems.findByOrderId(order.getId());
        if (existing.size() != items.size()) {
            return false;
        }
        Map<Long, OrderItem> lines = new HashMap<>();
        for (OrderItem item : existing) {
            lines.put(item.getProduct().getId(), item);
        }
        for (OmSelectionPlanItem item : items) {
            OrderItem line = lines.get(item.getProductId());
            if (line == null || !Integer.valueOf(item.getQuantity()).equals(line.getQuantity())
                    || item.getUnitPrice().compareTo(line.getUnitPrice()) != 0
                    || item.getLineAmount().compareTo(line.getTotalPrice()) != 0) {
                return false;
            }
        }
        return true;
    }

    private ConfirmationDtos.DecisionView decision(OmPurchaseConfirmation confirmation, String conversationId,
                                                   TaskDtos.OrderSummary summary, String message) {
        return new ConfirmationDtos.DecisionView(confirmation.getStatus(), conversationId,
                confirmation.getTaskId(), confirmation.getPlanId(), summary,
                confirmation.getErrorCode(), message);
    }

    private ConfirmationDtos.ConfirmationView view(OmPurchaseConfirmation confirmation,
                                                   String conversationId,
                                                   List<OmSelectionPlanItem> items) {
        List<PlanDtos.PlanItemView> itemViews = items.stream().map(V2Mapper::toPlanItemView).toList();
        return new ConfirmationDtos.ConfirmationView(
                confirmation.getId(),
                confirmation.getToken(),
                conversationId,
                confirmation.getTaskId(),
                confirmation.getPlanId(),
                confirmation.getBoundTaskVersion(),
                confirmation.getOptionId(),
                confirmation.getOptionRevision(),
                confirmation.getBoundRequirementsVersion(),
                confirmation.getBoundSelectionVersion(),
                confirmation.getStatus(),
                confirmation.getExpiresAt(),
                itemViews,
                SelectionMoney.text(confirmation.getTotalAmount()),
                ConfirmationSnapshots.shippingSummary(confirmation.getAddressSnapshot()),
                confirmation.getPaymentMethod(),
                confirmation.getRemark());
    }

    private TaskDtos.OrderSummary summary(Order order) {
        return new TaskDtos.OrderSummary(order.getId(), order.getOrderNo(), order.getStatus(),
                order.getPaymentStatus(), SelectionMoney.text(order.getTotalAmount()));
    }

    private boolean theSame(String left, String right) {
        return left != null && left.equals(right);
    }

    private String statusMessage(ConfirmationStatus status) {
        return switch (status) {
            case EXECUTED -> "已下单";
            case CANCELLED -> "已放弃本次确认";
            case EXPIRED -> "确认已过期，请重新确认";
            case INVALIDATED -> "确认已失效，请重新确认";
            case REJECTED -> "本次确认被拒绝，请核实后重试";
            case PENDING -> "等待确认";
        };
    }

    /** 复核结果：errorCode 为空表示通过，同时带回服务端重算总额。 */
    private record Recheck(String errorCode, String message, BigDecimal total) {

        static Recheck stale(String message) {
            return new Recheck("PLAN_STALE", message, null);
        }

        boolean failed() {
            return errorCode != null;
        }
    }
}
