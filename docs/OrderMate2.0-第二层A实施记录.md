# OrderMate 2.0 第二层 A 实施与验收记录

日期：2026-11-19。实施者 DeepSeek，验收方 Codex。范围按 [实施入口](OrderMate2.0-DeepSeek实施入口.md) 第 3 节 A 批执行，契约按 [第一层详细设计](OrderMate2.0-第一层详细设计与实现约定.md) 及入口文档 2026-11-19 补充条目实现。

## 1. 本批交付

数据基础、服务鉴权、会话消息、生成租期和摘要 CAS。不含任务、方案、确认、属性 schema 管理、候选接口与归档清理，这些分别属于 B、C 批。

| 类别 | 文件 |
| --- | --- |
| 迁移 | `db/migration/V3__catalog_attributes.sql`、`V4__conversations_and_messages.sql` |
| 实体 | `OmConversation`、`OmMessage`、`ConversationStatus`、`MessageRole`、`MessageGenerationState`；`Product` 增加 `attributes`/`attributesVersion`；`Category` 增加 `attributeSchema`/`attributeSchemaVersion` |
| 仓储 | `OmConversationRepository`（含 user_id + id 行锁、键集分页）、`OmMessageRepository`（行锁、seq 分页） |
| 鉴权 | `AgentServiceAuthInterceptor`、`V2AgentAuthenticationEntryPoint`、`V2AgentWebConfig`、`SecurityConfig` 绑定 entry point |
| 服务 | `service/v2/AgentConversationService`、`AgentRunService`、`V2Mapper`、`V2Validation`；`util/V2Hashes` |
| 接口 | `controller/v2/AgentConversationController`、`AgentRunController`、`V2AgentExceptionHandler`；`dto/v2/*`；`exception/V2ApiException`；`ApiResponse` 增加带 data 的 fail 重载 |
| 配置 | `AgentProperties`；`application.yml` 新增 `agent` 段；`application-dev.yml` 改为 `validate`；`docker-compose.yml` 给 backend 传 `AGENT_SERVICE_TOKEN` |
| 测试 | `V2ValidationTest`、`AgentConversationServiceTest`、`AgentRunServiceTest`、`AgentServiceAuthInterceptorTest`、`LocalV2ConversationFlowTest`、`LocalV2MigrationUpgradeTest`；调整 `LocalMysqlEngineeringTest` 的迁移数量断言 |
| 脚本 | `scripts/check-v2-agent-api.py`（v2 接口人工/自动验收，凭证只从环境变量读取） |

## 2. 实现的接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v2/agent/conversations` | clientRequestId 即会话 UUID；同 ID 同账号返回原会话并保持原标题，跨账号 404 |
| GET | `/api/v2/agent/conversations` | beforeUpdatedAt + beforeId 键集分页，updatedAt DESC、id DESC，返回 items/nextCursor |
| GET | `/api/v2/agent/conversations/{id}` | ConversationView + summaryVersion/summaryThroughSeq/lastSeq/archivedAt |
| POST | `/api/v2/agent/conversations/{id}/archive` | 归档、置 PENDING 占位为 INTERRUPTED、清空租期；幂等 |
| GET | `/api/v2/agent/conversations/{id}/messages` | 先取最新一页，页内 seq 升序，nextBeforeSeq 为空表示到底 |
| POST | `/api/v2/agent/conversations/{id}/runs` | 原子写用户消息与助手占位，返回 created/runId/messageIds/generationState/leaseExpiresAt/runOwner |
| POST | `/api/v2/agent/conversations/{id}/runs/{runId}/finish` | 校验 runId、持有者、租期；接受 COMPLETED/FAILED/INTERRUPTED，返回消息视图 |
| PUT | `/api/v2/agent/conversations/{id}/summary` | expectedSummaryVersion CAS，throughSeq 只能前进且必须落在当前 USER 消息之前的已完成消息上 |

runId 等于该次 ASSISTANT 消息主键，`om_conversations.active_run_id` 保存它；接管时按 active_run_id + conversation_id + role 精确定位并条件置 INTERRUPTED。摘要在 finish 前调用，finish 后按 RUN_LEASE_LOST 拒绝。

## 3. 实际验证

命令与结果（本机，MySQL `127.0.0.1:3307`，JVM 时区 `Asia/Shanghai`）：

| 命令 | 结果 |
| --- | --- |
| `.\mvnw.cmd -o test`（未开 OrderMate MySQL 开关） | 87 项，0 失败，13 跳过（74 项实际通过）：跳过项为 v2 流程 6、V3/V4 迁移 2、原订单 MySQL 4、容器迁移 1，均由环境开关或 Docker 探测决定 |
| `agent-service\.venv\Scripts\python.exe scripts\run-engineering-mysql-check.py` | 87 项，0 失败，0 错误，0 跳过 |
| `scripts\check-v2-agent-api.py`（dev profile，端口 18080） | 26 项全部通过 |
| dev profile 启动（`SPRING_PROFILES_ACTIVE=dev`） | Flyway 应用 V3、V4，`ddl-auto=validate` 通过，`Started ... in 7.01 seconds` |

87 项分布：原有单测 38 项 + v2 单测 36 项（鉴权 7、会话 8、run 13、入参 8）+ 真实 MySQL 10 项（原订单 4、v2 会话与消息流程 6）+ 迁移 2 项 + 容器迁移 1 项。旧流程 43 项（含原 4 项 MySQL）全部保持通过。

逐项对应：

| 编号 | 本批证据 |
| --- | --- |
| J01（V3/V4 部分） | `LocalV2MigrationUpgradeTest`：先在 V2 目标版本建库并写入旧用户/分类/商品/订单，再迁移到 V4；断言商品价格库存不变、`attributes` 为 NULL、版本为 0、旧订单保留、两张新表存在、无失败迁移、V1/V2 checksum 与迁移前一致。另有 `migrationCreatesV2TablesAndColumns` 与开发库真实迁移（history 3、4 success） |
| J02 | `AgentServiceAuthInterceptorTest` 7 项（未配置/过短→503，错误凭证→403，无用户认证→401，禁用账号→403，正常放行，请求体超限→400）；HTTP 26 项中的 401/403、跨账号复用 ID 与跨账号读取 404、非法 UUID 400 |
| J03 | `concurrentRunStartOnlyCreatesOnce`：真实 MySQL 双线程同时开 run，恰好一方 created、另一方 RUN_BUSY，消息 2 条且 seq 唯一；HTTP 覆盖同请求重放 created=false、同 ID 不同文本 409、重复 finish 409 |
| J10（旧流程兼容） | 原有 43 项单测与 4 项真实 MySQL 订单用例继续通过；唯一改动是 `flywayUniqueConstraintIsPresent` 从“固定 2 条迁移”改为“全部迁移成功且 ≥2 条” |
| 时间映射 | `timestampsAreStoredAsUtcRegardlessOfJvmZone`：JVM 为 +08:00 时，`DATE_FORMAT(created_at,'%Y-%m-%d %H:%i:%s.%f')` 等于写入 Instant 的 UTC 文本，JPA 读回与写入一致 |

## 4. 与设计的偏差和新增错误码

以下为 DeepSeek 初次交付的取舍清单。Codex 已接受三个新增错误码及其余兼容取舍，卡片校验和请求体限制由第 8 节补齐；不再作为待用户拍板项。

1. 新增 `ACCOUNT_DISABLED`（403）：设计只写了“禁用账号拒绝访问”，未给错误码。
2. 新增 `CONVERSATION_ARCHIVED`（409）：归档后的生成与任务写入需要可判定的原因。
3. 新增 `SUMMARY_VERSION_CONFLICT`（409）：摘要 CAS 失败需要程序区分于其他 400。
4. v2 的 401 由 `V2AgentAuthenticationEntryPoint` 产生，仅对 `/v2/agent/**` 生效；其他路由保持原有 403 空响应。JWT 过期在现有过滤器内被吞掉原因，统一返回 `AUTH_REQUIRED`，未区分 `AUTH_EXPIRED`。
5. `cardPayload` 白名单校验：根键只允许 `schemaVersion`/`cards`/`toolCalls`/`reference`，`schemaVersion` 只接受 1，`cards` ≤ 20 且 type 限定六类，未知根键或类型返回 400。卡片内业务状态仍由 Java 结果决定。
6. 摘要文本上限沿用助手文本的 12000 字符（设计未给具体值）。
7. 会话列表返回 ACTIVE 与 ARCHIVED 两类（设计只限制了 ACTIVE 会话数量，未规定列表过滤）。
8. 会话详情在 ConversationView 之外返回 `summaryVersion`、`summaryThroughSeq`、`lastSeq`、`archivedAt`；`activeTaskId` 本批恒为 NULL。
9. finish 成功返回该 ASSISTANT 消息的 MessageView（设计未规定 finish 响应体）。
10. 初次交付仅按声明的 Content-Length 判断请求体超限，无法证明 chunked JSON 受到相同限制；Codex 已在第 8 节补齐实际字节数检查，超限返回 `INVALID_ARGUMENT` 400。
11. 会话创建先锁用户行再判重，避免同账号并发同 ID 双写；创建与 run 起点的用户行锁顺序与旧幂等下单一致。

## 5. 状态变化与影响

- 开发库 `ecommerce_db` 已由 V2 迁移到 V4，`flyway_schema_history` 新增 `3 catalog attributes`、`4 conversations and messages`，新增 `om_conversations`、`om_messages`，`products`/`categories` 新列就绪。迁移前结构已由 `LocalV2MigrationUpgradeTest` 在临时库对 V2 夹具验证。
- dev profile 的 `ddl-auto` 由 `update` 改为 `validate`，与基础和 prod 一致；结构变更此后只能来自 Flyway。
- `.env` 中的 `AGENT_SERVICE_TOKEN` 已由 Codex 生成，Java 通过 `agent.service-token` 读取，仓库与日志不保存其值；Compose 已为 backend 传该变量。
- 未提交、未推送；仓库既有未提交内容未清理。

## 6. 第三层接入点

- 所有 `/v2/agent/**` 请求必须同时带用户 JWT 与 `X-Agent-Service-Token`；finish 和 summary 另需 `X-Agent-Run-Id`、`X-Agent-Run-Owner`。
- 推荐顺序：`POST runs` →（可选）`PUT summary` → `POST runs/{runId}/finish`。租期 90 秒，`finish` 后写摘要返回 RUN_LEASE_LOST。
- 重放：同 `clientRequestId` 与相同 text 返回 `created=false`，不返回 runOwner，`leaseExpiresAt` 仅在该 run 仍是 active_run_id 时给出。首次响应丢失时等待租期结束后用新请求继续。
- 列表与消息分页游标：会话用 `nextCursor{updatedAt,id}` → 下页传 `beforeUpdatedAt`+`beforeId`；消息用 `nextBeforeSeq`。
- Agent 服务容器尚未注入 `AGENT_SERVICE_TOKEN`，第三层接入时与 backend 使用同一值。

## 7. 已知未覆盖

- 429（200 会话 / 10000 消息）只有单测覆盖，未构造真实满额数据做 HTTP 验证。
- run 租期过期接管已在第 8 节补充真实 MySQL、实际等待 1 秒配置租期届满后的并发验证；没有额外等待默认 90 秒。
- 归档关联任务及已有 PENDING 确认取消由 B 补齐；确认准备、执行与归档 30 天物理清理由 C 实现。
- 本轮未运行 Agent、Vue 与真实模型链路，也未验证 Redis。

## 8. Codex 验收与补改（2026-11-19）

**结论：第二层 A 验收通过，允许进入 B。第二层整体仍未完成。**

已复核 start/finish/summary 的会话行锁、持有者、租期与版本检查，以及过期接管按 active_run_id 精确中断旧助手占位。用户行锁只覆盖开始 run 的短事务，不覆盖模型生成过程。摘要先于 finish、摘要失败仍 finish 的约定保留。

实际补改：

- 新增 `V2RequestBodyAdvice`，在 v2 JSON 反序列化前最多读取请求体上限加一个探测字节，覆盖缺少 Content-Length/chunked 的场景；按 record 检查请求根字段白名单，拒绝伪造 userId 等未定义字段。保留原鉴权拦截器对声明长度的提前拒绝，旧路由不应用此 advice。
- 新增 `CardPayloadDtos`，六种卡片、toolCalls 与 reference 均使用明确字段及类型校验，schemaVersion 必须为 1；拒绝 token、地址原文、原始工具参数和其他未知字段，不做字符串与数字的隐式转换。展示字段表已同步第一层第 12 节。业务状态仍通过后续业务接口读取，快照不授予执行权限。
- 新增实际短租期到期后的真实 MySQL 双线程接管验证：恰好一方创建、另一方 RUN_BUSY，旧消息 INTERRUPTED；旧持有者 finish/summary 均被拒绝，新持有者仍可正常 finish。
- `scripts/check-v2-agent-api.py` 增加真实 chunked 超限及恰好上限、请求未定义字段、卡片 token 拒绝场景。

测试先复现后修复：首轮 15 项中 5 项按预期失败，分别暴露实际请求体长度和卡片字段缺口；另一个新增测试复现请求根字段被忽略。修复后完整回归结果：

| 验证 | Codex 本轮实际结果 |
| --- | --- |
| `agent-service/.venv/Scripts/python.exe scripts/run-engineering-mysql-check.py`（Java 17） | 96 项，0 失败、0 错误、0 跳过；包含全部旧 Java 回归、真实 MySQL 及 Testcontainers 迁移验证 |
| `mvnw.cmd -o -DskipTests package -q` | 构建成功 |
| 最新构建包 + 独立临时库 + dev profile，运行 `scripts/check-v2-agent-api.py` | 30 项通过，0 失败；Flyway V3/V4 与 validate 启动通过 |

HTTP 验收由 `.runtime/codex-a-http-check.py` 创建随机 `ordermate_check_` 测试库、随机本机端口及临时服务凭证，启动最新构建包；结束已停止该进程并删除该测试库。该辅助文件和本机日志为忽略的运行产物。未修改开发库数据或已执行迁移，未提交、未推送。

已接受 `ACCOUNT_DISABLED`、`CONVERSATION_ARCHIVED`、`SUMMARY_VERSION_CONFLICT`；401 暂统一 AUTH_REQUIRED；摘要 12000 字符、列表包含归档会话、详情元数据、finish 返回 MessageView 及归档中断占位均按现实现保留。助手 request_hash 继续仅作为非空占位值，重放比较仍使用 USER 消息摘要。

后续入口已切为 B，包含 V5、任务方案、属性 schema 与候选接口、Java 金额和分配校验及归档关联取消。C 批、Agent/Vue、Redis 和真实模型采购流程不在本次验收范围内。
