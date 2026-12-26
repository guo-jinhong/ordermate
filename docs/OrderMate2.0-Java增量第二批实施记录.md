# OrderMate 2.0 Java 增量第二批实施记录

日期：2026-12-01。由 Codex 实施及检查；仅 Java、增量迁移、验收脚本与交接记录。Agent/Vue/Redis、真实支付和优惠到手价不在本批。

## 1. 实现范围

- 正式 `replacements` 和 `reset-exclusions` 接口，沿用 JWT + 服务凭证、身份归属、有效 run 和独立版本 CAS。重放先于新操作租期/终态检查，返回首次结果引用及最新 state；结果不保存 token。
- ITEM 按 requirementId + productId 整格替换，保留其他格数量，不允许拆成多种替代品或偷改其他需求；WHOLE 保持槽位策略，可选择排除原套全部商品。同展示组合、其他有效套、历史退选组合/商品均不能绕过校验。
- 排除链每槽位独立持久化，失败事务不推进；组合/每需求退选集合最多 64，不静默截断。重置只推进槽位 revision 和刷新版本，保留选择与确认，不改不可变 plan 的创建 revision。
- 保存新方案后重检权威价格、数量、库存、需求、兼容及预算，排名证据在同一事务校验并保存。未选中套更新不干扰确认；选中套更新清除选择与旧确认，旧内部兼容重载仍不作为公开 API。
- 追加 V7：上市资料、销量 run/items、槽位 exclusion_state、统计互斥行和索引。V1—V6 不改写。V7 不造上市日期、不覆盖已有价格/库存；开发库不执行迁移。
- 管理员维护/清除上市资料使用 CAS；删除保留行并递增版本，拒绝未来日期和缺来源的日期。NEWEST 只接受有版本对应资料的商品，DEMO 来源不进入真实域；资料超过 180 天复核期保留日期并标 reviewStale。
- DEMO 近 30 天有效件数：paid_at 窗口左闭右开，payment_status=1 且 status IN(1,2,3)，聚合 order_items.quantity；取消、退款中、已退款排除，不读取 sold_count。旧 paid_at 按 Asia/Shanghai 转换 UTC 窗口。
- 小时级 refreshKey、数据库互斥行、完整快照原子发布和 7 天保留；调度默认 UTC 每小时。只读取 COMPLETE，同小时重复刷新复用批次；失败保留上批。超过 6 小时或缺快照时禁用热销，不能自动扫单兜底。
- 数据域默认 DISABLED；DEMO 必须使用名称以 ordermate_demo_ 或 ordermate_check_ 开头的独立库；VERIFIED_LOCAL 不生成销量指标，不允许管理员把 DEMO 改标为真实。
- candidate-search 按策略直接排序召回，BUDGET 价格升序，NEWEST 上市日降序，POPULAR 同一统计 run 件数降序，最终按价格和 ID 稳定排序；查询不依赖 run。签名 keyset 游标绑定身份、任务/需求/槽位版本、策略、基准、过滤参数、统计 run 和 15 分钟有效期。
- 过滤可售/分类启用/属性 schema/硬条件/数量；ITEM 按保留商品当前报价、聚合库存及兼容限制过滤，不能偷偷换其他项。limit 默认 12、最大 50，单次扫描最多 500，循环预算 500 ms，查询超时 1 秒；截断显式返回，不把本轮未找到说成不存在。
- 新增 recommendation-capabilities，options 读取同步真实能力及原因；最终方案保存 Java 核验的来源、资料版本/统计窗口和演示域标签。模型搜索计数仅保存在 reported 下，不证明全库最优。

## 2. 主要入口

- `service/v2/ReplacementScope.java`：逐格替换规则。
- `service/v2/ReplacementPublicationService.java`：范围、排除、幂等、正式发布及重置。
- `service/v2/RecommendationFactsService.java`：资料 CAS、指标聚合及保留。
- `service/v2/RecommendationEvidenceService.java`：发布时权威证据检查与快照。
- `service/v2/RecommendationSearchService.java`：按策略召回、签名游标、扫描预算和能力。
- `controller/v2/AgentOptionController.java`、`RecommendationFactsController.java`：正式接口。
- `scheduler/RecommendationMetricScheduler.java`：每小时 DEMO 指标调度。
- `V7__recommendation_facts_and_exclusions.sql`：正式增量迁移。

Java 路径相对 src/main/java/com/ecommerce；不新增前端页面或模型算法。

## 3. 验收覆盖

- 单项范围：共享 SKU 保留格、目标全部数量、禁止拆分或修改保留格。
- 正式发布：换荐重放、历史排除、重置及旧 revision 拒绝，选中替换失效、重置不打断确认；沿用第一批同槽位/不同槽位/批准竞争及整单回滚基线。
- 资料：管理员归属权限、版本 CAS、清除保留版本、未来日期拒绝；新品发布保存证据，资料变更导致替换整事务回滚，原确认仍可批准。
- 统计：默认/真实域拒绝演示生成、小时重放、真实双线程同小时刷新、有效件数、取消/退款过滤、窗口终点排除。
- 召回：签名分页、篡改游标拒绝、默认能力关闭、硬条件、大样本截断。600 条额外商品下基础查询 EXPLAIN 使用 idx_om_product_sale_price；这不代表全部复杂查询或生产规模性能验收。
- HTTP：旧 A/B/C、第一批多候选回归，加第二批正式换荐、排除/重置、候选分页、管理员资料与默认域保护。

中途发现并修正：统计等待互斥锁后的一致性旧快照导致重复 refreshKey，改用锁后当前读；删除资料的 NULL 字段被全局 JSON 配置省略，验收按字段缺失或 null 均为空值。

## 4. 边界与接入说明

- 开启演示统计配置 `agent.recommendation.data-domain=DEMO`，只允许独立演示/测试库；默认不启用，不改已有 .env。旧订单时区可通过 `agent.recommendation.legacy-order-zone` 配置，调度通过 `agent.recommendation.metric-refresh-cron` 配置。
- 日期/统计只是排序事实，不作为新购买硬约束；批准仍按业务快照，不因销量排行改变作废确认。真实订单来源/退款事件适配不在本批。
- 原不可变 plan 可在重置后保持创建 revision，选择按当前槽位 revision + currentPlanId 检查。
- 参考 SQL 的槽位排除原计划在 V6，本批实际追加到 V7，避免改动第一批已验收迁移。运行 schema 以正式迁移为准。
- 下一层为 Agent 基础接入，再实现有界多策略组合与解释、Vue 和全链路验收。当前没有真实模型/Redis/浏览器采购链路结果。

## 5. 最终验收结果

- `agent-service/.venv/Scripts/python.exe scripts/run-engineering-mysql-check.py`：exit 0；**202 项，0 失败、0 错误、0 跳过**。其中多候选真实 MySQL 集成 27 项、范围规则 3 项；包含旧 A/B/C 和第一批回归。
- `agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py`：exit 0；最新构建、隔离库 V1—V7 与 dev validate 通过；HTTP **A/B 53 + C 23 + 第一批 59 + 第二批 20 = 155 项全部通过**。临时库及本轮后端进程已自动清理。
- 并发刷新先复现 DuplicateKeyException，再修为互斥锁后的当前读，最终双线程测试通过。600 商品样本下基础价格分页 EXPLAIN 实际选用 `idx_om_product_sale_price`，单次扫描不超过 500，硬条件无匹配时明确标截断。
- 日志：`.runtime/batch2-mysql.log`、`.runtime/batch2-http.log`；并发修复前失败证据 `.runtime/batch2-refresh-red.log` 保留以便复核。
- 未执行开发库 V6/V7、未修改 .env、未重置数据卷、未提交或推送。仅回收本轮临时后端与库，保留其他会话工作及历史文件。

本轮结果覆盖 Java 服务与 HTTP，不等同于 Agent/Vue/Redis/真实模型全链路验收，也不证明全库最优或生产规模延迟。
