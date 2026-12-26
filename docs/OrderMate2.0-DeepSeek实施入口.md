# OrderMate 2.0 DeepSeek 实施入口

更新日期为 2026-12-03。协作分工为 Codex 制定设计和验收，DeepSeek 按已确认范围实现，用户按层交接结果。

## 1. 当前接手任务

第三批 Agent 基础已由 Codex 按用户授权完成并验证。当前证据：Python **451 项**、Java/MySQL **202 项零失败/跳过**、Java HTTP **155 项**、Agent 基础隔离联调 **20 项**通过。接口、模型与 Redis 验证边界见 [第三批实施记录](OrderMate2.0-Agent第三批实施记录.md)。Java 前两批记录继续保留。

2026-12-03：第四批Agent、第五批Vue已完成，第六批已补隔离全链路验收、真实强杀/回滚/容器恢复及必要修复，用户体验验收待确认；不自动交给DeepSeek。Vue已有独立智能采购页签，旧客服链路保留，开发库未执行V6/V7。上段数字保留第三批历史口径，最新前端220项、Python485项、Java/MySQL204项及真实模型/浏览器失败与复测边界见 [第六批记录](OrderMate2.0-第六批联调与验收记录.md)。下一步先人工体验，不自动迁移或公网发布。

`agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py` 包含独立 Redis 容器及 Agent 基础/选购联调，结束清理临时资源；`--live-model` 加固定模型选购用例，`--agent-only` 聚焦第四批，`--recommendation-demo` 仅验隔离三策略人工事实夹具。模型样本不代表全场景准确率。下方旧任务说明仅为历史材料。


开始先看 `git status`。仓库已有大量未提交修改和材料，当前状态中的文件改动需要按实际 diff 判断来源。保留现有工作。

## 2. 阅读顺序

1. 根目录 `AGENTS.md` 和 [项目交接与记忆](项目交接与记忆.md) 的最新准备记录及第 12 节。
2. [产品与交付范围](OrderMate2.0-产品与交付范围.md)。
3. [多方案增量详细设计](OrderMate2.0-多方案增量详细设计与实施约定.md) 第 2—5、11、12 节及 [追加结构参考](design/ordermate-v2-multi-option-reference.sql) V6 段。
4. 按需查 [第一层兼容基线](OrderMate2.0-第一层详细设计与实现约定.md)、[原参考 DDL](design/ordermate-v2-schema.sql) 和 [分层实施与验收](OrderMate2.0-分层实施与验收.md)。
5. 按当前任务读取下列 Java 文件及相关测试。

| 位置 | 重点 |
| --- | --- |
| src/main/java/com/ecommerce/config/SecurityConfig.java | JWT、管理员权限、/api context-path 的 matcher 规则 |
| src/main/java/com/ecommerce/entity/ | 用户、商品、分类、地址、订单及现有表映射 |
| src/main/java/com/ecommerce/dto/CreateOrderDTO.java | 旧多商品及幂等参数兼容 |
| src/main/java/com/ecommerce/service/impl/OrderServiceImpl.java | 用户及商品锁、数量规则、幂等、订单事务、购物车清理 |
| src/main/java/com/ecommerce/controller/GlobalExceptionHandler.java | 既有 HTTP 与业务错误映射 |
| src/main/resources/db/migration/ | 已有 V1—V5，不改 checksum；本次预计追加 V6，开工先确认编号未占用 |
| src/test/java/com/ecommerce/ | 现有单测、真实 MySQL 和容器迁移验证 |
| scripts/run-engineering-mysql-check.py | 唯一临时测试库、专用凭证和 Docker API 兼容 |

本地 `.env` 仅供运行时读取，凭证在日志和回复中脱敏。历史面试材料和其他项目资料按当前任务需要读取。

## 3. 第二层执行顺序

| 批次 | 本批交付 | 验收范围 |
| --- | --- | --- |
| A | V3/V4、现有分类和商品的新字段映射、会话消息实体及仓储、服务鉴权、会话列表及归档、run 开始和结束、摘要 CAS、必要配置与测试 | J01 的 V3/V4 部分、J02、J03、J10 的旧流程兼容 |
| B | V5、任务及不可变方案、取消任务、属性 schema 管理、商品属性及候选接口、分配和金额校验，补齐归档的任务取消 | J01 完整迁移、J04、J05、J10 的归档关联部分 |
| C | 确认准备、单事务订单、结果核实、om2_ 保留意图保护、归档物理清理，以及全部 Java 回归 | J06—J09，并复核 J01—J10 整体 |

A 批仅存在会话和消息时，activeTaskId 为 NULL，归档按实际已有对象执行。B 批补齐任务后，同一归档入口增加关联任务及确认处理。每批实现其明确范围，响应反映真实数据和状态。

### A 批已确定的实施细节（2026-11-19）

- runId 使用 ASSISTANT 消息主键，按 active_run_id 精确定位旧消息，DDL 结构沿用参考文件。
- summary 在 finish 前处理，只压缩此前闭合消息；失败仍 finish。finish 后返回 RUN_LEASE_LOST。
- run 重放返回原消息 ID 和状态，runOwner 仅首次返回，历史 run 已释放时 leaseExpiresAt 为 NULL。
- 基础、prod 和 dev 现均为 validate；A 批已完成 dev 从 update 的切换及启动验证。
- ApiResponse 可增加带 data 的 fail 重载，v2 ControllerAdvice 限定作用域。
- 新 Instant 时间字段使用局部 TIMESTAMP_UTC JDBC 映射，DATETIME(6)，验证非 UTC JVM 的真实数据库往返。既有时间配置保持。
- 会话接口按创建、列表、详情、归档和消息读取实现。改标题属于候选体验项。
- A 批验证 V3/V4 新库和已有 V2 库迁移、鉴权、run 并发和版本 CAS。30 天物理清理在 C 批完成，A 批实现归档状态及租期失效。
- Codex 已在本机 .env 生成 AGENT_SERVICE_TOKEN，值不进入文档和日志。A 批实现 Java 读取及启动、Compose 的必要传递配置，Agent 业务代码在后续层接入。

以上契约问题已确定。常规实现细节在本批范围内自行落实，真实的权限拒绝或需要改变接口、安全和兼容约定时，提供具体证据及推荐调整。

### B 批已完成范围（2026-11-19，验收补充见下方 C 接入要求）

- A 的三个新增错误码已接受，401 暂统一 AUTH_REQUIRED。summary 在 finish 前、失败仍 finish，runOwner 只首次返回；不要再作为待拍板项重复询问。
- V3/V4 已落开发库，不修改已执行迁移。V5 按参考 DDL 建立任务、方案、方案项及确认表；确认准备、批准和结果核实接口属于 C，本批提供取消任务、改版和归档所需的关联状态处理。
- 实现任务创建/读取/修改/取消及方案保存，保持任务级稳定购买意图、请求幂等、版本 CAS、不可变旧方案和当前方案指针；旧请求重放不能恢复旧方案为当前方案。activeTaskId 改为真实关联。
- 实现管理员 schema/属性更新、版本校验和商品候选/分类接口。管理员角色从当前数据库核对；旧商品修改分类时清空属性并递增版本，保持既有商品编辑兼容。
- Java 独立重算价格、需求分配、聚合数量、库存、硬约束、兼容规则和预算，不接受 Agent 自报金额作为业务依据。演示属性使用显式、幂等的数据脚本，禁止在迁移里覆盖已有商品价格、库存或人工数据。
- 归档取消未完成任务及已有 PENDING 确认；物理清理留 C。沿用统一锁顺序，禁止模型调用或等待用户期间持有数据库事务。
- 卡片展示字段沿用第一层第 12 节与 `CardPayloadDtos`；不把旧确认 token、地址原文、原始工具参数放入消息卡片，不提前改 Agent/Vue。
- 验收覆盖 J01 完整迁移、J04 的任务方案版本与重放部分、J05、J10 归档关联及旧流程。实际批准与改版并发留 C 补齐。新增实现与测试后跑完整工程检查，分别报告通过、失败、跳过，并更新实施记录和交接 TXT。

### C 批已完成范围（2026-11-19，实际补改见 C 实施记录第 7 节）

- 先读第一层第 8—10 节及 B 实施记录第 8 节。V5 已落库，不改 V1—V5。接受三个 B 错误码和两个方案失效码、需求分配及 48 商品上限，常规细节不再请求用户拍板。
- **严格保留 run 边界**：创建任务、改需求、新方案、确认准备必须有有效 run；空闲不是放行条件。无 run 头的取消任务属于明确直接动作；携带旧 run 头必须拒绝。按钮确认、放弃、只读恢复沿用专用接口，不依赖生成租期。
- 实现准备确认、确认 decision 和 GET 原 token 结果。准备阶段保存权威报价、地址摘要/快照、当前任务与方案绑定，失效旧 PENDING，递增任务版本，复用稳定 purchaseIntentKey。只接受 DEMO 支付方式。
- 批准按用户 → 会话 → 任务 → 确认 → 地址 → 分类升序 → 商品升序加锁。确认状态、任务/方案版本、归属、有效期及地址、价格、属性/schema 版本、商品状态、聚合库存、硬约束和总金额都要在权威数据上复核，取完锁后再检查有效期。
- 订单、库存、购物车处理、确认 EXECUTED、任务 COMPLETED 及结果在同一数据库事务提交。复用既有订单逻辑前确认不会绕过快照校验；旧公开下单入口拒绝客户端 om2_ 意图，内部受信流程可使用任务的稳定键。
- 业务拒绝通过正常 Outcome 提交 INVALIDATED/REJECTED 等状态后映射 HTTP；意外异常整单回滚。不要捕获 RuntimeException 后假定 rollback-only 事务仍可提交失败状态。
- 重复确认与回执丢失使用原 token 和意图返回原订单；GET 只读取最新已提交结果，无业务写入。锁冲突时查询可重试，批准不可自动重发。终态与未知结果的口径按第一层约定。
- 保持改需求、换方案、取消和归档使用既有 PENDING 确认收敛入口。取消/改版/批准并发须按同一锁顺序处理；必要时复用抽出的校验器，禁止另写宽松版本。归档满 30 天的物理清理保留原订单和幂等键。
- 验收 J06—J09，并复核 J01—J10：并发重复批准、改版与批准竞争、任一商品不足整单回滚、报价/属性/地址变化拒绝、回执丢失恢复、跨账号、过期和归档清理。使用独立库及真实 MySQL，跑全部 Java 回归及真实 HTTP；保留 A/B 测试，不提前改 Agent/Vue/Redis。更新 C 实施记录、交接文档及 TXT 后交回 Codex。

每批结束更新实际实施和验收记录，列出变更范围、结果及下一批接入点，交回 Codex。

### C 批已完成范围（2026-11-19）

- 实现 `POST /v2/agent/tasks/{taskId}/confirmations`、`POST /v2/agent/confirmations/{token}/decision`、`GET /v2/agent/confirmations/{token}`，以及归档 30 天物理清理与每日调度。
- 确认准备要求有效 run；按钮决定与只读核实走专用接口，只按用户、会话、token 归属与任务版本收敛，不依赖生成租期。
- 批准按用户 → 会话 → 任务 → 确认 → 地址 → 分类升序 → 商品升序加锁；取锁后复核有效期、地址摘要、价格、属性/schema 版本、商品与分类状态、聚合库存、约束与总额，再在同一事务完成订单、库存、购物车、确认 EXECUTED、任务 COMPLETED 与结果。
- 公开下单入口拒绝 `om2_` 意图；服务内部复用既有订单逻辑与任务稳定意图，重复批准与回执丢失返回原订单，内容冲突返回 `INTENT_CONFLICT`。
- 业务拒绝通过 Outcome 提交 `INVALIDATED`/`REJECTED` 后映射 HTTP；意外异常整单回滚。任务已终态时只收敛确认，不改任务状态与订单关联。
- 归档清理只处理已归档、超过 30 天且无有效 run 的会话，级联删除新表数据，保留原订单与幂等键。
- 验证：`run-engineering-mysql-check.py` **155 项 0 失败 0 跳过**；`mvnw -o test` 155 项 0 失败 44 跳过；`check-v2-confirmation-api.py` 16 项、`check-v2-agent-api.py` 48 项全部通过；dev 启动 V1—V5 + validate 通过。

完整记录见 [第二层 C 实施与验收记录](OrderMate2.0-第二层C实施记录.md)。C 已通过 Codex 验收；其后新增多方案范围，当前先按第 1 节做 Java 增量，不直接进入第三层。

第二层交付范围为 Java 及对应迁移、测试、必要配置和记录。Agent 编排、Redis 部署及 Vue 页面分别按第三、四、五层接入。接口验收通过标准 HTTP 或 Java 测试进行。

## 4. 实施约定

- 先复用现有业务方法、权限和 HTTP 表达。设计要求的类型、状态、前缀和契约保持一致。
- 模型计算和人工确认等待放在事务外，订单及关键结果在同一事务提交。
- 同一任务所有方案和确认复用稳定意图，任务完成后新购买请求创建新任务。
- Java 生成和验证价格、数量、地址、版本及最终状态。按规定锁顺序处理并发。
- 服务和用户身份同时检查，白名单校验字段。公开订单入口拒绝 om2_ 保留意图。
- 采用增量迁移并核对现有数据，测试使用独立库。开发库及 Docker 数据卷按保留策略操作。
- 遇到需要更改已确定契约的技术冲突，记录具体代码、原因和可选调整，交由用户和 Codex 确定后同步设计。

## 5. 本机验证入口

准备环境已使用项目 Python 和 Node，MySQL 在 `127.0.0.1:3307`。启动、Navicat 和账号分工见 [开发指南](development.md)。

```powershell
.\start-dev-stack.ps1 -CheckOnly -NoPause
agent-service\.venv\Scripts\python.exe scripts\run-engineering-mysql-check.py
```

当前验收基线最近记录为 2026-11-19 的 Java/MySQL 168 项全通过、零跳过，真实 HTTP 53+23 项通过。新增范围必须另补覆盖并重新验证；12 月 1 日更新文档未重跑业务测试。

独立 HTTP 验收使用 `agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py`，自动构建、创建临时库/端口并清理。工程检查启用真实 MySQL，容器测试另依赖 Docker 探测，报告需分清通过和跳过。早期“43 项发现、5 跳过”只代表 38 实际通过，不再作为当前数量。鉴权/输入可用单测，锁及并发使用真实 MySQL。

## 6. 交回 Codex 的内容

- 本批修改的文件、接口、迁移和关键实现说明。
- 当前批次 M01—M06（第二批扩至 M07—M09）及旧 J01—J10 回归对应的测试、数据库证据及结果。
- 实际执行命令、测试数量、失败或跳过及原因。
- 对设计的偏差、已知问题，以及第三层需要接入的配置和接口。
- 更新后的交接记录。提交和推送按用户本次授权处理。

用户可直接交给 DeepSeek 以下任务说明。

> 请先读取 docs/OrderMate2.0-DeepSeek实施入口.md 和 docs/OrderMate2.0-多方案增量详细设计与实施约定.md。本次只实现其第 12 节 Java 增量第一批：追加 V6、多候选持久化、requirementsVersion/option.revision/selectionVersion、显式选择、共同需求更新、确认绑定和 LEGACY/MULTI 兼容。参考 SQL 位于 docs/design/ordermate-v2-multi-option-reference.sql，转成正式迁移前先在唯一临时库验证；不改 V1—V5，不写开发库，不改 Agent/Vue/Redis，不提前开放缺少替换范围校验的 replacement API。按 M01—M06 和旧 A/B/C 做真实 MySQL、HTTP 回归，更新实施记录、主交接及 TXT，交回 Codex 验收后再开第二批。
