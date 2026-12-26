# OrderMate 2.0 第三批：Agent 基础接入与验收

日期：2026-12-01。实施与验收：Codex。本批为 Agent 会话、存储和采购编排基础，不包含多策略自动组合算法及 Vue 页面接入。

## 1. 实现内容

- 新增独立 `/v2` Agent API，旧 `/chat`、`/confirm`、匿名体验和 SQLite 操作记录保持兼容；不将旧历史静默导入 Java 或自动换成新版任务。
- `app/v2/client.py` 封装 Java 用户 JWT、服务凭证、run 身份和 Trace ID。只读查询有有限重试；POST/PATCH 写操作不自动重发，回执丢失明确 resultUnknown；保留 Java 结构化错误码。
- `app/v2/service.py` 使用 Java run 的 clientRequestId 关联用户/助手消息，重复 run 只找回原消息，不执行工具。较旧请求按消息游标分页恢复，最多 100 页且受超时限制；找不到时明确返回待核实，不重新操作。
- Java 是会话、任务、候选、选择、确认与订单的权威来源。Redis 只存脱敏闭合消息，键包含登录凭证指纹、会话和 Java 水位/更新时间，TTL 300 秒；每次先向 Java 验归属和版本。Redis 失效、空缓存或故障时回源，不凭缓存判断业务成功。
- 摘要从已闭合真实消息摘录，明确 USER/ASSISTANT 来源，不靠关键词推断成交。摘要 CAS 先于 finish；摘要失败仍结束 run。Java 会话详情新增已有 summary 正文读取字段，支持缓存丢失后恢复。上下文存在未读取的历史缺口时标 historyTruncated，不能将缺失内容标成已经压缩。
- 工具 facade 支持分类 schema、地址 ID、能力、任务创建/读取/取消/改需求、按策略查候选、发布、选择、独立换荐/重置、准备确认。请求 ID 由本次 run 请求及步骤确定；任务归属、版本与最终业务约束由 Java 检查。调用方显式提供的旧需求/选择/槽位版本或旧 plan 基准会被拒绝，不能静默替换成最新版本。
- 自然语言入口接 OpenAI-compatible Chat Completions 工具调用，限制轮次、单次模型 20 秒及整轮预算。模型不获得 JWT、服务凭证、runOwner、确认 token 或原始收货快照；文本中粘贴的 JWT/确认 token 也脱敏。Java 返回的确认交互仅给所属客户端，模型工具不支持批准订单。
- 决定与恢复以 confirmationId 为交互定位。代理使用 Java 已有的 `/confirmations/id/{id}/decision`，不把 token 放进 URL 日志；Java 继续做归属、会话、版本、过期及稳定购买意图检查。丢回执后先只读恢复，重复批准仍是同一订单。
- 方案和确认卡片按 Java 白名单保存展示字段/资源 ID，不保存执行权限、原始参数或 token。新建、切换读取、分页历史和归档有独立入口；清空是归档旧会话并以新 UUID 创建新会话，不抹除历史。

## 2. API 入口

Agent 地址为 Agent 服务本身，例如 `http://127.0.0.1:8000`，不是 Java 的 `/api` context-path。以下入口均要求 `Authorization: Bearer <用户JWT>`，服务凭证只由 Python 添加给 Java。

| 方法与路径 | 作用 |
| --- | --- |
| POST /v2/conversations | 创建会话，body 为 clientRequestId(UUID)、可选 title |
| GET /v2/conversations | 按账号恢复会话列表，支持 Java 游标分页 |
| GET /v2/conversations/{id} | Java 当前元数据、摘要、消息上下文及采购任务 |
| GET /v2/conversations/{id}/messages | 原始历史消息及展示卡片分页 |
| POST /v2/conversations/{id}/archive | 归档，按 Java 规则取消未完成任务和确认 |
| POST /v2/conversations/{id}/clear | 归档旧会话，新建 body.clientRequestId 指定的新会话 |
| POST /v2/conversations/{id}/chat | clientRequestId、message，可选结构化 commands |
| GET /v2/confirmations/{confirmationId}?conversationId=... | 所属交互恢复确认及订单状态 |
| POST /v2/confirmations/{confirmationId}/decision | body 为 conversationId、严格布尔 approved |

chat 的 commands 用于可重复的基础流程及后续上层接入；不传时使用已配置模型。单个 command 为 `{operation,arguments}`，例如 read_task 的 arguments 为 `{}`。写请求不接受用户提供的服务凭证、runOwner 或任意后端 URL。

前端暂未改用这些入口；现有 Vue 页面继续走旧链路。PUBLIC_DEMO 的旧白名单未扩大，新 v2 API 不自动对公网演示开放；PUBLIC_READONLY 仍阻止新版采购写入/归档/清空。

## 3. 文件及配置

- Python：`agent-service/app/v2/client.py`、`service.py`、`routes.py`；`main.py` 注册组件/路由和资源关闭；`config.py` 新增 repr 隐藏的 agent_service_token。
- 配置：`AGENT_SERVICE_TOKEN` 必须与 Java 一致，至少 32 字节；只更新 `.env.example` 说明，不改现有 `.env`。
- Java：`ConversationDtos.ConversationDetailView` 与 `V2Mapper` 增加 summary，现有字段兼容；已有 MySQL 集成补断言。没有新增或修改迁移。
- 测试：`agent-service/tests/test_v2_foundation.py`；`scripts/check-v2-agent-foundation.py` 接入现有隔离 Java HTTP runner。

## 4. 实际验收

| 命令/范围 | 本轮结果 |
| --- | --- |
| `agent-service/.venv/Scripts/python.exe -m pytest agent-service/tests -q` | **451 项通过**，含 11 项 v2 基础测试 |
| `agent-service/.venv/Scripts/python.exe scripts/run-engineering-mysql-check.py` | **202 项，0 失败、0 错误、0 跳过**，含摘要正文回读断言 |
| `agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py --live-model` | Java 旧流程与前两批 HTTP **53+23+59+20=155 项全部通过**；最新构建、隔离 V1—V7、dev validate 通过 |
| Agent 基础隔离联调 | **20 项通过**，FastAPI TestClient/ASGI 调用真实 Java HTTP/MySQL，并使用本轮独立 Redis 容器 |
| 真实模型 | 当前配置模型经 v2 Agent 完成基础对话探针；不等同于多品类自动组合/复杂采购评测 |

联调覆盖：匿名和跨账号拒绝、采购选择/确认准备、卡片持久化且无 token、重复 run、超过最新 100 条消息的旧请求恢复、摘要、Redis 缓存清空/停机/空实例重建、Agent 实例重建、重新登录、Java 已提交后注入回执丢失、原确认只读恢复、重复批准同一订单、归档后新建。

Agent 重建为同进程内新建应用实例，不将其说成操作系统强杀验证。Redis 为真实独立容器停机并重建空实例。未对已有 Redis 执行清空、重启或删除。

中途复核：旧 0.1 秒确认超时用例首轮出现时序失败，单项及之后完整回归通过，未修改旧处理逻辑；旧 run 仅查最新一页的问题先复现再补分页；显式旧槽位版本和文本 JWT 脱敏分别有失败用例和修复后回归。构造历史夹具改为直接调用 Java，避免人为批量聊天触发正常 20/minute 限流；业务限流未放宽。

默认隔离 HTTP 命令不调用真实模型；本轮显式使用 `--live-model`。默认基础联调为 19 项，启用并通过模型探针后为 20 项。

最终日志：`.runtime/batch3-python.log`、`.runtime/batch3-java.log`、`.runtime/batch3-http.log`。临时 MySQL 库、后端进程、独立 Redis 容器及临时 SQLite 目录均由验收脚本清理。

## 5. 保留边界与下一步

- 新版会话与业务记录由 Java 持久化；旧 SQLite/旧 Redis 确认记录继续走原路径，不宣称已全部迁移。
- v2 Redis 是可丢弃缓存，故障可回源；旧 LangGraph Redis checkpoint 的启动依赖策略未改，不宣称整个旧应用在 Redis 故障时都能无条件冷启动。
- 自动组合、三策略比较器/排除搜索及自然语言复杂采购评测留第四批；Vue 多方案界面和真实浏览器链路留后续。
- 开发库未执行 V6/V7，未改 .env、未重置已有数据卷、未提交或推送。本批使用隔离环境证明接口和恢复能力，不代表现有聊天网页已经切换 2.0。
