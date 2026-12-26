# OrderMate 2.0 第一层详细设计与实现约定

原设计日期为 2026-11-19，范围提示更新于 2026-12-01。本文保留已实现、已验收的单方案契约，供增量设计时兼容；不直接作为三套候选的实现任务书。总体范围见 [产品与交付范围](OrderMate2.0-产品与交付范围.md)，当前顺序见 [实施计划](OrderMate2.0-分层实施与验收.md)。

本文定义接口和数据契约。参考 DDL 保存在 [ordermate-v2-schema.sql](design/ordermate-v2-schema.sql)。2026-11-19 第二层 A/B/C 已完成并通过 Codex 技术验收，当前供用户验收第二层；开发库为 V5，Agent/Vue 新功能尚未接入。原设计验证时的 V2 状态保留在历史记录中。

2026-12-01 范围更新：用户已确认默认依据可解释、最多三套候选、每套独立换整套/换单项、选定后确认，规则见 [产品范围第 9 节](OrderMate2.0-产品与交付范围.md)。下文单 currentPlanId、保存即替代及绑定 taskVersion 的契约是已验收基线，不能直接用来实现三套共存。[多方案增量详细设计](OrderMate2.0-多方案增量详细设计与实施约定.md) 已形成候选组/槽位、独立版本、显式选择、确认绑定、数据口径及迁移兼容契约，并提供设计参考 SQL；本轮未修改已执行迁移、DTO 或业务实现。

## 1. 已核实的基础与本层决定

原设计核查时，Java 为 Spring Boot 3.1.5、JPA、Spring Security，principal 为 Long 用户 ID；MySQL 8.0.46、Docker 3307、迁移 V1/V2、五类 10 件种子商品。第二层完成后的最近记录已是 V5，且新增 101—105 演示商品；本段原始核查数据不代表当前库表或真实生产商品量，价格和库存始终由 Java 管理。

现有 `OrderServiceImpl.createOrder` 已经支持 items 列表、用户行锁、固定商品锁顺序、订单事务和意图唯一索引。`OrderItemDTO` 的金额字段当前会被忽略。新流程保留后端重算金额，并增加对已确认价格及属性版本的复核。

本层确定以下实施取舍。

| 项目 | 设计决定 |
| --- | --- |
| 用户与业务 | 当前用户确认购买，多品类选购，完成后通过明确的新请求建立新任务再次购买 |
| 持久化 | 新增 6 张 om_ 前缀表，扩展现有分类和商品的 JSON 属性 |
| 确认事务 | Java 一次数据库事务完成确认校验、订单、库存和结果落库 |
| 购买意图 | 每个任务创建时生成一个稳定意图，改方案和换确认卡均复用，完成后任务关闭 |
| 方案版本 | 需求和当前指针可更新，已保存方案内容及明细保持不可变 |
| 身份 | Java 同时校验原用户 JWT 和 Agent 服务凭证，新数据归属绑定 user_id |
| 上下文 | MySQL 完整历史及摘要，Redis 缓存和互斥，数据库保存短期生成租期 |
| 兼容 | v2 资源路由独立，现有聊天、工具和确认协议保留旧调用路径 |

单事务使新采购流程可通过同库记录恢复。网络结果未知是调用方状态，Java 的已提交业务状态由确认记录和订单给出。模型调用、人工等待和 SSE 传输在数据库事务之外。

## 2. 标识、金额及默认限制

- 新资源 ID 和请求 ID 使用服务端或 Agent 代码生成的规范小写 UUID，模型选择已有 ID。
- 商品、分类、地址和订单沿用现有 Long ID。接口对 ID 做正整数及范围校验。
- Java 新接口使用 camelCase，Agent 公共新接口使用 snake_case，由 Python 明确映射。
- v2 的金额 JSON 使用十进制字符串，最多两位小数，保存为 DECIMAL(10,2)，计算使用 BigDecimal 和 Decimal。拒绝指数、NaN、负数及超出范围的金额。
- 预算按商品合计，范围为 0.01 至 99999999.99。逐行及总金额超出订单列范围时返回 AMOUNT_OUT_OF_RANGE。
- 默认每任务最多 4 个需求项，每项保留最多 12 个候选，共最多 20736 个组合；每个实际商品聚合数量为 1 至 99。超过需求项上限时说明限制并请求拆分。三个上限做服务端配置，变更后重新验证预算。
- 用户文本沿用 4000 字符，助手文本上限 12000 字符，卡片 JSON 上限 64 KiB，请求体上限 256 KiB。消息页默认 50、最大 100，商品页最大 50。
- 确认有效期沿用 180 秒，生成租期默认 90 秒，整次 Agent 执行默认 60 秒。数据库事务默认 10 秒，行锁等待上限 5 秒，具体驱动配置需真实数据库验证。
- 首版账号最多 200 个 ACTIVE 会话，单会话最多 10000 条消息。创建及 run 接口在用户行锁内检查限额，达到时返回 RESOURCE_LIMIT，已有记录继续可读。
- 所有新时间使用 UTC，JSON 为 ISO 8601 带 Z，MySQL DATETIME(6) 与 Java Instant 的映射显式配置为 UTC。

默认限制是实现基线，放在后端配置并通过接口返回必要提示。Java 和 Agent 使用一致值，前端读取能力描述或遵循相同公开约定。

JPA 对 CHAR(36) 标识和 JSON、DATETIME(6) 明确指定 Hibernate 6 对应 JDBC 类型及列定义，在真实库运行 ddl-auto=validate。新实体时间由服务端统一维护，原实体回调保留。首版不新增跨品类 SKU 变体系统，每个 productId 对应具体可售商品。

基础、prod、dev 的 ddl-auto 均已为 validate，dev 从 update 的切换在第二层 A 完成并验证。Flyway 负责结构迁移，Hibernate 验证实体映射；多方案变更追加后续迁移，不修改 V1—V5。

新 Instant 字段采用 `@JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)` 并声明 DATETIME(6)，时间值统一为微秒精度。局部 UTC JDBC 映射负责读写转换，columnDefinition 负责列定义。A 批在非 UTC JVM 时区下做真实 MySQL 保存、原始列值和读取往返验证，既有实体和全局 JDBC 时区保持当前配置。[Hibernate 6.2 UTC 时间映射实现](https://github.com/hibernate/hibernate-orm/blob/6.2/hibernate-core/src/main/java/org/hibernate/type/descriptor/jdbc/TimestampUtcAsJdbcTimestampJdbcType.java)

分类和商品的新增版本字段默认 0，Java 实体使用 primitive int 或有效的 Builder 默认值，保证旧创建接口生成的 INSERT 满足 NOT NULL。NULL JSON 保持未建模含义。

## 3. 数据模型及约束

### 3.1 分类和商品属性

`categories` 增加 `attribute_schema JSON NULL`、`attribute_schema_version INT DEFAULT 0`。`products` 增加 `attributes JSON NULL`、`attributes_version INT DEFAULT 0`。原数据保持 NULL，版本 0 表示属性尚未建模。

分类 schema 声明 product_type、允许的属性名、类型、单位、范围和枚举。首版支持 boolean、integer、decimal、enum、bounded_string，由固定 Java 校验器检查。字段总数最多 32，schema 为管理员维护的配置。任何模型或普通用户输入都不能增加 schema。

Electronics 可包含 smartphone、headphones、laptop、charger、keyboard、mouse 等 product_type。属性示例为 wireless、bluetooth、storage_gb、charging_port、connector_type。其他分类分别定义 t_shirt、running_shoes、mug_set、kettle、book、yoga_mat、dumbbells 等类型。

schema 和属性编辑使用新的管理员接口，更新成功后递增对应版本。现有普通商品编辑仍可修改公共字段，属性由专用接口维护。下架沿用现有软删除。历史 NULL 属性可正常用于无相应属性约束的查询，硬约束涉及未知字段时返回 ATTRIBUTE_UNKNOWN。

旧商品编辑变更 categoryId 时清空 attributes 并递增 attributesVersion，防止旧分类属性继续参与新分类匹配。专用属性更新先锁分类再锁商品，重新核对商品仍属于该分类，冲突返回 409。

属性 schema 的最小结构为 `{schemaVersion, productTypes, attributes}`。每个 attribute 定义 type、可选 unit/min/max/values/maxLength 及适用 productTypes，product_type 为必需枚举字段。新增定义后先校验现有属性是否仍合法，再保存新 schema；历史方案按 schemaVersion 变化失效。产品属性是平面 JSON，单位固定在 schema，32 个字段内包含 product_type。

schemaVersion 由 Java 按分类版本递增后写入，管理员提交的 schema 只维护业务定义。校验现有商品时仅检查非 NULL 属性，NULL 保留未建模含义，便于分步补齐旧商品。

decimal 属性使用十进制字符串并按 schema 的 maxScale 校验，integer 为整数，boolean 为 JSON 布尔值，enum 和 bounded_string 为字符串。避免字符串与数字、布尔值互相隐式转换。属性 schema 使用当前分类版本，未知属性名拒绝。

### 3.2 六张新表

| 表 | 主要职责和关键约束 |
| --- | --- |
| om_conversations | 所属账号、列表时间、当前任务、消息序号、摘要及压缩位置、生成租期、归档状态 |
| om_messages | 文本和结构化卡片，唯一 conversation_id + seq、conversation_id + request_id + role |
| om_selection_tasks | 需求、预算、版本、当前方案及确认、稳定 purchase_intent_key，唯一创建请求及订单关联 |
| om_selection_plans | 需求快照摘要、单调递增版本、服务端合计及校验结果，唯一 task_id + plan_version 和创建请求 |
| om_selection_plan_items | 真实商品快照、数量、价格、属性版本及需求分配，同一方案聚合相同商品 |
| om_purchase_confirmations | 服务端确认快照、限时 token、地址摘要、状态和订单结果，token 及成功 order_id 唯一 |

参考 DDL 的列、类型、索引、外键和 CHECK 是第二层的实现基线。任务的归属由会话与用户复合外键约束，确认的方案与任务也用复合外键约束。`active_task_id`、`current_plan_id`、`active_confirmation_id` 等指针由事务服务验证归属并更新，读取时再次校验完整关联。

地址 ID 保存在快照中，地址仍可按原接口修改或删除。下单前重新锁定并核验，缺失或变化需要重新确认。地址原文只存在 Java 快照和订单必要字段中，公共历史和模型上下文只含脱敏展示。

订单和库存继续使用原表。购买意图存放在任务中，关键执行结果存放在确认和订单中，六表覆盖对应职责。

NEEDS_INPUT 允许 budget=NULL、需求项尚未完整。草稿项保留 requirementId 及最多 200 字符 query，categoryId、productType 可待澄清；只有预算及所有需求完整时进入 READY_TO_PLAN。生成方案要求所有项有确定品类、类型、正整数数量及类型合法的约束。

同会话以 activeTaskId 作为当前任务指代，也可指向刚完成的任务以便解释结果。创建新任务时，若已有非终态当前任务，返回 ACTIVE_TASK_EXISTS；用户可继续修改，或明确取消当前任务后创建新任务。不同会话可独立处理。完成任务的明确再买请求创建新任务和新意图。

### 3.3 请求幂等和摘要规则

创建任务、创建方案使用 clientRequestId 和 requestHash。同一作用域、同一请求 ID、相同规范化内容返回原对象，相同 ID 内容不同返回 REQUEST_ID_CONFLICT。已有方案重放仅返回原对象的当前状态。

规范化采用固定 DTO 字段、键排序、明确的数组顺序和两位金额字符串，再对 UTF-8 JSON 做 SHA-256。需求按 requirementId 排序，商品按 productId 排序，允许集合型的 in 值排序。requestHash 包含 expectedTaskVersion，客户端重试保持原始请求。

requirementsHash 包含预算、需求项、硬约束、偏好和兼容性规则。snapshotHash 还包含账号、会话、任务、方案、商品价格和数量、地址摘要、支付方式及备注。摘要由服务端计算。

## 4. 需求、属性和组合算法契约

规范化任务示例如下。示例 ID 用于说明，运行时生成真实 UUID。

```json
{
  "budget": "4000.00",
  "requirements": {
    "schemaVersion": 1,
    "items": [
      {"requirementId": "11111111-1111-4111-8111-111111111111", "categoryId": 1, "productType": "smartphone", "quantity": 1, "constraints": [], "preferences": []},
      {"requirementId": "22222222-2222-4222-8222-222222222222", "categoryId": 1, "productType": "headphones", "quantity": 1, "constraints": [{"attribute": "bluetooth", "operator": "eq", "value": true}], "preferences": []}
    ],
    "compatibilityRules": [],
    "ranking": "PRICE_ASC"
  }
}
```

硬约束操作符限定为 eq、in、gte、lte，值类型由分类 schema 决定。boolean 只支持 eq，枚举支持 eq/in，数值支持 eq/in/gte/lte，字符串仅 eq/in。未知属性、类型错误及任意表达式均拒绝。

首版排序为 PRICE_ASC，或用户明确指定的品牌偏好优先、价格次序。品牌偏好也依赖已知属性，候选数相同时按 productId 稳定排序。“性价比高”等开放描述先转换为可解释偏好，信息不足时澄清。

另一排序值固定为 BRAND_THEN_PRICE，preferences 仅接受 `{attribute:"brand",operator:"in",value:[品牌名列表]}`，按列表顺序优先匹配，之后比较总价及 productId。首版其他软偏好先澄清或保留为说明，新增可执行规则时同步接口和测试。compatibilityRules 每项结构为 `{type:"CHARGING_CONNECTOR_MATCH",deviceRequirementId,accessoryRequirementId}`，引用的需求必须存在。

BRAND_THEN_PRICE 的组合惩罚为各需求品牌列表索引之和，未匹配时取列表长度，无品牌偏好项取 0；惩罚相同再比总价，最后按排序后的 productId 序列比较。相同金额的 PRICE_ASC 也使用该 ID 序列稳定打破平局。

候选检索接口返回 products、page、size、totalElements、hasMore。按价格及 ID 稳定排序。Agent 记录自己是否取完整候选，截取前 12 个后 searchComplete=false，失败说明限定在本次候选范围。

Agent 枚举有界候选组合，按实际 productId 聚合数量，核验聚合库存、逐项属性、兼容规则和预算。保存方案时只提交商品和 requirementAllocations，Java 独立从数据库计算价格并复核所有硬约束。每个需求数量的分配总和必须匹配任务，每个商品的分配总和必须等于该商品数量。

首个兼容性规则固定为 CHARGING_CONNECTOR_MATCH，明确引用设备需求和充电器需求，对照 charging_port 与 connector_type。它表示接口匹配。用户要求完整兼容而功率、协议等依据缺失时继续澄清，页面展示实际核验范围。

## 5. 认证与权限

Java 新资源前缀为 `/api/v2/agent`，Spring Security matcher 使用不含 context-path 的 `/v2/agent/**`。

每个新资源接口同时要求 Authorization Bearer 用户 JWT 和 `X-Agent-Service-Token`。服务凭证使用独立 `AGENT_SERVICE_TOKEN`，至少 32 字节随机值，由本地受限配置同时注入 Java 和 Agent。Java 使用恒定时间比较，配置缺失返回 503，错误返回 403，JWT 无效返回 401。

配置的服务凭证不足 32 字节时同样按未就绪处理。v2 服务读取当前用户状态，禁用账号拒绝访问；管理员属性修改重新检查数据库中的当前角色。

服务凭证证明调用来自受信任的 Agent 进程，用户 JWT 决定资源归属。Java 每次按当前认证身份查询，跨账号资源统一 404。管理员属性编辑使用原用户 JWT 的 ADMIN 角色校验。

Spring Security 先完成原 JWT 认证，v2 范围的 MVC HandlerInterceptor 校验服务头，避免影响旧路由和自定义 Filter 排序。跨账号校验始终在服务方法内完成。

FastAPI 从客户端只接受正常用户认证及允许字段，构建 Java 请求时覆盖内部服务头。服务凭证、runOwner、原 JWT 和完整确认快照均从日志、Inspector、模型上下文及公共卡片快照中排除。

新接口输入字段白名单校验，普通调用不能写 userId、role、成功状态、总价或订单号。v2 DTO 的严格校验单独实现，保留旧接口对既有输入的兼容行为。

## 6. Java 接口清单

以下路径均含 `/api`，由后端实现；GET 与 POST 响应沿用 `{code,message,data}`。HTTP 状态和 code 一致，成功为 200。camelCase 为 Java 契约。

| 方法和路径 | 请求及返回要点 |
| --- | --- |
| POST /api/v2/agent/conversations | clientRequestId 必填、title 可选，使用 clientRequestId 作为会话 UUID，返回 ConversationView |
| GET /api/v2/agent/conversations | beforeUpdatedAt、beforeId、limit，按 updatedAt DESC、id DESC，返回 items、nextCursor |
| GET /api/v2/agent/conversations/{id} | 当前任务、版本、会话状态和摘要元数据 |
| POST /api/v2/agent/conversations/{id}/archive | 归档并取消未执行任务及待确认快照，返回归档状态 |
| GET /api/v2/agent/conversations/{id}/messages | beforeSeq、limit，先选最新页，页内 seq 升序，返回 nextBeforeSeq |
| POST /api/v2/agent/conversations/{id}/runs | clientRequestId、text，原子写用户消息及助手占位，返回 created、runId、messageIds、leaseExpiresAt；首次创建额外返回 runOwner |
| POST /api/v2/agent/conversations/{id}/runs/{runId}/finish | generationState、text、cardPayload，校验租期与持有者，保存并释放生成占位 |
| PUT /api/v2/agent/conversations/{id}/summary | expectedSummaryVersion、throughSeq、summary，按版本更新，压缩位置只能前进 |
| POST /api/v2/agent/conversations/{id}/tasks | clientRequestId、budget、requirements，返回 TaskView |
| GET /api/v2/agent/tasks/{taskId} | 返回 TaskView、当前 PlanView、必要的确认状态及脱敏结果 |
| PATCH /api/v2/agent/tasks/{taskId} | expectedTaskVersion、budget、requirements 的完整替换值，返回新版 TaskView |
| POST /api/v2/agent/tasks/{taskId}/cancel | expectedTaskVersion，明确取消当前任务及其 PENDING 确认，返回 TaskView |
| POST /api/v2/agent/tasks/{taskId}/plans | clientRequestId、expectedTaskVersion、items，返回 PlanView 和更新后的 taskVersion |
| POST /api/v2/agent/tasks/{taskId}/confirmations | expectedTaskVersion、planId、addressId、paymentMethod、remark，返回 ConfirmationView 和新的 taskVersion |
| POST /api/v2/agent/confirmations/{token}/decision | conversationId、approved，单事务返回 EXECUTED 或终态拒绝 |
| GET /api/v2/agent/confirmations/{tokenOrId} | conversationId 查询参数必填，接受原 token 或 confirmationId，只读读取同会话快照结果及关联订单 |
| GET /api/v2/agent/catalog/products | categoryId、productType、keyword、minPrice、maxPrice、inStock、page、size，返回分页候选及属性版本 |
| GET /api/v2/agent/catalog/categories | 分类、属性 schema、schemaVersion 和允许的 productType |
| PUT /api/admin/categories/{id}/attribute-schema | expectedSchemaVersion、attributeSchema，ADMIN 权限，条件更新 |
| PUT /api/admin/products/{id}/attributes | expectedAttributesVersion、attributes，ADMIN 权限，条件更新 |

创建任务、修改需求、保存新方案、确认准备，以及 finish、summary，要求 `X-Agent-Run-Id` 和 `X-Agent-Run-Owner`，并验证所属会话的有效生成租期；会话空闲时也不能放行迟到写入。用户点击确认、归档及取消任务通过专用直接动作接口处理。取消任务未带 run 头时仅按当前用户、会话、任务和版本授权；携带任一 run 头时必须校验有效租期，禁止将旧头降级为直接动作。方案同请求幂等重放仅返回原记录，不新增数据、不恢复旧指针，允许先于租期检查返回。确认准备在聊天生成期间执行。通过后端测试调用 run 创建接口取得持有者。

会话创建采用请求传入 `clientRequestId` 作为新会话 UUID，后端验证 UUID 和当前用户。该 ID 已存在且属于同一用户时返回原会话，属于其他用户时 404，不重新分配或覆盖；同 ID 的重放保持原标题。前端仍由 Agent 代理创建资源。

run 重放时比较用户文本的规范摘要，相同请求返回原状态，created=false 的调用不开始第二次生成。首次响应丢失而调用方未取得 runOwner 时，等待租期结束后使用新请求继续。租期过后原 run 标为 INTERRUPTED，新 run 接管前原持有者无法再写回。

runId 固定等于该次 ASSISTANT 消息的 om_messages.id，active_run_id 保存此 ID。接管按 active_run_id、conversation_id 和 role=ASSISTANT 精确定位旧消息，以 PENDING 条件更新为 INTERRUPTED；关联缺失或角色错误时返回 INTERNAL_ERROR 并记录安全的关联异常，避免修改其他消息。

created=false 返回相同 runId、userMessageId、assistantMessageId 和 generationState。仅当该 run 仍是会话 active_run_id 时返回其 leaseExpiresAt，否则该字段为 NULL。runOwner 仅首次 created=true 返回。重放已完成 run 可同时读取原消息结果，当前新 run 的租期不得混入旧 run 响应。

finish 接受 COMPLETED、FAILED、INTERRUPTED 三种终态，验证有效持有者后保存并清除活动租期。重复 finish 返回 RUN_LEASE_LOST，调用方读取原消息确认已保存结果。

## 7. 核心 DTO

| DTO | 字段 |
| --- | --- |
| ConversationView | id、title、status、activeTaskId、createdAt、updatedAt |
| MessageView | id、seq、requestId、role、text、cardPayload、payloadVersion、generationState、createdAt |
| TaskView | id、conversationId、version、status、budget、requirements、currentPlanId、activeConfirmationId、orderSummary |
| PlanCreate | clientRequestId、expectedTaskVersion、items[{productId,requirementAllocations[{requirementId,quantity}]}]、可选 searchSummary |
| PlanView | id、taskId、planVersion、taskVersion、isCurrent、invalidationCode、items、totalAmount、budget、validation |
| PlanItemView | productId、name、imageUrl、categoryId、quantity、unitPrice、lineAmount、attributes、requirementAllocations |
| ConfirmationView | id、token、conversationId、taskId、planId、taskVersion、status、expiresAt、items、totalAmount、shippingSummary、paymentMethod、remark |
| DecisionView | status、conversationId、taskId、planId、orderSummary、errorCode、message |
| OrderSummary | orderId、orderNo、status、paymentStatus、totalAmount；按当前用户核实订单后返回 |

runOwner 仅首次内部 run 响应返回。token 只向所属用户的确认交互返回，卡片持久化保存 confirmationId，历史恢复时以该 ID 调用只读确认接口取得当前 ConfirmationView。按 ID 读取仍须用户 JWT、服务凭证及会话归属校验；批准接口仍只接受原 token。确认 token 为 `om2_` 加 32 字节安全随机数的 base64url，共 47 字符，服务端保存并限制访问。

searchSummary 为 `{searchComplete,requirements:[{requirementId,returnedCount,retainedCount,truncated}]}`。它属于 Agent 上报的检索范围说明。validationSnapshot 固定包含 schemaVersion、Java 计算的 hardConstraints 和 compatibilityChecks，以及标记为 AGENT_REPORTED 的 searchSummary，避免把检索说明当成业务核验结果。

确认的 paymentMethod 首版仅接受 DEMO，remark 可空且最多 500 字符，空字符串和 NULL 统一按空备注处理。地址原文由 Java 保存，shippingSummary 只返回姓名、电话及地址的脱敏展示。

## 8. 确认与下单事务

### 8.1 任务与方案修改

Java 新增 v2 写事务统一按用户行、会话行、任务行、确认行、地址行、分类 ID 升序、商品 ID 升序取锁，只取得当前操作需要的行。这个短事务的用户行锁与旧幂等下单顺序一致。模型计算和网络调用在锁外。

任务更新验证 expectedTaskVersion，替换预算及需求，递增 version，清空当前方案及确认指针，把原 PENDING 快照标记 INVALIDATED。完成或取消任务返回 TASK_CLOSED。

方案创建先检查创建请求幂等，再检查版本和 run 租期，校验分配、属性和预算，从数据库取得权威价格及属性版本保存方案。分配 nextPlanVersion 后递增任务版本并替换当前指针。旧方案内容保留，旧 PENDING 确认失效。重放一个旧方案请求不会恢复其当前指针。

2026-11-19 B 批验收补充：允许一个需求分配到多个商品，单方案最多 48 种商品，每个商品聚合数量不超过 99；兼容规则引用的两个需求各自只允许对应一个商品，否则返回 CONSTRAINT_VIOLATED。保存方案在分类升序锁和商品升序锁下复核当前 schema、硬约束、聚合库存及金额；库存检查不预占或扣减，C 批准备确认及下单仍须重新检查。生成新版把旧方案仅标记 invalidatedAt + SUPERSEDED；改需求标记 REQUIREMENTS_CHANGED，业务快照内容保持不变。新版方案还要关闭全部旧 PENDING 确认并清空 activeConfirmationId。

普通商品编辑同样按旧/新分类 ID 升序 → 商品行锁读取最新数据，避免同分类编辑覆盖管理员并发更新的属性；换分类后清空属性并递增版本。加锁前仅投影归属 ID，不预读实体。

### 8.2 准备确认

验证当前方案及任务版本，复查商品价格、状态、属性版本和数量，取得当前用户地址并计算规范化地址摘要，保存地址及报价快照。库存的暂时读取用于提示，最终仍在下单事务检查。

同一任务重新准备确认时，旧 PENDING 快照先失效，再生成新 token，递增任务版本，把新的 boundTaskVersion 和 activeConfirmationId 一起保存。purchaseIntentKey 保持原值。支付方式或地址变化按该流程重新确认。

确认准备发现价格或属性版本变化时，当前方案失效，任务进入 READY_TO_PLAN，返回 409 及明确原因。拒绝结果和任务更新通过正常业务 Outcome 返回，使事务提交这些状态。

### 8.3 批准或放弃

1. 验证服务身份、用户、会话和 token 完整关联，再获取规定顺序的数据库锁。
2. EXECUTED 直接返回保存的原订单结果，CANCELLED、EXPIRED、INVALIDATED、REJECTED 返回对应终态。
3. PENDING 必须是任务当前确认，方案仍为当前且有效，boundTaskVersion 与当前任务 version 一致，尚未过期。
4. approved=false 时将当前确认标为 CANCELLED 并清空活动确认，任务保留 PLAN_READY，允许用户稍后显式准备新确认。
5. approved=true 时先按稳定意图锁读已有订单；使用与旧订单服务一致的规范化 requestHash 核对地址 ID、支付方式、备注、商品及数量，并核对历史收货信息、整单金额、逐项单价和行金额。一致才恢复原订单，冲突返回 INTENT_CONFLICT；已提交结果的恢复不再受之后的库存、价格或地址变化阻断。
6. 没有原订单时锁定当前地址，检查归属和摘要，按方案的分类 ID 升序和商品 ID 升序取锁，验证商品仍属于快照分类，再验证价格、属性及 schema 版本、上架及分类状态、聚合库存、所有约束和总价。取得这些锁后必须刷新当前时间再次检查确认有效期，不能复用等待锁前的 now。准备确认同样在等待锁后复查 run 租期，并以复查后的时间起算确认有效期。
7. 复用现有订单构建和库存逻辑，使用内部生成的 purchaseIntentKey，创建一笔订单并移除相应购物车商品。
8. 在同一事务把确认标为 EXECUTED、关联订单及最小结果，把任务标为 COMPLETED 并关联订单，递增任务版本，然后提交。

新稳定意图采用 `om2_` 加 24 字节安全随机数的小写十六进制，共 52 字符，匹配原 idempotencyKey 长度及字符要求并避开旧订单索引大小写排序的差异，始终由 Java 生成。旧公开 `/api/orders` 对 `om2_` 前缀（包含大小写变体）的客户端输入返回 400，`data.errorCode=RESERVED_INTENT_KEY`；其他旧业务错误保持原有响应。v2 服务内部调用既有订单逻辑时使用该前缀。

业务拒绝在库存或订单写入前完成，返回类型化 Outcome，按规则保存 INVALIDATED 或 REJECTED 及任务状态。商品锁持有后才调用现有订单方法，避免重复检查期间数据变化。

意外异常、死锁、数据库中断或持久化错误让整个事务回滚，确认保留先前的 PENDING 状态。不要在被代理的事务方法抛出 RuntimeException 后捕获并假定失败记录能提交；复用现有类级事务时需验证传播和 rollback-only 行为。[Spring 事务回滚说明](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/rolling-back.html)

### 8.4 结果未知与重启

客户端超时只查询原 token。GET 返回已提交确认状态并核对 OrderSummary。PENDING 说明尚未取得已提交的最终结果，原事务可能仍在运行，前端保持待核实提示。

GET 用短事务按用户、会话、任务、确认顺序取得当前行锁，读取最新已提交结果，过程无业务写入。锁冲突返回可重试的查询错误，界面保持待核实。读取到 PENDING 且已过期时可返回派生 EXPIRED，后续批准或维护事务再持久化过期状态；此时原下单事务已结束。EXECUTED 优先返回原订单标识及实时核实的订单状态，保存的 resultPayload 表示创建时回执。

明确终态后展示对应结果。PENDING 且仍有效时，用户可显式再次确认，使用相同 token 和稳定意图，数据库锁及唯一约束保证并发收敛。HTTP 层继续保持业务写请求不自动重试。

首次放弃及重复放弃返回 200、CANCELLED；批准成功及 EXECUTED 重放返回 200。对已取消确认再次批准、过期、失效及业务拒绝返回 409 和对应 errorCode，结果已提交后再映射 HTTP。终态 CANCELLED 使用 CONFIRMATION_CANCELLED。

Java 在提交前崩溃时订单、库存和执行结果一起回滚；提交后崩溃时三者一起保留。Agent 无需重放整个工具链。确认过期且未成功时返回 EXPIRED，已成功确认始终可读取原结果。

## 9. 状态表

| 对象 | 状态与转移 |
| --- | --- |
| 会话 | ACTIVE → ARCHIVED；归档后的新生成及任务修改拒绝 |
| 任务 | NEEDS_INPUT → READY_TO_PLAN → PLAN_READY → COMPLETED；未完成任务可 CANCELLED；改需求或失效方案回到 READY_TO_PLAN |
| 确认 | PENDING → EXECUTED、CANCELLED、EXPIRED、INVALIDATED、REJECTED，各终态保持终态 |
| 消息 | 用户为 COMPLETED；助手 PENDING → COMPLETED、FAILED、INTERRUPTED |
| 界面 | submitting、unknown 等由在途请求及核实结果派生，持久化业务状态来自上表 |

报价或属性变化把确认 INVALIDATED，任务回到 READY_TO_PLAN。缺货、下架、地址改变等导致旧快照失效，也回到 READY_TO_PLAN；即使商品可保持，重新准备必须重新核实。验证输入错误在写事务前拒绝，快照保持原状态。放弃只取消当次确认，归档取消未完成任务。

任务 COMPLETED 表示已创建订单。支付、取消和配送继续读取原订单状态，订单取消后该任务仍保留创建成功记录，再次购买建立新任务。

归档按相同锁顺序等待当前短事务完成，取消未执行确认及未完成任务，标记会话并使 run 租期失效，保留已生成订单。归档消息默认保留 30 天后清理，未归档历史按用户管理保存。清理先确认归档且无有效 run，通过外键删除关联新数据，原订单及幂等键继续保留。

## 10. 错误与并发响应

错误沿用 ApiResponse，data 放 `{errorCode,retryable,taskVersion,confirmationStatus}` 中适用字段。消费者 message 使用现有话术风格。errorCode 供程序判断，业务写入均 retryable=false，查询可以按读预算重试。

| HTTP | errorCode 与用途 |
| --- | --- |
| 400 | INVALID_ARGUMENT、ATTRIBUTE_UNKNOWN、UNSUPPORTED_CONSTRAINT、AMOUNT_OUT_OF_RANGE、BUDGET_EXCEEDED、CONSTRAINT_VIOLATED、RESERVED_INTENT_KEY |
| 401 | AUTH_REQUIRED；当前 JWT 过滤器不保留过期原因，v2 暂不区分 AUTH_EXPIRED |
| 403 | SERVICE_AUTH_INVALID、ADMIN_REQUIRED、ACCOUNT_DISABLED |
| 404 | RESOURCE_NOT_FOUND，包含跨账号及 token 不存在 |
| 409 | TASK_VERSION_CONFLICT、VERSION_CONFLICT（管理员属性/schema 条件更新）、REQUEST_ID_CONFLICT、RUN_BUSY、RUN_LEASE_LOST、CONVERSATION_ARCHIVED、SUMMARY_VERSION_CONFLICT、ACTIVE_TASK_EXISTS、TASK_NEEDS_INPUT、TASK_CLOSED、PLAN_STALE、PRICE_CHANGED、STOCK_CHANGED、ADDRESS_CHANGED、INTENT_CONFLICT、CONFIRMATION_CANCELLED、CONFIRMATION_EXPIRED、CONFIRMATION_INVALIDATED、LOCK_CONFLICT |
| 429 | RESOURCE_LIMIT、RATE_LIMITED |
| 503 | SERVICE_AUTH_UNCONFIGURED、STATE_PROTECTION_UNAVAILABLE |
| 500 | INTERNAL_ERROR，输出最小错误及 traceId，调用方核实原 token |

新专用异常处理限制在 v2 控制器范围，业务 Outcome 提交后由控制器映射 HTTP，旧 GlobalExceptionHandler 保持既有行为。

A 批可给 ApiResponse 增加携带 data 的 fail 重载，用于 v2 错误数据；原重载和旧调用结果保持兼容。专用 ControllerAdvice 明确限定 v2 控制器，错误体逐字段序列化。

确认校验的具体拒绝原因保存在 errorCode。分类、属性及版本变化统一使用 PLAN_STALE，商品不足用 STOCK_CHANGED，地址缺失或内容变化用 ADDRESS_CHANGED。锁冲突为 LOCK_CONFLICT，无法判定写结果时调用方继续核实。GET 查询的锁冲突可标记 retryable=true，批准请求仍为 false。

事务采用带锁的当前读取和唯一约束，更新时显式验证 expectedVersion。JPA 映射采用服务层显式版本递增及条件更新，数据库行锁内比对，避免再叠加会产生不同版本值的隐式写法。

## 11. 生成、摘要与 Redis

run 开始时在短事务锁定会话，验证当前无有效 run，为用户和助手分配连续 seq，写两条消息并记录 owner 哈希及租期。事务提交后开始模型工作。finish 只允许匹配 runId、owner、有效租期和 ACTIVE 会话的调用，成功或失败后释放占位。

租期过后，接管者原子把旧助手消息标为 INTERRUPTED，再创建新 run。旧进程恢复后，所有带 run 的任务写入及 finish 都因租期或持有者不匹配而拒绝。确认执行是独立用户动作，仍按任务版本和事务锁收敛。

摘要只覆盖已完成消息，throughSeq 单调前进。CAS 更新失败时重新读取，近期追加消息保持原始记录。摘要包含已核实操作，完整任务及当前方案独立注入模型。上下文默认取最近 12 条，并设置可配置预算，模型供应商的 token 估算方式及实际超限处理在第三层验证。

summary 在当前 run 的 finish 前调用，throughSeq 必须超过已压缩位置且位于当前 USER 消息之前，覆盖此前已闭合的消息区间。当前助手占位保持 PENDING。摘要失败或跳过时仍继续 finish，下一次 run 可重试压缩历史；finish 后摘要写入按 RUN_LEASE_LOST 拒绝。

Redis key 使用 v2 命名空间及 userId、conversationId，锁主体稳定，TTL 默认 90 秒，随机 owner 加原子比较释放。缓存 TTL 默认 1800 秒，带 lastSeq、summaryVersion 和 taskVersion；每次运行读权威元数据后校验缓存版本。

目标 Redis 选用包含 JSON 和 Search 能力的 Redis 8 单实例，第三层锁定经过测试的镜像版本及 digest。现有 LangGraph Redis saver 依赖 RedisJSON 和 RediSearch，部署时验证 JSON.SET、FT._LIST 及 saver.setup，而后运行重启测试。[LangGraph Redis 官方依赖说明](https://github.com/redis-developer/langgraph-redis#redis-modules-requirements)

默认 AOF everysec、独立卷、maxmemory 256 MiB、noeviction、客户端连接超时 3 秒。缓存按 TTL 和每会话条数限额管理；内存不足返回明确错误。Redis 故障时历史及任务读取回 MySQL，依赖运行协调和模型额度的聊天入口返回 503。

v2 按钮确认和结果查询可直接由 Java 的事务及归属校验保护，Redis 故障时继续可用。Agent 先验证 om2_ 命名空间并进入该分支，旧确认路径继续原互斥机制。Redis 检查点初始化失败时保留这些代理路由，健康接口新增 chat_ready、history_ready、confirmation_ready 能力字段，v2 页面按能力显示状态。相关代理入口的限流采用有界本机降级，模型额度保护失效时停止新模型执行。

旧 SQLite 和 Redis 操作日志保持旧命名空间及当前清理机制，v2 的 om2_ token 只进入 Java 路径。当前 v1 支付、取消、购物车等继续沿用原有可靠性边界。

## 12. Agent 与前端兼容接口

新增公共 `/v2/conversations`、`/v2/conversations/{id}`、`/v2/conversations/{id}/messages`、`/v2/conversations/{id}/archive`、`/v2/tasks/{id}`，使用当前有效 JWT，映射 Java 对应资源。公共接口使用 snake_case。

现有 ChatRequest 增加可选 conversation_id 和 client_request_id，出现 conversation_id 时二者均必填，session_id 必须等于 conversation_id。该分支验证服务端已存在且属于账号的会话；旧请求保持现有行为。

现有 ChatResponse 保留 answer、tool_calls、confirmation、data、reference，新增可选 conversation_id、message_id、task_id、task_version、plan_id 及 plan。v2 结构化方案在 plan 字段提供，既有 data 语义保持。SSE result 复用同一结构，进度事件携带 runId。

`/confirm` 和 `/operations/{token}` 对完整匹配 `^om2_[A-Za-z0-9_-]{43}$` 的 token 代理 Java v2，Java 回执决定状态。旧 token 继续原处理，避免旧随机 token 偶然同前缀时误路由。不存在的 v2 token 直接按新接口返回错误。Java 的终态拒绝映射前端 failed 或 cancelled，网络或结果尚不确定映射 unknown，error_code 保存真实原因。

Java 枚举大写，旧 ConfirmResponse 的状态值继续小写。映射为 EXECUTED → executed、CANCELLED → cancelled、EXPIRED/INVALIDATED/REJECTED → failed；结果查询仍为 PENDING 时映射 unknown 并保留原 token，用户可核实或显式再确认。v2 新资源的领域枚举保留大写。公共操作查询传入的 session_id 必须作为 Java 的 conversationId 校验。

商品工具保留原 search_products 的列表返回，新增 search_product_candidates 用于 v2 分页和属性，复用当前 HTTP 客户端及读重试。v2 准备下单工具接收任务、方案及地址等标识，Java 生成报价快照。模型工具参数包含已获授权的需求，批准事件只由按钮或通过现有当前消息授权校验的文字确认产生。

历史卡片保存 schemaVersion、type、taskId、planId、confirmationId、必要展示字段。token、地址原文、内部服务凭证及执行权限字段排除。恢复时按 ID 和归属读取当前状态并水合卡片。

cardPayload 根结构为 `{schemaVersion:1,cards:[],toolCalls:[],reference:null}`。cards 最多 20 个，type 限定 product、cart、order、selection_plan、confirmation、operation_result。每个类型使用明确 DTO，toolCalls 保存 name、outcome 及安全摘要。模型输出先经过白名单和类型校验，卡片的业务成功状态由 Java 结果确定。公共任务读取可包含其当前 ConfirmationView，消息正文保持原始时点的展示快照。

2026-11-19 A 批验收补充：`schemaVersion` 必须为整数 1，其他根字段可省略或为 NULL；不允许未知根键、卡片字段、工具记录字段及引用字段。卡片允许仅带 type 作为空展示占位；非空展示字段按下表类型检查。金额是字符串，数量为整数，业务 ID 为整数，taskId/planId/confirmationId 为 UUID 字符串。拒绝字符串与数字的隐式互转。以下均为历史展示快照，不作为订单、确认或执行权限的依据；恢复时按 ID 查询真实业务状态。

| type / 对象 | type 之外允许的字段 |
| --- | --- |
| product | productId、name、price、availability |
| cart | cartItemId、productId、name、quantity、unitPrice、totalAmount |
| order | orderId、orderNo、status、totalAmount |
| selection_plan | taskId、planId、title、totalAmount |
| confirmation | taskId、planId、confirmationId、description、status |
| operation_result | taskId、planId、confirmationId、orderId、status、message |
| toolCalls 每项 | name、outcome、summary（均为字符串；不存 arguments 或原始工具结果） |
| reference | type、value、source（均为字符串） |

对应 `CardPayloadDtos`；后续确需新增展示字段时先更新此表与 DTO，不接收任意嵌套业务对象。v2 请求体在 JSON 反序列化前检查实际字节数（覆盖 chunked），最多读取 256 KiB 加一个探测字节；请求 record 递归检查根字段、嵌套 DTO 和集合元素的字段白名单及标量类型，Map 内结构交给相应业务 schema 校验。方案项伪造价格字段必须返回 400。此规则只作用于 v2 控制器包，旧接口保持原有兼容行为。

新 token 是快照定位及校验标识，操作同时要求有效 JWT、用户归属和完整绑定。Java、Uvicorn、HTTP 客户端错误及审计日志对 om2_ token 和内部 runOwner 做脱敏，公开代理不把内部服务头转发给浏览器。

## 13. 演示数据与验收输入

现有商品 2 Smartphone X 为 2999.00，商品 1 Wireless Headphones 为 799.00，两者合计 3798.00，4000 元方案可行。3000 元预算对该组合不足，需要更便宜候选。

第二层提供独立演示数据脚本，为现有 10 件演示商品设置明确的 product_type 及少量人工定义的演示属性。仅在 ID 和名称均匹配仓库种子时更新，其他数据保持原值。数据脚本可显式执行且幂等，schema 迁移保持原业务数据。

该脚本仅初始化 JSON 为 NULL 且版本为 0 的数据，既有人工 schema/属性保留；分类还要名称匹配，商品需仍属于预期分类且 schema 与演示配置兼容。重复运行可跳过同值数据，不覆盖人工更新；固定演示 ID 冲突时整批失败并回滚，不能跳过冲突后提交其他初始化。

可增加演示商品 101 Smartphone Lite（1999.00）、102 Bluetooth Earbuds（299.00）、103 USB-C Charger（89.00）、104 Wireless Keyboard（129.00）、105 Wireless Mouse（99.00）。固定 ID 已被其他数据占用则报冲突，脚本不覆盖。属性明确标为演示配置，价格与库存以实际初始化结果为准。

验收输入至少包括电子设备预算调整、家居杯具加水壶、运动垫加哑铃，以及跨大类组合。硬约束失败使用 wireless=false、属性未知、接口不匹配；重复商品分配验证聚合库存和 99 上限。

## 14. 迁移、兼容和备份

第二层把参考 SQL 分成 V3 属性、V4 会话消息、V5 任务方案确认三个新 Flyway 文件。V1 和 V2 的内容及校验和保持。部署前对目标库做一致性备份，并在独立库恢复验证。

MySQL DDL 存在隐式提交，迁移失败后的处理采用明确的修复迁移或经过验证的备份恢复。逐段验证新库和已有 V2 数据库，记录部分失败后的恢复方式。[MySQL DDL 提交说明](https://dev.mysql.com/doc/refman/8.0/en/implicit-commit.html)

v1 历史上下文仍是短期状态，新建 v2 会话从新的持久化入口开始。已有 SQLite 操作记录及旧确认 token 继续查询和执行原流程，v2 数据按明确协议建立，迁移旧操作日志留在单独兼容任务。

新增外键与旧软删除、用户管理和订单接口一起回归。归档清理保留原订单；历史 token 对应记录被清理后返回不存在，旧意图唯一键保留。

## 15. 第二层验收清单

| 编号 | 必须提供的证据 |
| --- | --- |
| J01 | V3/V4/V5 在已有 V2 库和新初始化库迁移成功，旧数据及 V1/V2 checksum 保留 |
| J02 | 服务凭证缺失、错误、用户 JWT 失效、跨账号及关联对象混用均拒绝 |
| J03 | run 并发仅一方 created，序号唯一，重复请求内容冲突及旧 owner 写入拒绝 |
| J04 | 任务和方案版本 CAS、重放旧方案不恢复当前指针、改版与确认并发合法收敛 |
| J05 | Java 独立重算金额和约束，拒绝伪造价格、属性未知、数量分配不一致及超预算 |
| J06 | 地址修改或删除、价格变化、属性版本变化、下架、分类停用、缺货均拒绝旧确认 |
| J07 | 同 token 并发、同任务不同 token 及旧公开接口使用 om2_ 意图，无法产生重复任务订单 |
| J08 | 多商品后项失败、创建订单后抛异常、事务提交前进程终止，订单库存和执行结果一致 |
| J09 | 提交成功后丢回执或终止进程，GET 原 token 恢复同一订单，确认过期保持失效 |
| J10 | 正常放弃、归档、归档清理、重新登录恢复历史，以及旧 v1 核心测试兼容 |

普通单测和接口测试覆盖校验，事务、锁、回滚和幂等使用真实 MySQL。第二层可用 HTTP 客户端或测试取得 runOwner 和执行接口，模型及页面在各自层接入。实际并发和崩溃用例需核对数据库及进程边界，Mock 证据单独标记。

## 16. 第一层验证记录

2026-11-19 在 MySQL 8.0.46 独立 `ordermate_design_` 临时库执行 V1/V2 及参考 DDL，6 张新表及分类、商品字段创建成功。10 项结构和约束检查通过，覆盖跨账号关联、必需预算、成功订单关联、方案版本唯一、数量、商品聚合唯一、确认 token 唯一及未知预算草稿。

另以已有商品和订单的 V2 夹具执行参考 DDL，商品价格和库存、旧订单意图及摘要保持，新增属性默认为 NULL 和版本 0。临时库均清理，开发库保持 V2，业务实现及原迁移文件保持原状态。

本轮验证为设计、DDL 及数据库约束。Java 服务鉴权、接口、并发、事务和故障恢复均由第二层实现后按 J01—J10 验收，原业务测试的日期和成绩保留原记录。
