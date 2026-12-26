# OrderMate 2.0 多方案增量详细设计与实施约定

设计日期：2026-12-01。本文将已确认的推荐、多候选和独立换荐规则落实为后续实现契约。当前 Java A/B/C 仍是已验收的单方案实现；本文接口、字段和迁移均待实现，不代表已运行或落库。

产品行为以 [产品范围第 9 节](OrderMate2.0-产品与交付范围.md) 为依据；原 [第一层设计](OrderMate2.0-第一层详细设计与实现约定.md) 保留鉴权、金额、订单和恢复契约，发生多方案冲突时按本文增量适配。结构草案见 [追加迁移参考 SQL](design/ordermate-v2-multi-option-reference.sql)，DeepSeek 分批任务见第 12 节。

## 1. 本次确定的行为

默认先满足预算、数量、商品属性、兼容和当前可售库存，再在本轮候选范围内优先降低商品合计。最多展示三套有区别的组合，默认方向为 `BUDGET`、`NEWEST`、`POPULAR`。没有可靠数据、没有可行方案或组合重复时少展示并说明原因；不强行凑三套。

每套独立提供换整套、换单项、选择。换荐成功才发布新版本，失败保留旧结果和确认。更新未选中套不改变选中套及其确认；成功替换已选中套时清除选择并使旧确认失效，用户查看新版后重新选择、确认。用户提交共同预算、数量、硬条件或共同软偏好的整体更新时形成新需求版本，整组失效；同 requestId 重放不重复更新。

选择本身不下单，候选保存也不自动选择。同任务所有方案共用原 `purchaseIntentKey`，最多成交一次；结果未知先核实，不能换一套继续试下单。当前预算仍为商品合计，不包含运费及活动优惠。

## 2. 数据身份和版本

| 对象或字段 | 精确含义与变化条件 |
| --- | --- |
| task.version | 保留原任务总版本。成功的状态写入递增，供旧客户端 CAS 和刷新排序；新多方案确认不再依赖它判定有效性 |
| task.requirementsVersion | 初值 1；成功提交共同需求或预算整体更新时递增，同 requestId 重放不递增。沿用旧整体替换语义，不自动判断用户是否意图重新生成 |
| task.selectionVersion | 初值 0；选择变化、准备新确认、选中方案失效/被替换、全局改需求、取消或成交时递增。仅更新未选中套不递增 |
| task.recommendationMode | LEGACY 或 MULTI。旧创建请求缺省 LEGACY，新 Agent 显式提交 MULTI；模式不能降级 |
| group.id | 一个需求版本的一组候选；每任务每 requirementsVersion 最多一组，包含 1—3 个槽位 |
| option.id / slot | 稳定槽位 UUID，slot 为 1—3 的展示顺序；同组内唯一。换荐不改变 option.id 和原策略 |
| option.revision | 每套独立版本，从 1 递增；只有该套成功发布新版或显式重置排除才递增 |
| option.currentPlanId | 该套最近发布的不可变方案，不表示用户已选。失效方案可保留供展示，但不可选择或确认 |
| plan.id / planVersion | 沿用全任务单调分配的不可变方案 ID/序号；新增 optionId、optionRevision、requirementsVersion。金额和分配快照仍不可修改 |
| task.currentPlanId / selectedOptionId | 用户明确选定的同一个方案及其槽位；两者同时有值或同时为空。MULTI 下保存候选不得写入此选择 |
| confirmation.boundSelectionVersion | 新批准绑定，与 planId、activeConfirmationId 及需求版本共同核验。旧 boundTaskVersion 保留用于历史展示，不再用于新批准判断 |

`PLAN_READY` 继续表示存在已选择、可准备确认的方案。已发布候选但尚未选择时保持 `READY_TO_PLAN`，读取接口用 `hasOptions` 表达候选是否存在，不能用状态猜选中项。已完成和取消状态沿用旧枚举，不复活任务。

示例：选择 A 并准备确认后 selectionVersion=2；更新未选中的 B 只改变 B.revision 和 task.version，A 的确认仍有效。替换 A 成功则 selectionVersion=3、选择清空、旧确认 INVALIDATED；重新选择 A 新版再准备新确认。

## 3. 追加结构与存量兼容

Java 第一批追加 V6，第二批追加 V7；实施开始先核对实际迁移目录，若编号已被其他已执行迁移使用，顺延且同步记录。绝不改写 V1—V5。参考 SQL 是设计材料，不放入 Flyway 目录，也不在本轮执行。

V6 增加 `om_option_groups`、`om_plan_options`、`om_task_mutations`，扩展任务、方案和确认。组/槽位持久化身份、版本与指针；mutation 表按 `(taskId, clientRequestId)` 唯一，记录规范化请求 hash、操作类型及原操作结果引用，不保存 token、地址原文或整个卡片。现有方案项表继续复用。

V7 增加 `om_product_release_facts`、`om_sales_metric_runs`、`om_sales_metric_items`，保存上市证据及不可变销量统计快照。排名事实不替代商品价格/库存/属性；确认时仍按当前商品和分类校验。上市资料和销量快照变化只影响排序，当前版本不支持将它们当成购买硬约束；用户要求某上市日期或销量门槛作为硬条件时返回不支持并澄清，不能悄悄当成偏好。

存量迁移规则：

1. 所有旧任务 mode=LEGACY，requirementsVersion=1，selectionVersion=原 task.version。旧确认 boundSelectionVersion=原 boundTaskVersion，boundRequirementsVersion=1；原本因总版本不匹配而失效的确认不会被复活。
2. 对拥有合法归属 currentPlanId 的旧任务创建一个 LEGACY 组和槽位，指向原方案，selectedOptionId 指向该槽位。组 ID 和槽位 ID 可复用任务 UUID（不同表），当前方案 optionRevision=1。其余历史方案保持 optionId=NULL，原价格、快照、失效信息不变。
3. 不因迁移重新计算已执行确认、订单 hash、token、purchaseIntentKey、金额或库存。COMPLETED 的订单与历史恢复保持不变。迁移遇到悬空/跨任务 currentPlanId 先失败报告，不能自动丢弃。
4. 旧 `POST .../plans` 仅对 LEGACY 任务保留“保存即选中并替代”的行为，同时维护新槽位、需求/选择版本；旧 prepare 继续以 expectedTaskVersion CAS。LEGACY 每次影响旧确认的状态更新都同步推进 selectionVersion，保持旧流程保护强度。
5. MULTI 任务拒绝旧 plans、旧 prepare 和旧需求更新入口，返回 `TASK_MODE_CONFLICT`；旧读取继续返回当前已选 plan（可能 null），新增字段表达候选。旧取消入口保留 taskVersion CAS，两种模式均可用。
6. 新创建 DTO 只增加可选 recommendationMode；旧请求 hash 保持原字节规则，MULTI 用带模式的版本化 hash。旧计划 requestHash、订单 requestHash 不改算法。历史 LEGACY 升级 MULTI 走显式 activate 接口，不自动因 GET 升级。

LEGACY 激活 MULTI 不重算或换掉原方案，保留已有选择与确认，selectionVersion 不变；原槽位标 LEGACY，不冒称省预算/新品/热销。可继续确认，也可换荐升级为明确策略。激活成功 task.version 递增，旧客户端随后写入得到模式冲突；已绑定确认仍按新的独立绑定检查。

组 ACTIVE/INVALIDATED 仅描述需求是否有效。任务终态时整组只读；归档取消任务和待确认，物理清理增加组/槽位/请求记录级联删除，继续保留订单和订单幂等键。

## 4. 新接口和 DTO

以下路径位于现有 `/api` context-path 内，表中省略 `/api`。沿用用户 JWT + `X-Agent-Service-Token`，归属不匹配统一 404。除 select、reset-exclusions 的用户直接操作外，新写入必须带有效 `X-Agent-Run-Id` 与 `X-Agent-Run-Owner`；空闲会话不免校验。select/reset 无 run 头时按直接操作执行，任一 run 头存在则必须完整且有效。直接操作也取得相同数据库锁，正在计算的旧基准随后因 CAS 被拒绝。

| 方法和路径 | 请求体及结果 |
| --- | --- |
| POST /v2/agent/tasks/{taskId}/multi-mode | `{clientRequestId, expectedTaskVersion}`；幂等激活 MULTI。任务终态只允许读取，不能激活 |
| GET /v2/agent/tasks/{taskId}/options | 返回任务、当前组、1—3 套当前方案、选中项、活动确认摘要、能力和数据限制；无组返回 group=null |
| POST /v2/agent/tasks/{taskId}/option-groups | `{clientRequestId, expectedRequirementsVersion, options:[{slot,strategy,items,evidenceContext}]}`；首组原子发布，不自动选择；同需求已有组时拒绝重建，使用独立替换 |
| POST /v2/agent/tasks/{taskId}/options/{optionId}/select | `{clientRequestId, expectedRequirementsVersion, expectedSelectionVersion, expectedOptionRevision, planId}`；显式选择当前有效方案 |
| PATCH /v2/agent/tasks/{taskId}/requirements | `{clientRequestId, expectedRequirementsVersion, budget, requirements}`；整体替换共同需求，使旧组及所有可选方案/确认失效，清空选择 |
| POST /v2/agent/tasks/{taskId}/options/{optionId}/replacements | `{clientRequestId, expectedRequirementsVersion, expectedOptionRevision, basePlanId, kind, target, replaceAllProducts, strategy?, items, evidenceContext}`；kind=WHOLE/ITEM，strategy 仅迁移 LEGACY 槽位首次换荐使用，成功仅发布目标套新版 |
| POST /v2/agent/tasks/{taskId}/options/{optionId}/reset-exclusions | `{clientRequestId, expectedRequirementsVersion, expectedOptionRevision}`；用户明确重看旧方案时清排除，revision+1，方案指针和选择/确认不变 |
| POST /v2/agent/tasks/{taskId}/selected-confirmations | `{clientRequestId, expectedRequirementsVersion, expectedSelectionVersion, planId, addressId, paymentMethod, remark}`；不接收 taskVersion，按独立选择绑定准备确认 |

已有 confirmation decision/get 的路径和批准/放弃请求不变，仍通过 token/confirmationId 核实。新确认 response 在旧字段外增加 requirementsVersion、selectionVersion、optionId、optionRevision；旧 taskVersion 仅为创建时的总版本。token 只经授权确认代理给所属交互，不进入模型、消息卡片或 mutation。

公共 DTO 约束：UUID 沿用原格式；金额为两位小数十进制字符串；版本非负且需求/槽位版本从 1 起；slot=1..3；options=1..3，items 每套最多 48，productId 唯一，分配/总数量沿用 B 批；根字段、嵌套字段及类型白名单校验，不放宽 256 KiB 请求上限。最多三套不等于允许 3×256 KiB；客户端遇到上限应减少候选，不拆成三次覆盖发布。

除 multi-mode 激活、兼容读取和已有 cancel/decision/get 外，本节新写入口只接受 MULTI。optionId 与 task/group/需求归属必须逐层核验。reset 只改变槽位 revision，当前不可变 plan 的 optionRevision 保持其创建时值，选择时校验槽位当前 revision 与 currentPlanId，不要求 plan 的创建 revision 等于重置后的 revision。

`items` 沿用 `{productId, requirementAllocations:[{requirementId,quantity}]}`，客户端不得提交价格/金额/属性快照。`evidenceContext` 严格限定 `{metricRunId, releaseFactVersions:[{productId,version}], searchReport}`；searchReport 限定 `{strategy,returnedPerRequirement,evaluatedCombinations,truncated,stopReason}` 且最大 8 KiB。Agent 自报搜索计数只标 reported，不能作为 Java 已证明全库最优的证据。非热销策略 metricRunId 可空。

`OptionDetail` 至少返回 `{id,slot,strategy,revision,currentPlanId,isSelected,canSelect,plan,exclusions,exclusionLimitReached}`；`Plan` 增加 `{requirementsVersion,optionId,optionRevision,combinationHash,recommendationEvidence}`。task 增加 `{recommendationMode,requirementsVersion,selectionVersion,activeOptionGroupId,selectedOptionId,hasOptions}`，不删除旧字段。options 读取按 slot 排序，同一次只读事务取得一致视图。

operation 写入响应为 `{operation:{clientRequestId,replayed,result},state}`；result 是该操作原始对象 ID/版本引用，state 是响应时最新任务详情。重放可返回旧 planId，但不得把旧方案重新置为当前；客户端以 state 渲染，以 result 解释原请求去向。替换结果为 `REPLACED`，无解由 Agent 返回 `NO_ALTERNATIVE`，不调用发布接口。Java 参数/约束拒绝沿用结构化错误响应，无方案或指针写入。

第一批除 BUDGET 外的排序证据能力默认不可用，不能仅接受 NEWEST/POPULAR 字符串就返回对应依据。结构回归可用不同 BUDGET 组合验证多槽位隔离，标签为预算内备选；第二批实现真实证据校验后再开放另外两种策略。默认 Agent 对每种方向最多一套，不用多个预算备选冒充三种方向。

## 5. 写入原子边界、幂等和并发

所有新请求先校验形状，再锁用户、用归属投影定位会话并锁会话、锁任务。读取已提交 mutation：同 requestId、同规范化 hash 返回原结果引用；不同操作类型或内容返回 REQUEST_ID_CONFLICT。只读重放可先于租期/终态 CAS 返回，但仍要求正常身份、归属；不得改变状态、更新时间或重新计算。新操作再验归档、终态、模式、run、相关版本。

hash 带契约版本、操作类型、路径身份、版本、规范化业务内容及证据引用；商品/分配排序规范化。BUDGET 的无关 searchReport 不参与业务 hash，重复请求不改首次保存的报告。失败事务不留下 mutation；客户端对确定性失败不自动重试。prepare 的已提交业务拒绝可记录拒绝结果引用，同 requestId 重放不重新创建确认。

mutation result_refs 上限 16 KiB，只保存对象/版本/结构化拒绝信息；任务存活期间不单独过期删除，避免旧 requestId 再次成为新写入。token 重放由已保存 confirmationId 经所属确认服务读取，不存 token 副本。组初发 options 中 slot 必须连续从 1 开始；后续不增删槽位，只有改共同需求后生成新组才重新确定数量。

锁顺序扩展为 **user → conversation → task → group → options 按 UUID 升序 → confirmations 按 UUID 升序 → address → categories 升序 → products 升序 → release facts 按 productId 升序**。只取得本次需要的锁；新旧 plan 内容不可变，指针与失效元数据都在对应 task/option 锁内更新。mutation 插入在 task 锁内；销量 run 为已提交不可变快照，不对订单做排名长事务锁。

分类/商品管理员沿用 category→product；上市事实管理员只锁 product→release fact，不反向取任务/分类锁。旧商品编辑路径保持 category→product。严禁先 findById 载入实体再用 FOR UPDATE 期望自动刷新；归属/ID 预读使用投影，取锁后加载权威实体。

| 操作 | 成功提交时的效果 |
| --- | --- |
| 初次组发布 | Java 逐套重算并校验；任一无效整组回滚；组合去重后由 Agent 提交 1—3 套；创建组、槽位和不可变 plans，task.version+1，不改变 selectionVersion，不自动选择 |
| 选择新方案 | 校验当前组、需求、槽位版本、planId 及未失效；使 PENDING 确认失效，设置选中指针，selectionVersion+1、task.version+1。选择已经选中的同 plan 为无状态变化的成功，不打断确认 |
| 准备新确认 | 对已选 plan/需求/selectionVersion CAS；复查现有 C 批全部事实，等待锁后重验 run；关闭旧确认并产生新确认，selectionVersion+1、task.version+1，绑定两个新版本及新 activeConfirmationId，TTL 从取锁后起算 |
| 替换未选中套 | 旧 plan 标 SUPERSEDED，仅目标指针和 revision+1，task.version+1；其他套、selectionVersion、activeConfirmationId 不变 |
| 替换已选中套 | 同上，另清空 currentPlanId/selectedOptionId，关闭 PENDING 确认，selectionVersion+1，状态回 READY_TO_PLAN；不自动选新结果 |
| 改共同需求 | requirementsVersion+1、selectionVersion+1、task.version+1；旧组 INVALIDATED、旧可选方案 REQUIREMENTS_CHANGED，关闭确认，清空组及选择指针；保留历史版本，待发布新组 |
| 取消或归档 | 沿用原取消及租期处理，关闭 PENDING，selectionVersion+1，整组只读；已完成任务保持订单终态 |
| 批准 | 不比较 task.version；核验 boundRequirementsVersion、boundSelectionVersion、activeConfirmationId、currentPlanId、方案有效性及 C 批所有快照/库存/金额；成功同事务下单并终结任务，selectionVersion/task.version 递增，清活动确认 |

新版选中方案因 prepare/approve 重检失败失效时，只使该方案不可选并清除其选择，其他套可继续展示、之后选中时再复核；不能沿用 C 批“全任务仅一方案”的假设把所有候选一并失效。过期、放弃、地址问题按旧规则收敛确认，不能无故废掉商品方案。意外异常仍整单回滚。

替换与选择、改需求、批准争抢同一 task 锁。批准先成交则后续换荐/选择返回 TASK_CLOSED；替换选中套先提交则旧批准被拒；替换未选中套先提交不影响批准。计算阶段不持锁，只有提交阶段入事务；取得所有商品锁后再次验 run，避免等待导致过期持有者发布。

## 6. 换整套和单项的 Java 校验

`basePlanId` 必须等于目标槽位当前 plan，expectedOptionRevision 必须一致；全局需求版本/组不一致拒绝。策略保持原值；从迁移 LEGACY 槽位第一次换荐时请求可额外指定 `strategy`（只允许这一次），并按证据能力校验，后续保持固定。第一批预留此 DTO 白名单，第二批实现。

组合身份以规范化的 `(productId, requirementId, quantity)` 分配矩阵计算 SHA-256，另算仅 `(productId, totalQuantity)` 的展示组合 hash。组内展示相同的商品数量组合只保留一套；Java 用两类 hash 防止通过重排输入或改变等价分配绕过去重和不变校验。

WHOLE：target 必须为空；默认不允许与原展示组合完全相同，其他硬条件和原策略不变，可保留部分商品。`replaceAllProducts=true` 时排除原方案所有 productId。候选不得与本组其他当前有效套完全重复；冲突时拒绝、原方案保留。

ITEM：target 必须为 `{requirementId,productId}`，明确替换该需求中这一商品分配的全部数量；replaceAllProducts 必须 false。Java 从 basePlan 读取基准分配矩阵，删除唯一目标格，其余每个 `(productId, requirementId)` 的数量逐格必须相同；只能为目标 requirement 增加一个不同 productId，增加数量必须等于原目标格数量。允许新商品已服务另一个需求，聚合数量后仍须满足 1..99、库存和兼容规则。一个需求原有多个商品时此定义仍可精确替换其中一项。

同 SKU 服务多个需求时，只替换指定格，其他分配不动。用户说“把这件商品全部换掉”但存在多需求分配时先澄清，不能擅自当作 ITEM 或一次修改多格。后续如需“整个需求重排”应独立扩契约，不混入当前单项入口。

其余分配保持不等于旧价格继续有效：全部商品重新取当前价格/属性/状态，预算与库存重新计算。保留商品价格变化但仍可行时，明确展示重新报价；如超预算或保留商品下架/不兼容，则拒绝本次替换并保留旧快照，说明旧方案需复核，不能替用户换其他项。现有旧确认批准仍会独立拒绝变化。

排除状态由 Java 根据已成功发布的历史维护，Agent 不能自报覆盖：每槽位每需求版本记录此前组合的 `{allocationHash,displayHash}`（最多 64 组），以及每个 requirementId 已被 ITEM 换掉的商品 ID 集合（最多 4 个需求，每需求 64 个 ID）。WHOLE 排除本槽位此前已展示组合；ITEM 排除该需求的历史退选商品，当前目标总是排除。A 换 B 后再次换 B 时仍排除 A，不能用新目标 ID 把历史链断开。拆分需求下同需求多个目标共享该退选集合，但不改动保留分配。只有成功发布才增加记录，失败不消耗排除。`replaceAllProducts` 的本次全量商品排除由服务根据 basePlan 生成。

达到任一上限时停止扩展，返回 EXCLUSION_LIMIT_REACHED；不静默截断或淘汰旧排除。用户可显式 reset，保留当前方案及选择/确认，只递增槽位 revision 使旧计算失效。重置后当前方案仍不能原样替换。新需求组从空排除开始，其他套互不继承排除。

## 7. 排序事实和能力边界

### 上市信息

`om_product_release_facts` 是商品级实际上市日期（DATE），不是本店创建时间。记录 sourceKind=MANUFACTURER/VERIFIED_DOCUMENT/DEMO、sourceRef、verifiedAt、version；sourceRef 为原厂页面或可核查资料标识，不能靠商品名称中“新款”推断。代际跨品牌不可直接比较，当前排序只使用已核实的上市日期，不引入虚构综合代际分。

管理员条件写入 `PUT /v2/agent/admin/products/{productId}/release-fact`，体为 `{expectedVersion,releaseDate,sourceKind,sourceRef}`，用户角色数据库复核；verifiedAt 由 Java 生成，version 从 0/缺失开始 CAS。sourceRef≤500 字符，不自动抓取 URL；拒绝未来日期，资料日期缺失/冲突时清除可用标记并返回原因。删除资料用同路径 DELETE 加 expectedVersion，保留该行并清空日期/来源，version 递增，避免删除后旧版本重新生效。

NEWEST 只在所有需求均有可核实日期的候选时可生成；缺失商品不补默认日期，与 BUDGET 的可售池不同，解释必须说“有上市资料的候选中”。每件计划商品必须具有对应版本的有效事实。DEMO 资料仅演示模式使用，用户可见标注演示；真实模式排除 DEMO。资料 180 天未复核返回陈旧提示而不篡改日期，缺失或冲突则禁用该资料。后续正式资料维护频率按实际源再调。

### 本店近 30 天有效销量

先定义可实现的店内指标，不宣称全市场购买量：以统计批次的 `asOf` UTC 时刻为终点，`[asOf-30天,asOf)` 内已支付时间 paid_at，订单 payment_status=1 且 status IN (1,2,3)，按 order_items.quantity 合计件数。未支付、取消、退款中、已退款整单排除；当前无逐项退款模型，不声称支持部分退款净销量。商品当前不可售仍可出现在统计中，召回阶段再剔除。相同订单项只计一次。

旧 paid_at 为无时区 LocalDateTime；DEMO 统计固定按配置 `agent.recommendation.legacy-order-zone=Asia/Shanghai` 转换窗口边界和夹具时间，不能把 SQL 文本当 UTC。真实历史来源/时区未证实时不得纳入 VERIFIED_LOCAL 指标。

现有确认支付为 DEMO，没有真实支付事件证据：**本次只实现 DEMO 数据域的店内指标**，页面标“演示：本店近 30 天有效销量”；真实运行配置下 POPULAR 返回 UNVERIFIED_SALES_SOURCE。DEMO 域必须用独立演示/测试库，不能把整库混合订单默认当真实订单。VERIFIED_LOCAL 是将来可信订单来源适配的保留枚举，本次写接口不得通过管理员改标或布尔开关把 DEMO 升格；真实域的支付证明、历史数据分类及退款事件接入另行实施。

第二批实现服务内聚合器，提供管理员 `POST /v2/agent/admin/recommendation-metrics/refresh`（无任意 SQL/数据域入参）及每小时调度。以数据域和 UTC 小时构造唯一 refreshKey，同小时并发只发布一次，重复调用返回该批；每批先写 run 和各商品计数，事务提交时才能成为 COMPLETE，失败整批回滚。聚合在同一数据库一致性快照中读取订单与订单项，避免统计跨时刻状态。排序只读取 COMPLETE 的同一 run。默认最新快照≤6小时可用，否则 STALE_METRIC；过期不偷偷实时扫单兜底。刷新失败保留上批，记录实际错误。保留最近 7 天 run，方案保存指标值和窗口快照，删除旧 run 不破坏历史展示；当前排序引用已删除 run 返回 METRIC_STALE。

每项返回 `{units30d,windowStart,windowEnd,asOf,dataKind,metricRunId}`；某商品在完整覆盖 run 中没有订单项为已知 0，无完整 run 为未知。所有可行组合均为 0 时不生成热销套，解释样本不足。新鲜统计是排序事实，不预留库存；审批时不因销量排名变化重新确认。

### 能力接口

`GET /v2/agent/recommendation-capabilities` 返回策略 `{code,available,dataKind,reason,asOf}`、预算口径及搜索默认上限；可选 taskId 返回按任务品类的可用性摘要。BUDGET 不依赖排名资料；NEWEST 缺一项所需资料则该任务不可生成；POPULAR 仅 DEMO 合格快照下可用，VERIFIED_LOCAL 当前 unavailable。能力是提示，提交仍重新校验，不能把缓存能力当作授权。

第二批新增配置 `agent.recommendation.data-domain`，缺省 DISABLED：仅 BUDGET 可用，指标调度不执行；显式 DEMO 才接受演示资料/统计，且要求独立演示库。VERIFIED_LOCAL 模式只允许可核实的真实上市资料，销量仍因缺少可信订单适配而禁用。其他默认参数为 metric-refresh=1h、metric-max-age=6h、metric-retention=7d、release-review-age=180d；legacy-order-zone 仅供明确 DEMO 数据转换。配置不构成真实数据证明，不能用改域值给已有演示指标改标。

## 8. 按策略召回及有界组合

第二批新建 `POST /v2/agent/tasks/{taskId}/candidate-search` 作为只读计算接口，无 run 要求。请求 `{requirementsVersion,strategy,requirementId,optionId?,expectedOptionRevision?,basePlanId?,kind?,target?,replaceAllProducts?,after?,limit}`；首次生成时不带换荐字段，换荐时必须提供槽位/基准/版本/kind，ITEM 另须 target，WHOLE 的 target 必须为空。after 是服务端签名游标，绑定用户、任务、需求/槽位版本、基准、策略、过滤条件、指标 run、排序尾键，15 分钟过期。limit 默认 12，最大 50；传 cursor 又改变条件拒绝。新接口不改变旧价格分页契约。

服务器从任务提取 category/productType/关键词/单品价格界和硬属性过滤，始终限定在上架商品、启用分类、有效属性及库存足够的商品。ITEM 以目标格数量和保留商品当前报价推导剩余预算/兼容条件；WHOLE 不得把预算简单除以品类数量而漏掉不均衡分配。复杂约束允许在返回前做有界筛选，必须返回 scanned、hasMore、truncated、stopReason，不把扫描截断说成无库存。

策略稳定排序：BUDGET 为 price ASC、id ASC；NEWEST 为 releaseDate DESC、price ASC、id ASC；POPULAR 为 units30d DESC、price ASC、id ASC。关键词只是用户筛选，不用名称推断真实性；本期不定义模糊相似度评分。新接口优先用 keyset，销量同一次查询链绑定同一 run；商品价格/库存仍可能变化，响应提供 observedAt 和各版本，提交再核价。

Agent 默认每个需求每策略保留 12 个，搜索时显式 limit=50，最多翻 3 页寻找可行候选，4 个需求×3 个策略最多 36 次搜索请求。每次服务扫描至多 500 行，循环处理预算 500 ms，JDBC 查询超时 1 秒；这些是实现资源预算，不能保证数据库阻塞时严格在 500 ms 返回。触及限制即停止并标截断，使用参数化 SQL。搜索需要 productType、可售/价格和 paid_at/订单项索引，第二批以 EXPLAIN 和扩大样本记录补索引，不在设计中编造耗时达标证据。

当前首版组合求解每需求选一个商品承接该需求全部数量，最多 4 需求；同 SKU 跨需求聚合库存与数量。Java 仍接受旧版拆分分配及≤48商品，单项替换也兼容旧拆分方案，但 Agent 不承诺穷举任意整数拆分；用户明确需拆分时说明当前自动组合范围。候选 12^4=20,736 个完整组合/策略，默认三策略≤62,208；每策略最多 100,000 个搜索节点、1 秒计算，总组合阶段 3 秒，整个召回+组合阶段 10 秒，不包含模型响应和用户等待。

排序比较器用定长需求顺序和整数计算，不把金额转 float：BUDGET 按商品总金额最小；NEWEST 按每个需求上市日距当前天数的平均值最小，再总额、productId 元组；POPULAR 按每个需求在该需求候选池的销量降序 dense rank 的平均值最小，再总额、productId 元组。需求等权，不以购买数量增加权重；因此不能声称“总销量最高”或“每件都是最新”。保留原 BRAND_THEN_PRICE 偏好：先比较各需求品牌列表索引之和（未命中取该列表长度，无偏好取 0），再用该套策略比较器，解释品牌取舍；BUDGET 下仍与旧品牌优先/金额次序一致，硬品牌条件严格过滤。现有可执行 preferences 只支持 brand/in 品牌有序列表，其他软偏好先澄清，不直接新增未知属性评分。

平均值用有理数/整数交叉相乘比较；最多 4 项，统一权重。发布日期只作为本轮软排序，不声称跨品类质量更好；销量 rank 的候选范围及数据域随结果展示。默认按 BUDGET→NEWEST→POPULAR 发布，后一方向最佳组合重复时在该方向枚举结果中寻找下一不同组合；找不到就少一套，并明确去重后的次优取舍。

只有完整遍历本轮固定候选池才能说“该候选池中按本策略最优”；候选分页/扫描/求解任一截断均标明范围。超时有可行结果可返回并标 SEARCH_TRUNCATED，无可行结果只说“本轮搜索未找到”，不能宣称不存在。替换无解不调用写接口，旧方案不动。

## 9. 推荐依据与解释归属

Java 从数据库重算并保存 recommendationEvidence：策略、需求版本、商品金额口径、对应 productId 的上市/销量证据、资料版本、统计窗口/域、checkedAt，以及校验结果。NEWEST/POPULAR 提交时校验证据版本和 metric run 新鲜度；变化返回 EVIDENCE_STALE，失败不发布、不改旧确认。BUDGET 不要求上市/销量资料。

Agent 在这些事实和有界搜索结果上生成简短话术，不改数字；Vue 展示真实依据、取舍及数据限制。默认文案可为“先满足你的条件，再优先降低商品合计；另外有上市资料/销量样本时提供对应方向。”只有实际生成且有证据的方向才作本轮推荐理由。

每套至少展示主要依据一条、与省预算套的真实价差（如适用）、一条限制或取舍。模型不得填补事实缺口，不输出虚构评分、全网最低、真实市场爆款或优惠到手价。价格差从 Java 金额计算；搜索资源计数与全局最优证明分开标记。

## 10. 新增程序码

沿用原 `data.errorCode/retryable/traceId`，下表为本设计新增，实施时同步错误码表和测试。409 不是无条件可重试：读新状态后才可产生新的请求。

| 错误码 | HTTP | 条件 |
| --- | --- | --- |
| TASK_MODE_CONFLICT | 409 | MULTI 任务调用仅旧单方案写入口，或模式不符 |
| REQUIREMENTS_VERSION_CONFLICT | 409 | 共同需求版本不一致 |
| OPTION_VERSION_CONFLICT | 409 | 基准 plan 或槽位 revision 不一致 |
| SELECTION_VERSION_CONFLICT | 409 | 选择/确认绑定已变化 |
| OPTION_GROUP_EXISTS | 409 | 同需求已有组，再请求首次发布 |
| DUPLICATE_COMBINATION | 409 | 与原整套、排除历史或其他当前套重复 |
| REPLACEMENT_SCOPE_VIOLATED | 400 | 单项替换改了保留格、数量或不允许的范围 |
| EXCLUSION_LIMIT_REACHED | 409 | 排除记录达上限，需用户明确重置 |
| STRATEGY_UNAVAILABLE | 409 | 缺资料/指标/数据域不支持，data.reason 说明 |
| EVIDENCE_STALE | 409 | 发布时资料版本或统计快照不再适用 |
| SEARCH_CURSOR_INVALID | 400 | 游标过期、签名或绑定条件不符 |

NO_ALTERNATIVE、SEARCH_TRUNCATED、UNVERIFIED_SALES_SOURCE、STALE_METRIC 为查询/能力/计算结果 reason，不增加同名 HTTP 错误码。价格/库存/金额/硬约束错误及 TASK_CLOSED、RUN_LEASE_LOST、REQUEST_ID_CONFLICT 沿用既有契约。

## 11. 必须验证的矩阵

| 编号 | 可重复操作和断言 | 批次 |
| --- | --- | --- |
| M01 | 空库迁移、V5 含历史版本/有效及过期确认/完成订单升级；旧迁移 checksum、快照/hash/意图不变，原有效确认可批准，原失效确认不复活 | Java 1 |
| M02 | 发布 1/2/3 个不同组合并重放；不自动选择；跨账号 group/option/plan 全部 404；任一套无效整组不落数据；超 256 KiB/嵌套越界拒绝 | Java 1 |
| M03 | 选择 A 准备确认；更新未选中 B 后 A 批准成功且仅一单；选择 A 同版本重复不打断确认；切换 B 后 A 批准失败 | Java 1/2 |
| M04 | 同槽位双线程同 revision 发布恰好一方成功；不同槽位不因 task.version 变化错误冲突；重放旧请求不恢复指针或改首次报告 | Java 1/2 |
| M05 | 全局整体更新使整组失效，同请求重放不再更新；旧请求/卡片不能写新组；LEGACY 激活保留选择/确认，之后旧写入口被明确拒绝 | Java 1 |
| M06 | 同 token 并发、选中/换荐与批准竞争、锁等待过期/run过期、既有意图恢复及整单回滚；同任务选其他套仍不可重复成交 | Java 1/2 |
| M07 | ITEM 对 2—4 需求及共享 SKU/拆分需求逐格验证，保留矩阵/目标数量/预算/兼容不被改；WHOLE 相同/全换/组内重复均受约束 | Java 2 |
| M08 | 无解、超时、库存/价格变化、请求错误全部保留旧结果；排除不串套，成功才累积；64 上限拒绝，reset 不影响当前选中确认 | Java 2 + Agent |
| M09 | 缺/冲突/未来上市日期、资料版本 CAS、DEMO/真实域隔离、零销量/过期统计/跨窗口/取消及退款过滤；无数据时策略禁用而非造值 | Java 2 |
| M10 | 发布顺序与 SKU hash 去重稳定；策略对应召回，不被最低价截断冒充；小样本穷举验证每种比较器/品牌偏好/截断语义 | Agent |
| M11 | 浏览器分别换套/换项/选择，只目标加载；刷新、会话切换和迟到响应不覆盖新 revision；重新选择前不可确认 | Vue |
| M12 | 真实模型/Redis/浏览器全链路，回执丢失及进程重启从原任务/意图恢复；演示与真实数据标签一致 | 联调 |

Java 1 未开放独立替换入口时，M03/M04 的更新行为用服务级事务入口验证，不能提前对外暴露未经 M07 的 replacement API；Java 2 再以真实 HTTP 完整验收。每批真实 MySQL 零跳过、旧 HTTP 回归和新增 HTTP 场景实际执行后记录，不预填新增测试数量。

## 12. 交给 DeepSeek 的分批任务

### Java 增量第一批  多候选和选择确认隔离

只改 Java、追加 V6、必要测试/隔离验收脚本与本批记录；Agent/Vue/Redis/开发库数据不动。实施第 2—5 节的数据身份、迁移、模式、初组发布、选择、共同需求更新、新确认绑定及恢复读取；replacement 与数据接口仅预留契约，不开放不完整入口。

先为 M01—M06 写有业务意义的失败用例，再实现：新增实体/锁和 receipts → 新旧 DTO/模式兼容 → 原子组发布/显式选择 → prepare/approve 改用独立版本 → 归档清理 → 实际 MySQL 与 HTTP。第一批内部替换发布服务就需保证只更新未选中套不打断确认，为第二批复用；对外换荐校验留第二批。

交付证据包括 V5 夹具增量迁移、旧 C 批确认恢复、真实双线程选择/批准及不同槽位并发、旧基线全回归；新增参考 SQL 落为正式迁移前在唯一临时库验证。不能把新 capability 的 unavailable 当作新品/热销已实现。完成记录追加主交接和 TXT，交回 Codex 验收后停在此批，不自行跨到 Agent。

### Java 增量第二批  独立换荐和可核实策略数据

以第一批验收通过为前提。追加 V7，实施第 6—10 节的替换/排除、上市证据管理员 CAS、DEMO 近 30 天指标聚合、能力与按策略召回、发布证据快照和索引验证。管理员聚合无任意 SQL/数据域参数，不写产品销量字段冒充指标。

先验证 M07—M09，并完成 M03/M04/M06 的 HTTP 版本及第一批回归。样本覆盖无资料、仅 DEMO、日期/时区边界、零销量/退款、共享 SKU 与部分缺货；扩大数据规模时记录实际扫描/耗时/EXPLAIN。演示资料脚本显式执行且幂等，不能迁移中给真实商品造上市日期，不变更原价格库存。交回 Codex 验收后，再按 [实施计划](OrderMate2.0-分层实施与验收.md) 接 Agent 基础、确定性算法、Vue 和全链路。

当前完成状态是“增量设计和分批任务已形成，待实现验收”。旧 Java/MySQL 168 项及 HTTP 53+23 项是 2026-11-19 单方案证据，不覆盖本文新接口；本轮只进行文档/结构静态检查。
