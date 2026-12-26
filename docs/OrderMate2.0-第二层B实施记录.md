# OrderMate 2.0 第二层 B 实施与验收记录

日期：2026-11-19。实施者 DeepSeek，验收方 Codex。范围按 [实施入口](OrderMate2.0-DeepSeek实施入口.md) 第 3 节「B 批当前执行要求」执行，不修改 V1—V4，不提前实现 C 批与 Agent/Vue。

## 1. 本批交付

| 类别 | 文件 |
| --- | --- |
| 迁移 | `db/migration/V5__selection_tasks_and_confirmations.sql`（任务、方案、方案项、确认四表，按参考 DDL） |
| 实体 | `OmSelectionTask`、`OmSelectionPlan`、`OmSelectionPlanItem`、`OmPurchaseConfirmation`；`SelectionTaskStatus`、`ConfirmationStatus` |
| 仓储 | 四个 om_ 仓储；`OmSelectionTaskRepository.findConversationId`（加锁前只取归属，避免陈旧实体）、`findOpenTasksForUpdate`；`CategoryRepository.findByIdForUpdate`、`ProductRepository.findByCategoryId`/`findCategoryIdById` |
| 服务 | `AgentTaskService`、`AgentPlanService`、`AgentCatalogService`、`AdminCatalogService`；`SelectionRequirements`、`AttributeSchemaSupport`、`SelectionMoney`、`SelectionCanonical`、`RunLeaseGuard`、`V2Users` |
| 接口 | `AgentTaskController`、`AgentCatalogController`、`AdminCatalogController`；`TaskDtos`、`PlanDtos`、`CatalogDtos`、`AdminDtos` |
| 兼容改动 | `AgentConversationService.archive` 增加任务取消；`ProductServiceImpl.updateProduct` 换分类清空属性并递增版本；CORS 允许 PATCH |
| 脚本 | `scripts/seed-v2-demo-catalog.py`（显式、幂等演示属性与 101—105 演示商品） |
| 测试 | `SelectionRequirementsTest`、`AttributeSchemaSupportTest`、`LocalV2SelectionFlowTest`；扩展 `LocalV2MigrationUpgradeTest` 到 V5 |

## 2. 实现的接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v2/agent/conversations/{id}/tasks` | clientRequestId 幂等；同会话仅一个未终结任务（ACTIVE_TASK_EXISTS） |
| GET | `/api/v2/agent/tasks/{taskId}` | TaskView + 当前 PlanView + 活动确认摘要 |
| PATCH | `/api/v2/agent/tasks/{taskId}` | 整体替换预算与需求，版本 CAS，清空方案指针并把旧方案标 `REQUIREMENTS_CHANGED` |
| POST | `/api/v2/agent/tasks/{taskId}/cancel` | 取消任务与 PENDING 确认；终态再取消返回 TASK_CLOSED |
| POST | `/api/v2/agent/tasks/{taskId}/plans` | 只收商品与需求分配；Java 重算价格、金额、硬约束、兼容规则与预算 |
| GET | `/api/v2/agent/catalog/products` | 上架商品分页，按价格与 ID 稳定排序，支持 productType/关键词/价格区间/库存过滤 |
| GET | `/api/v2/agent/catalog/categories` | 分类、schema、版本与允许的 productType |
| PUT | `/api/admin/categories/{id}/attribute-schema` | ADMIN，条件更新，校验现有商品属性 |
| PUT | `/api/admin/products/{id}/attributes` | ADMIN，先锁分类再锁商品，条件更新 |

关键规则：

- 任务版本从 0 起，改需求与生成方案各递增 1；`nextPlanVersion` 单调递增，旧方案内容不变，只写 `invalidated_at` 与 `invalidation_code`（`REQUIREMENTS_CHANGED` / `SUPERSEDED`）。
- 方案金额全部来自数据库商品价格：`lineAmount = unitPrice × 分配数量之和`，总价超过预算返回 `BUDGET_EXCEEDED`；单行或总额超出订单列范围返回 `AMOUNT_OUT_OF_RANGE`。
- 硬约束按分类 schema 求值，支持 boolean/integer/decimal/enum/bounded_string；`decimal` 只接受十进制字符串，杜绝字符串与数字隐式转换。
- 兼容规则 `CHARGING_CONNECTOR_MATCH` 对照 `charging_port` 与 `connector_type`；被引用需求拆成多个商品时无法判定，直接拒绝。
- 归档沿用同一入口：取消未完成任务、关闭 PENDING 确认、清除 run 租期；物理清理留 C。

## 3. 实际验证

| 命令 | 结果 |
| --- | --- |
| `.\.mvnw.cmd -o test`（未开 MySQL 开关） | 124 项，0 失败，22 跳过（102 项实际通过） |
| `scripts\run-engineering-mysql-check.py` | 124 项，0 失败，0 错误，0 跳过 |
| `scripts\check-v2-agent-api.py`（dev profile，端口 18080） | 初次交付报告 43 项通过；原“A 26 + B 17”分类有误，交付脚本实际保留 A 的 30 项并增加 B 的 13 项 |
| dev profile 启动 | Flyway 应用 V5，`ddl-auto=validate` 通过，`Started ... in 7.49 seconds` |
| `scripts\seed-v2-demo-catalog.py` 连续执行两次 | 首次写入 20 项，第二次全部判定为已最新（幂等） |

初次 124 项报告的分布统计有误：“不开 MySQL 开关 102 实际通过、22 跳过”才是其实际执行口径；不能将单测写为 78、真实 MySQL 写为 45。本轮 Codex 的最终计数以第 8 节最新 Surefire XML 为准。

逐项对应：

| 编号 | 本批证据 |
| --- | --- |
| J01（完整） | `LocalV2MigrationUpgradeTest` 在已有 V2 数据集上迁移到 V5：四张新表就位、旧价格库存订单不变、`attributes` 为 NULL 且版本 0、无失败迁移、V1—V3 checksum 与迁移前一致；`LocalV2SelectionFlowTest` 另测 V5 表在新库可用 |
| J04（任务方案部分） | 版本 CAS：`taskVersionCasSerializesConcurrentUpdates` 双线程同版本改需求，恰好一方成功、另一方 `TASK_VERSION_CONFLICT`，数据库只递增一次；方案重放返回原方案且不新增版本、不恢复指针；改需求后旧方案标 `REQUIREMENTS_CHANGED`、指针清空 |
| J05 | 方案金额由 Java 从数据库重算（客户端不提交金额）；超预算 `BUDGET_EXCEEDED` 且不落方案；分配数量与需求不一致 400；充电接口不匹配 `CONSTRAINT_VIOLATED`；未知属性 `ATTRIBUTE_UNKNOWN`；boolean 用 gte `UNSUPPORTED_CONSTRAINT`；decimal 传数字被拒 |
| J10（归档关联） | `archiveCancelsOpenTaskAndBlocksFurtherWrites`：归档把未完成任务置 CANCELLED 并关闭 PENDING 确认，之后改需求返回 `CONVERSATION_ARCHIVED`；HTTP 侧覆盖「取消后可建新任务」「归档后任务变 CANCELLED」 |
| 管理员属性 | `adminUpdatesSchemaAndAttributesWithVersionChecks`：非管理员 `ADMIN_REQUIRED`、商品属性版本冲突、未知属性拒绝、schema 版本递增与旧版本冲突 |

## 4. 与设计的偏差和新增契约

1. 新增错误码：`BUDGET_EXCEEDED`(400)、`CONSTRAINT_VIOLATED`(400)、`VERSION_CONFLICT`(409，管理员条件更新)。设计表未列，都是 J05 与管理员版本校验需要的可判定原因。
2. 新增失效代码：`REQUIREMENTS_CHANGED`、`SUPERSEDED`（写入 `om_selection_plans.invalidation_code`，不是 HTTP 错误码）。
3. **run 租期初次实现未获接受，已修复**：初次实现空闲时直接放行，实际会允许 finish 清空 run 后的迟到写入，不能声称旧进程始终被拦住。Codex 恢复创建任务、改需求、新方案的严格租期要求；无 run 头的专用取消动作单独处理，携带任一旧 run 头仍被拒绝。方案只读幂等重放可先于租期检查返回，不新增数据或恢复指针。见第 8 节及最新第一层契约。
4. 单个方案商品数上限 48（4 需求 × 12 候选）；允许一个需求拆到多个商品（分配总和匹配），但兼容规则引用的需求必须只对应一个商品。
5. 取消任务保留 `currentPlanId`（指向最后一次方案，便于解释结果）；改需求才清空指针。
6. `ranking` 只接受 `PRICE_ASC` 与 `BRAND_THEN_PRICE`，并按类型规则校验 brand 偏好；候选顺序与最终选择由 Agent 决定，Java 只记录并校验，不重排 Agent 提交的候选集。
7. 方案保存只写 `validationSnapshot`，不重复存 `searchSummary` 以外的 Agent 自报数据；`searchSummary` 标记 `AGENT_REPORTED`。
8. 演示数据脚本作为显式引导直接写属性，不走管理员接口；Codex 已补齐 NULL/版本 0、分类名称及归属保护，保留人工 schema/属性，固定 ID 冲突整批失败，不改既有价格/库存/销量。
9. `ProductServiceImpl.updateProduct` 换分类时清空属性并递增版本；同一分类内的普通编辑行为不变。

## 5. 状态变化与影响

- 开发库 `ecommerce_db` 已迁移到 V5，`flyway_schema_history` 新增 `5 selection tasks and confirmations`，四张新表就位。
- 开发库已执行演示数据脚本：10 件原有商品写入演示属性（版本 1），新增 101—105 演示商品；价格与库存未被改写。脚本可重复执行，判定为已最新。
- 本批新增 `RunLeaseGuard`，A 批的会话与 run 逻辑未改动。
- 未提交、未推送；仓库既有未提交内容未清理；HTTP 验收产生的临时账号已删除。

## 6. C 批接入点

- 确认准备使用本次新增的 `om_purchase_confirmations` 与 `PlanView.validation`/`totalAmount`；确认准备必须复用任务级 `purchaseIntentKey`。
- 任务改版、取消、归档已调用 `closePendingConfirmations`，C 批确认流程复用同一收敛入口，不要新增并行失效路径。
- 方案查询复用 `V2Mapper.toPlanView`（`isCurrent` 依赖 `task.currentPlanId`）；C 批确认前的价格与属性复核应基于 `OmSelectionPlanItem` 快照与当前数据库值比较。
- 需要 C 批补的接口：`POST confirmations`、`POST confirmations/{token}/decision`、`GET confirmations/{token}`，以及归档物理清理。

## 7. 已知未覆盖

- J04 的「改版与确认并发」需要确认功能，留 C 批。
- 方案保存已补齐聚合库存检查，不预占或扣减；C 批准备及最终下单仍需重新验证，不能把方案保存视为库存承诺。
- 429 限额沿用 A 单测，未新增真实满额 HTTP 数据；A 的过期接管已随本轮全量重跑，B 新增 finish 后旧持有者任务/方案写入拒绝验证。
- 管理员接口已由第 8 节临时库 HTTP 验证覆盖；通用脚本通过可选 V2_API_ADMIN_JWT 执行管理员场景，凭证不输出。

## 8. Codex 验收与补改（2026-11-19）

**结论：第二层 B 验收通过，下一批为 C；第二层整体尚未完成。**

接受 `BUDGET_EXCEEDED`、`CONSTRAINT_VIOLATED`、管理员 `VERSION_CONFLICT` 三个错误码，以及 `REQUIREMENTS_CHANGED`、`SUPERSEDED` 两个方案失效码。接受一个需求拆分商品、方案 48 商品上限、兼容规则引用需求各限一个商品。失效只更新方案元数据，原业务快照保持不变。上述约定已同步第一层设计。

Codex 实际修复：

1. **迟到写入保护**：RunLeaseGuard 不再空闲放行。创建任务、改需求、新方案要求有效 run；无 run 头的直接取消仍按身份、归属及版本执行，旧 run 头不会降级。只读方案重放先查幂等记录，不变更当前指针。
2. **新版方案关闭旧确认**：保存新方案时 INVALIDATED 全部旧 PENDING 确认并清空活动确认指针；实测原实现会遗留 PENDING。
3. **分类和属性一致性**：方案先投影商品分类，再分类升序加锁、商品升序加锁，并重新核对归属和当前 schema。原实现会在分类更新事务未提交时保存旧 schema 快照；新增真实并发测试验证等待后使用版本 2。
4. **库存与旧编辑并发**：方案校验聚合库存但不扣减；普通商品编辑改为加锁后读取最新实体，防止 Hibernate 全字段更新覆盖刚提交的属性。真实并发测试复现原属性 Updated 被覆盖回 Nova，修复后新属性及版本保留。换分类清空属性及递增版本另有真实数据库验证。
5. **输入边界**：v2 请求递归检查嵌套 record、集合字段白名单及标量类型，方案项伪造 unitPrice 返回 400。需求缺省 compatibilityRules/ranking 规范化为空数组/PRICE_ASC，需求、方案项和分配含 NULL 返回 INVALID_ARGUMENT，避免空指针 500。
6. **演示脚本保护**：只初始化 NULL 且版本 0 的匹配数据，检查分类名称、商品归属和 schema 兼容性；已有人工内容保留，演示 ID 冲突则失败且不部分提交。真实临时库测试覆盖人工内容保留与冲突回滚，HTTP 夹具库中连续执行两次并核对原商品价格、库存、销量保持。

先补测试再修复：补改前完整回归复现 9 项失败及 1 项错误，暴露租期、确认、分类并发、库存、旧编辑、演示数据和需求默认值问题；嵌套价格字段及 NULL 方案项另行失败复现。最终验证：

| 验证 | Codex 本轮实际结果 |
| --- | --- |
| `agent-service/.venv/Scripts/python.exe scripts/run-engineering-mysql-check.py`，Java 17 | **138 项，0 失败、0 错误、0 跳过**，包含旧流程、真实 MySQL 和容器迁移 |
| `mvnw.cmd -o -DskipTests package -q` | 最新代码构建成功 |
| 最新构建包 + dev profile + 独立临时库，`scripts/check-v2-agent-api.py` | **53 项通过，0 失败**；覆盖 A、B、chunked、嵌套伪造价格、finish 后拒绝迟到写入、直接取消、管理员属性/schema 条件更新 |
| Flyway / validate | 临时库 V3/V4/V5 success，dev validate 启动通过 |

HTTP 通过忽略的 `.runtime/codex-b-http-check.py` 创建唯一临时库和随机本机端口，使用仓库演示夹具与临时管理员登录；结束已停止本次后端进程、删除本次测试库。运行日志在 `.runtime`，未写出凭证。Codex 本轮未修改开发库数据和 V1—V5，未提交、未推送。

C 批继续实现确认准备、同事务订单与结果、只读恢复、保留意图保护和归档物理清理；实际批准与改版并发、故障注入及整单回滚须在 C 补验。Agent/Vue、Redis 和真实模型采购流程仍未在本轮验收。
