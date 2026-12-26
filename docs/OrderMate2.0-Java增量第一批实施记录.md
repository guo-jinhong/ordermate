# OrderMate 2.0 Java 增量第一批实施记录

日期：2026-12-01。范围：Java 多候选基础及 Codex 接手补改，不包含 Agent、Vue、Redis、对外换荐、V7 排名资料与销量统计。

## 1. 交付和修正

- V6 增加候选组、槽位、任务级请求记录及独立版本；迁移前检查悬空/跨任务 currentPlanId。兼容组/槽位使用合法 UUID；当前指针由任务锁保护，不建立循环指针外键。未修改 V1—V5，也未向开发库执行 V6。
- 发布、选择、需求更新和 selected-confirmations 按多方案契约使用独立版本；只有激活保留 expectedTaskVersion。slot、evidenceContext、嵌套搜索报告使用严格 DTO。删除需求版本的错误上限 3。
- 六个新入口保持 JWT、服务凭证及规定的 run 校验。operation 响应保留首次结果引用与原版本，state 表达响应时最新状态；确认准备的 state 形如 {task, confirmation}，其他写入口的 state 为 OptionsView。
- 同 task/clientRequestId 跨操作唯一，规范化 MULTI hash 固定 Map 键顺序；旧 hash 不改。已提交请求先重放，再验新操作的租期、终态和 CAS。确认准备保留原 confirmationId，重放从所属确认读取原 token，不存 token 副本。已提交的业务拒绝也重放原拒绝，不再次失效或推进版本。
- 确认响应（包括 GET 恢复）补 optionId、optionRevision、requirementsVersion、selectionVersion。准备新确认推进选择版本；批准按独立绑定及原 C 批权威快照复核，成交推进选择版本。重复选择同方案不推进版本，也不关闭确认。
- 补直接创建 MULTI 模式，以及 LEGACY 保存方案/更新需求时的兼容槽位维护。激活模式保留原选择、确认及选择版本；旧入口隔离不变。
- 修复候选组跨套相加库存的错误：各套分别校验，仅同一套内部聚合同 SKU 数量。复用权威方案计算时补需求分配数量一致性校验，避免内部发布漏验。跨套先统一分类、商品锁顺序，等待后复查 run。
- 新增内部替换的需求版本、槽位 revision、basePlan CAS 参数；旧不可变方案只更新失效元数据。未选中套更新不影响活动确认，选中套更新清除选择。仅服务级调用，对外 replacements/reset-exclusions 仍未开放；第二批必须补完整范围、排除、去重、证据及 HTTP 验收，不能直接暴露内部兼容重载。

## 2. 主要文件

- dto/v2/OptionDtos、ConfirmationDtos、TaskDtos、PlanDtos：请求与恢复字段。
- controller/v2/AgentOptionController、AgentConfirmationController：新 operation 响应与确认准备。
- service/v2/OptionGroupService、OptionOperationService：发布、选择、幂等和一致视图。
- service/v2/AgentConfirmationService：确认幂等、独立绑定与业务拒绝恢复。
- service/v2/LegacyOptionBindingService、AgentTaskService、AgentPlanService：旧流程与显式模式兼容。
- V6__multi_option_groups.sql、OmTaskMutation、仓储：增量结构与任务级请求唯一性。
- LocalV2OptionFlowTest、MultiOptionContractTest、check-v2-multi-option-api.py：本批回归。

以上 Java 路径相对于 src/main/java/com/ecommerce；测试相对于 src/test/java/com/ecommerce。

## 3. 验证范围与证据

- 先复现 DTO 错误：MultiOptionContractTest 两项均失败，分别定位 expectedTaskVersion 错误契约及需求版本上限；修复后通过。
- M01：空库、V2/V5 升级、旧有效/失效确认及订单/hash保留、异常指针预检由 LocalV2MigrationUpgradeTest 覆盖。
- M02/M05：1/2/3 套发布、不自动选择、分配/组合拒绝整组回滚、跨账号、严格 DTO、超过请求上限、需求更新与重放、显式激活和旧入口隔离。
- M03/M04：未选中套更新仍可批准、选中套更新清除选择、重复选择不打断确认、不同槽位并发、同槽位同 revision 双线程恰好一方发布成功。
- M06：同 token 并发、一次成交、准备确认重放（含成交后）、准备业务拒绝重放、原 token/confirmationId 恢复及旧 C 批回滚/等锁过期回归。
- 新 HTTP 脚本实际验证 1/2/3 套（双需求共享 SKU 构造三种不同组合）、原确认激活后成交、新版确认字段及独立 CAS、无 run 重放、跨操作 requestId 冲突、需求版本 4、重复批准。
- 多候选换荐的完整 HTTP 及真实模型、Redis、浏览器链路仍留第二批及后续层，不以本轮结果替代。

最终命令与结果见下方验收结果，必须以最新执行为准。

## 4. 后续边界

下一批先由 DeepSeek 实现 Java 独立换荐的范围/排除/去重校验及 V7 上市、演示销量、策略召回和证据能力，验收后再进入 Agent。当前能力读取明确 NEWEST/POPULAR 不可用；不能把结构枚举当成已有推荐能力。

开发库保留，未覆盖 .env、未修改 Docker 数据卷、未提交推送。隔离验收结束回收本轮临时库及进程；历史 .runtime 文件不批量清理。

## 5. 最终验收结果

- `agent-service/.venv/Scripts/python.exe scripts/run-engineering-mysql-check.py`：exit 0；Surefire 23 份报告合计 **190 项，0 失败、0 错误、0 跳过**，其中 LocalV2OptionFlowTest 18 项。
- `agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py`：exit 0；最新构建、临时库 V1—V6 与 dev validate 通过，真实 HTTP **A/B 53、C 23、多候选 59 项全部通过**。脚本 finally 已清理唯一临时库及本轮后端进程。
- `git diff --check`：通过；仓库现有换行转换提示不属于空白错误。Markdown 本地链接及主交接 TXT 同步另做检查。
- 最终运行记录保留于 `.runtime/codex-multi-mysql.log`、`.runtime/codex-multi-http.log`；早期失败记录已被最终运行覆盖。中途修正的验证问题：旧测试切片补导入兼容槽位服务、去除 V6 循环外键；HTTP 测试新增脚本使用独立测试来源地址，避免串联登录次数相互影响，未更改业务限流。

### 接口返回与参考结构的实现说明

- 确认字段采用统一 ConfirmationView 扩展，旧字段保留；selected-confirmations 的返回为 `{operation, state:{task, confirmation}}`，其中 task 为 OptionsView。其他多候选写入口返回 `{operation, state:OptionsView}`。GET options 不包 operation。
- operation.result 包含 resourceId、首次 taskVersion/requirementsVersion/selectionVersion 和 references（相关 groupId/planId/optionId/optionRevision/confirmationId）；后续重放不重写这些引用。
- V6 为本批尚未部署的正式迁移；实际表结构采用自增 mutation 主键、任务级唯一请求键、受控 JSON 引用及拒绝状态字段，保留原始结果引用与拒绝重放语义。参考 SQL 是设计草案，实际 schema 以 V6 和实体为准。
- 本批只提供内部事务发布基础；旧签名仅供现有内部测试兼容，新签名支持明确基准 CAS。不得将其作为第二批对外换荐接口直接发布；WHOLE/ITEM 范围、排除链、去重与完整换荐幂等仍按第二批设计落实。
