# OrderMate 2.0 第二层 C 实施与验收记录

日期：2026-11-19。实施者 DeepSeek。范围按 [实施入口](OrderMate2.0-DeepSeek实施入口.md) 第 3 节「C 批当前执行要求」执行：确认准备、单事务下单、结果核实、om2_ 保留意图保护与归档物理清理。未修改 V1—V5 迁移，未实现 Agent/Vue/Redis。

## 1. 本批交付

| 类别 | 文件 |
| --- | --- |
| 契约 | `dto/v2/ConfirmationDtos.java`（准备请求、决定请求、ConfirmationView、DecisionView、ResultView、脱敏 ShippingSummary） |
| 服务 | `service/v2/AgentConfirmationService.java`（prepare / decide / get）、`ArchiveCleanupService.java`、`V2Outcome.java`（业务 Outcome） |
| 快照工具 | `service/v2/ConfirmationSnapshots.java`（token、地址规范化摘要、脱敏展示、快照摘要） |
| 接口 | `controller/v2/AgentConfirmationController.java`（3 个端点） |
| 仓储 | `OmPurchaseConfirmationRepository`（`findByIdForUpdate`、`findIdentityByToken` 投影）、`AddressRepository.findByIdForUpdate`、`OmConversationRepository`（`findPurgeableIds` / `deleteByIds`） |
| 调度 | `scheduler/ArchiveCleanupScheduler.java`（默认每天一轮，单轮最多 10 批） |
| 配置 | `agent.confirmation-ttl-seconds=180`、`agent.archive-retention-days=30`、`agent.archive-cleanup.*`；`AgentProperties` 同步 |
| 兼容改动 | `OrderController` 公开下单入口拒绝 `om2_` 意图；`V2Mapper.toTaskView` 增加订单摘要重载；`AgentTaskService.detail` 返回实时订单摘要；`TaskDtos` 注释更新 |
| 测试 | `ConfirmationSnapshotsTest`（4 项单测）、`LocalV2ConfirmationFlowTest`（13 项真实 MySQL） |
| 脚本 | `scripts/check-v2-confirmation-api.py`（16 项 HTTP 验收，凭证只从 .env/环境读取，不打印） |

## 2. 接口与实现要点

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v2/agent/tasks/{taskId}/confirmations` | 要求有效 run 头；校验任务版本、当前方案、地址归属；保存权威报价与地址快照；失效旧 PENDING；递增任务版本并生成新 token |
| POST | `/api/v2/agent/confirmations/{token}/decision` | `approved=false` 取消；`approved=true` 单事务下单；终态直接返回或映射 409 |
| GET | `/api/v2/agent/confirmations/{token}?conversationId=` | 只读核实；PENDING 且已过期时派生 EXPIRED，不改写数据库 |

关键规则（与设计逐条对应）：

- **锁顺序**：用户行 → 会话行 → 任务行 → 确认行 → 地址行 → 分类 ID 升序 → 商品 ID 升序；取完锁后再检查有效期。
- **准备确认**：`paymentMethod` 仅 `DEMO`；备注去空白、空串按空；`purchaseIntentKey` 保持任务原值；`boundTaskVersion` 绑定递增后的任务版本；`snapshotHash` 绑定账号、会话、任务、方案、商品价格与数量、地址摘要、支付方式与备注。
- **复核**：价格、商品/分类状态、`attributesVersion`、分类 `attributeSchemaVersion`、聚合库存、硬约束、兼容规则全部在当前数据库值上重算；总额由 Java 重算并与快照比较。
- **失效**：价格、属性、schema、下架、分类停用、地址变化把确认置 `INVALIDATED`、方案写 `invalidated_at` 与原因、任务回 `READY_TO_PLAN` 并递增版本；库存不足同样使确认 INVALIDATED 且整单不写入。
- **下单**：复用既有 `OrderService.createOrder`（含用户行锁、商品升序锁、库存扣减、购物车清理），订单、库存、购物车、确认 `EXECUTED`、任务 `COMPLETED` 与结果在同一事务提交。
- **稳定意图**：批准前按 `(user_id, purchase_intent_key)` 查订单；存在且商品与数量一致时按原订单恢复为 EXECUTED，不一致返回 `INTENT_CONFLICT`。
- **公开入口保护**：`OrderController` 对 `om2_` 前缀返回 400；服务内部受信路径继续使用任务的稳定键。
- **业务拒绝与异常**：拒绝通过 `V2Outcome` 在事务内提交状态后由控制器映射 HTTP；意外异常整单回滚，确认保持 PENDING。
- **归档清理**：只删除 `ARCHIVED`、`archived_at` 超过 30 天且 `active_run_id` 为空的会话；消息、任务、方案、方案项、确认由外键级联删除，原订单与幂等键保留。

## 3. 实际验证

| 命令 | 结果 |
| --- | --- |
| `scripts\run-engineering-mysql-check.py`（Java 17，独立临时库） | **155 项，0 失败，0 错误，0 跳过** |
| `.\.mvnw.cmd -o test`（未开 MySQL 开关） | 155 项，0 失败，**44 跳过**（111 项实际通过）：`LocalMysqlEngineeringTest` 4、`FlywayMigrationContainerTest` 1、`LocalV2ConversationFlowTest` 7、`LocalV2MigrationUpgradeTest` 2、`LocalV2SelectionFlowTest` 17、`LocalV2ConfirmationFlowTest` 13，均由环境开关或 Docker 探测决定 |
| `scripts\check-v2-confirmation-api.py`（临时库 + dev profile） | **16 项通过，0 失败** |
| `scripts\check-v2-agent-api.py`（同一临时库回归 A/B） | **48 项通过，0 失败** |
| dev profile 启动 | Flyway 在空库应用 V1—V5，`ddl-auto=validate` 通过，`Started ... in 7.0s` |

逐项对应：

| 编号 | 本批证据 |
| --- | --- |
| J06 | `priceChangeInvalidatesConfirmationBeforeOrder`（价格→`PRICE_CHANGED`）、`attributeVersionChangeInvalidatesConfirmation`（→`PLAN_STALE`）、`addressChangeInvalidatesConfirmation`（→`ADDRESS_CHANGED`）、`insufficientStockRejectsWholeOrderWithoutPartialDeduction`（→`STOCK_CHANGED`） |
| J07 | `concurrentApprovalProducesExactlyOneOrder`（双线程同 token，恰一订单、库存只扣一次）、`approveCreatesSingleOrderAndReplaysCommittedResult`（重复批准返回同一订单）、`publicOrderEntryRejectsReservedIntentKey`、`crossAccountTokenIsHidden`；HTTP 侧同 token 重放与跨账号 404 |
| J08 | 两件商品方案中后项库存为 0：返回 `STOCK_CHANGED`，首件库存与销量不变，无订单、无确认 EXECUTED |
| J09 | 批准后按原 token `GET` 返回同一订单；确认过期后批准返回 `CONFIRMATION_EXPIRED` 且状态落库；PENDING 过期的 GET 只派生 EXPIRED 不改写 |
| J10 | `archiveCancelsPendingConfirmation`（归档→`CONFIRMATION_CANCELLED`）、`purgeDeletesArchivedConversationAfterRetentionAndKeepsOrder`（31 天后删除会话/消息/任务/方案/确认，订单与幂等键保留，未满 30 天不清理） |
| J04（补充） | `requirementChangeBeforeApprovalConvergesToInvalidated`：改需求后旧确认 INVALIDATED、任务回 `READY_TO_PLAN`、不产生订单 |
| J01/J02 | 沿用 A/B 证据；本轮 155 项回归包含 V1—V5 迁移与容器迁移测试 |

## 4. 与设计的偏差和新增契约

1. **无新增错误码**。全部复用设计表：`PRICE_CHANGED`、`STOCK_CHANGED`、`ADDRESS_CHANGED`、`PLAN_STALE`、`INTENT_CONFLICT`、`CONFIRMATION_CANCELLED/EXPIRED/INVALIDATED`、`RUN_LEASE_LOST`。
2. **任务终态时的拒绝只收敛确认**。`TASK_CLOSED` 分支把当次确认置 `REJECTED`，不再改动任务状态或版本，避免破坏 `ck_om_task_completed`（完成态必须有订单）。原实现会把它改回 `READY_TO_PLAN` 并触发检查约束，已修复。
3. **批准成功后清空 `activeConfirmationId`**。终态确认通过原 token 读取，`TaskView` 只保留 `orderSummary`；这样"活动确认"语义不会指向终态记录。
4. **放弃确认不改任务版本**（按设计保留 `PLAN_READY`），重新准备确认时再递增。
5. **库存不足选择 `INVALIDATED` 而非 `REJECTED`**。设计允许两者；选择 INVALIDATED 使方案同时失效，用户重新生成方案后即可再确认，不需要额外的状态解释。
6. **`TaskView.orderSummary` 在任务完成后返回实时订单摘要**（B 批该字段恒为 null）。任务详情是解释结果的入口，订单状态以订单表实时值为准。
7. **归档清理用 JPQL 分批查询 + 批量删除**，级联依赖 V4/V5 的 `ON DELETE CASCADE`；单轮 10 批、每批 100 个会话，避免长事务。
8. **测试基座**：`LocalV2ConfirmationFlowTest` 使用全上下文 `@SpringBootTest` + 独立临时库。Codex 已统一为严格 `ordermate_check_<32位随机十六进制>` 名称，只在开关启用时创建全新库，不复用已有库，仅清理本类实际创建的库。
9. **加锁前只读投影**：按 token 查归属使用 `findIdentityByToken`，避免实体进入一级缓存后 `findByIdForUpdate` 返回旧快照（本轮并发用例曾因此读到 PENDING，已修复）。与 B 批任务的 `findConversationId` 投影同一类问题。

## 5. 状态变化与影响

- 未修改开发库 `ecommerce_db` 的数据与 V1—V5 迁移；联调使用独立临时库 `ordermate_http_c`，验证后已删除。
- HTTP 验收产生的账号、会话、订单都在临时库内，随库删除。
- 既有订单接口只增加 `om2_` 前缀拒绝，其余行为不变；48 项 A/B HTTP 回归全部通过。

## 6. 第三层接入点

- 准备确认：`POST /api/v2/agent/tasks/{taskId}/confirmations`，必须带 `Authorization`、`X-Agent-Service-Token`、`X-Agent-Run-Id`、`X-Agent-Run-Owner`，请求体 `expectedTaskVersion` / `planId` / `addressId` / `paymentMethod=DEMO` / `remark`。
- 按钮决定：`POST /api/v2/agent/confirmations/{token}/decision`，用户 JWT 与 `X-Agent-Service-Token` 均必需，不依赖生成租期，`conversationId` 必填；浏览器通过 Agent 代理调用，不持有服务凭证。
- 核实与历史恢复：`GET /api/v2/agent/confirmations/{tokenOrId}?conversationId=`，接受原 token 或历史卡片的 confirmationId，只读；同样必须携带用户 JWT 与服务凭证。`PENDING` 表示尚未取得已提交结果，`expired=true` 为派生过期。
- token 只在确认交互中返回；日志、模型上下文与卡片只保存 `confirmationId`。
- 业务拒绝的 HTTP 状态与 `errorCode` 由 Java 决定，Agent 只做映射，不再自行判断成功与否。

## 7. Codex 验收与补改（2026-11-19）

**结论：C 批通过 Codex 技术验收，第二层 Java 的 A/B/C 均已完成，当前供用户验收。第三层尚未开始。**

接受库存变化使用 INVALIDATED、执行后清空 activeConfirmationId、完成任务返回实时订单摘要等取舍，无新增业务错误码。

本轮先用真实代码和 MySQL 复现问题，再补改：

1. **等待锁后的过期保护**：原实现复用等待前 now，会在确认过期后仍下单。批准在地址/分类/商品锁后刷新时间，过期则提交 EXPIRED、无订单及扣库存；准备确认同样复查 run，并以拿锁后的时间起算 TTL。
2. **稳定意图恢复**：原实现只比较商品及数量，备注不同也能误认；且先检查当前库存，阻断已提交原订单恢复。现先锁读意图订单，用共享 `OrderRequestHashes` 核对完整请求，再复核历史收货信息、总额及逐项报价。一致才恢复原订单；当前库存变动不触发重下单。旧订单幂等摘要的字节规则保持不变。
3. **重复放弃**：同一已 CANCELLED 确认再次 approved=false 返回 200 CANCELLED；再次批准仍返回 409。原实现重复放弃错误返回 409。
4. **保留意图**：公开下单同时拒绝大小写形式 om2_，避免与数据库大小写不敏感的键匹配冲突；拒绝体补齐 `data.errorCode=RESERVED_INTENT_KEY` 和 retryable=false，其他旧业务错误保持原响应。
5. **历史恢复与脱敏**：同一个只读 GET 支持 confirmationId，经过相同用户、会话与服务校验后返回所属确认交互；批准仍需 token。短门牌不再以“原文加星号”冒充脱敏。
6. **真实验证补齐**：原“改需求后批准”是顺序测试，本轮补双线程改版与批准竞争；另在订单/明细保存后的购物车处理处注入异常，确认订单、库存、销量、购物车和确认/任务状态一起回滚。补 schema 变更、下架、分类停用、删除地址四类拒绝。

补改前首轮 163 项执行出现 4 失败、2 错误，准确复现上述时效、恢复、放弃、命名空间及脱敏问题；按 ID 恢复另行复现 404。公开入口结构化错误码再以真实 HTTP 复现 2 项失败。修复后最终结果：

| 验证 | 本轮实际结果 |
| --- | --- |
| `agent-service/.venv/Scripts/python.exe scripts/run-engineering-mysql-check.py`（Java 17） | **168 项，0 失败、0 错误、0 跳过**，包含旧 Java、迁移、真实 MySQL、容器迁移与故障注入 |
| `agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py` | 最新代码构建成功；真实 HTTP **A/B 53 项 + C 23 项通过，0 失败** |
| 同一 HTTP 入口的环境核对 | 唯一临时库 V1—V5 success、dev validate 启动成功；演示脚本连跑两次 schema/属性版本不变，既有商品价格/库存/销量保留 |

本轮临时库和随机端口的 Java 进程均已清理；未修改开发库数据和 V1—V5，未提交、未推送。没有运行 Agent/Vue/真实模型/Redis 新流程，也未做真实进程强杀或网络断流演练；这部分在第三至六层联调时验收，不能把当前证据描述为 2.0 全链路已可用。

## 8. 用户验收入口

在项目根目录运行：

```powershell
agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py
```

脚本自动选用本机 Java 17+、构建最新包，创建唯一临时库和操作系统随机本机端口，使用临时凭证及演示数据验证接口，结束自动清理。凭证沿用工程检查配置，不打印密钥、不修改开发库、不停止已有服务。完整 Java/MySQL 回归仍使用 `scripts/run-engineering-mysql-check.py`。

本轮验收对象为 Java 接口。聊天页的新会话和采购卡片在第三至五层接入后验收。

| 检查项 | 应看到的结果 |
| --- | --- |
| 会话、任务、方案和 run | 当前版本正确，旧 run 不能回写，旧方案重放不恢复当前指针 |
| 确认准备与历史恢复 | 要求有效 run，返回脱敏快照；confirmationId 可恢复所属确认，跨账号 404 |
| 批准、重复批准、原 token 查询 | 只产生同一笔订单，库存仅扣一次，任务 COMPLETED，购物车已购商品移除 |
| 放弃与重复放弃 | 200 CANCELLED，无订单；放弃后再批准 409 |
| 报价、属性、地址、库存与过期 | 拒绝旧确认，保留可判定错误，整单不产生部分写入（真实 MySQL 回归覆盖） |
| 改版竞争、异常回滚和归档清理 | 状态按合法顺序收敛，失败整单回滚；清理保留原订单与意图键（真实 MySQL 回归覆盖） |
