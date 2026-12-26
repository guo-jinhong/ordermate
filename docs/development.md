# 本地开发指南

## 当前工作范围（2026-12-03）

Java v2、多策略组合、独立换荐及 Vue 智能采购页签均已实现。旧客服链路保留；新版采购从“智能采购”进入。开发库未迁移 V6/V7，源码完成不等于本机开发库已部署新版。

推荐先阅读 [产品范围第9节](OrderMate2.0-产品与交付范围.md)、[增量设计](OrderMate2.0-多方案增量详细设计与实施约定.md) 和 [实施计划](OrderMate2.0-分层实施与验收.md)。最新回归为前端220项、产物8项、Python485项、Java/MySQL204项、Java HTTP155项、Agent基础20项及选购12项通过；真实模型波动、浏览器和故障边界见 [第六批记录](OrderMate2.0-第六批联调与验收记录.md)。用户体验验收待确认，参考SQL不直接执行。

第六批隔离全矩阵：`agent-service/.venv/Scripts/python.exe scripts/run-v2-acceptance.py --browser --live-model`。只体验可用 `--phase business --serve --live-model`，独立Docker库/卷和本机端口，30分钟自动清理；URL和临时账号见`.runtime/batch6-preview.json`，写入`.runtime/batch6-preview.stop`提前结束。未加`--live-model`可体验固定方案按钮，普通自然语言采购需要模型。配置Redis checkpoint后完整应用冷启动依赖带Search/JSON的Redis，不能用v2缓存回源结果推断离线冷启动可用。

2026-12-03按用户要求完成第一轮文件清理：临时预览已正常停止，`target/`、`frontend/dist/`、Python/Vite/uv缓存和已解压Node安装ZIP已清除；运行时、依赖、配置、数据库及验收证据保留。后续按原启动/验收流程重新构建，不能假设旧JAR或dist仍存在；旧预览地址已失效。清理记录见交接文档第27节。

浏览器隔离验收：`agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py --frontend --live-model`。就绪地址和临时账号在`.runtime/batch5-browser.json`；写入`.runtime/batch5-browser.stop`结束并自动清理。此入口创建唯一临时库，不迁移开发库；未加`--live-model`时可操作已准备方案，普通自然语言采购需要已配置模型。

第二层安全 HTTP 验收（自动构建、随机本机端口、独立临时库及自动清理）：

```powershell
agent-service/.venv/Scripts/python.exe scripts/run-v2-java-http-check.py
```

完整 Java/MySQL 回归使用 `scripts/run-engineering-mysql-check.py`。直接运行 `check-v2-agent-api.py` 或 `check-v2-confirmation-api.py` 会向指定 API 创建账号、会话及测试订单，日常重验优先使用上述隔离入口。测试结果不等于真实模型、Redis 或浏览器全链路通过。

## 环境要求

- Java 17
- Python 3.12
- Node.js 满足 `frontend/package.json` 的 engines，当前要求为 24.15.0 至 25 之前
- MySQL 8
- Maven Wrapper（仓库已包含）
- 可选：Docker Desktop、Redis

只想体验项目时优先使用 [QUICKSTART.md](../QUICKSTART.md) 的 Docker 方式。本文件面向需要修改 Java 或 Python 代码的开发者。

## 最近已记录的本机环境（2026-11-19，启动前需预检）

本机开发采用独立 Docker MySQL 配合原生 Java、Agent 和 Vue。最近记录中的 MySQL 容器为 `ordermate-mysql-1`，映射 `127.0.0.1:3307`，库名 `ecommerce_db`，数据卷 `ordermate_mysql-data`。该库使用演示数据，第二层完成时 Flyway 已到 V5，包含 6 张 om_ 表及商品/分类属性扩展；不能再按早期 V2 状态重复初始化。旧电脑历史记录需由 SQL 备份另行迁移。

Python 3.12.16 存放在 `.runtime/python/`，Agent 已重建 `.venv` 并安装现有开发依赖。Node 24.15.0 便携包位于 `.runtime/tools/node/`，启动器优先使用该目录。JDK 使用本机现有 Java 17，项目 `.env` 的 `JAVA_HOME` 指向 JDK 根目录。旧环境及原 `.env` 的备份保存在已忽略的 `.runtime/backups/`。

本机配置分开使用业务和知识账号。Java 使用 `.env` 中的 `DB_USERNAME`、`DB_PASSWORD`，Agent 知识读取使用 `MYSQL_USER`、`MYSQL_PASSWORD`。账号及权限已写入当前数据卷，凭证只在本地保存。更换电脑或新建空数据卷时，需要重新初始化独立账号和权限，完整 Docker 冷启动按 2.0 交付阶段验收。

日常启动数据库及执行预检可运行以下命令。

```powershell
docker compose up -d mysql --wait
.\start-dev-stack.ps1 -CheckOnly -NoPause
```

通过后可运行 `start-dev-stack.ps1` 或双击 `一键启动Vue.bat`。此模式的 Vue、Agent 和 Java 分别使用 5173、8000 和 8080。本次接口核查曾临时使用 18000 和 18080，核查进程结束后不作为日常入口。

Navicat 可连接 `127.0.0.1:3307` 的 `ecommerce_db`，业务用户名读取 `.env` 的 `DB_USERNAME`，密码读取 `DB_PASSWORD`。密码和连接导出文件保持本地保存。

现有工程检查入口使用独立临时库，执行后清理该次测试库。

```powershell
agent-service\.venv\Scripts\python.exe scripts\run-engineering-mysql-check.py
```

本机 `.env` 为该检查单独配置 `ORDERMATE_MYSQL_CHECK_USER`、`ORDERMATE_MYSQL_CHECK_PASSWORD`，具有临时测试库创建和删除权限。普通 Agent 继续使用只读知识账号。Docker 29 与现有 Testcontainers 客户端通过 `ORDERMATE_DOCKER_API_VERSION=1.44` 的子进程参数兼容，适用值随目标 Docker 版本核实。

环境恢复阶段曾验证 Python 440 项、Vue 201 项及构建和产物检查，Java 当时为 43 项。第二层完成后的 Java 最新记录为 168 项全通过，不能把旧环境恢复成绩当作多方案新功能验证。真实模型、浏览器完整写入流程和 Redis 故障验收按后续阶段完成。

## Java 后端

已有开发库通过 Flyway 升级并由 Hibernate validate 校验；启动前使用根目录启动器加载本地配置。不要对已有库重复导入固定 ID 的 `schema.sql` / `data.sql`，它们是新空库演示初始化夹具。

```powershell
.\start-dev-stack.ps1 -CheckOnly -NoPause
```

默认地址：`http://localhost:8080/api`。

测试：

```powershell
agent-service\.venv\Scripts\python.exe scripts\run-maven.py test
```

新终端推荐使用上述入口：加载项目 `.env`，保留已有进程环境变量优先级，并兼容 `JAVA_HOME` 误指向 JDK 的 `bin`。可用 `scripts\run-maven.py -v` 只读检查 Maven/JDK。裸跑 `mvnw.cmd` 不读取 `.env`；启动器加载的变量也不会反向传回另一个终端。已正确设置环境时仍可直接运行 `mvnw.cmd`。

生产 profile 通过 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`、`JWT_SECRET` 和 `CORS_ALLOWED_ORIGINS` 注入配置。

## Python Agent

```powershell
cd agent-service
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements-dev.txt
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
.\.venv\Scripts\python.exe -m uvicorn app.main:app --reload --port 8000
```

测试：

```powershell
.\.venv\Scripts\python.exe -m pytest -q
```

运行单个测试：

```powershell
.\.venv\Scripts\python.exe -m pytest tests/test_api.py -q
```

Python 测试使用临时 HTML/assets 夹具验证公网路由、鉴权和购物车行为，不依赖 `frontend/dist`，缺少真实构建时也不跳过业务用例。应用正常启动仍严格要求真实 Vue 构建；夹具通过不等于前端产物验收通过。

完整前端/产物回归从仓库根目录依次执行（Windows 优先项目 Node）：

```powershell
$env:PATH = "$(Get-Location)\.runtime\tools\node;$env:PATH"
npm.cmd --prefix frontend run validate
if ($LASTEXITCODE -ne 0) { throw '前端构建或测试失败' }
agent-service\.venv\Scripts\python.exe -m pytest -q agent-service\tests
```

`validate` 按构建（含类型检查）→ Vitest → `test:dist` 顺序执行。仅跑产物检查时也必须先 `npm run build`；公网启动和 Docker 验收不能以 Python 的临时夹具替代真实构建。

## Windows 本地启动

```powershell
.\start-dev-stack.ps1
```

也可双击根目录的 `一键启动Vue.bat`。临时公网演示使用 `一键启动公网.bat`，会构建 Vue 并启动 ngrok；普通本地模式不开放公网。

服务地址：Vue `http://localhost:5173`、Agent `http://localhost:8000`、Java `http://localhost:8080/api`。MySQL 按 `.env` 配置连接，当前迁移恢复环境为 `127.0.0.1:3307`。`start-dev-stack.ps1` 支持 `-Mode`、`-PublicDemo`、`-NoBrowser`、`-NoPause` 和 `-CheckOnly` 参数；公网快捷命令已自动传入所需参数。

密码和模型 Key 应放在未跟踪的 `.env` 中。停止时关闭对应的服务窗口；公网模式还要关闭 ngrok 窗口。

## Agent 环境变量

| 变量 | 默认值 | 敏感 | 说明 |
| --- | --- | --- | --- |
| `AGENT_MODE` | `auto` | 否 | `demo`、`live` 或 `auto` |
| `EMBEDDING_API_KEY` | 空 | 否 | 独立 Embedding 服务凭据；不得默认复用聊天 Key |
| `EMBEDDING_MODEL` | `text-embedding-3-small` | 否 | Embedding 服务实际支持的模型名 |
| `EMBEDDING_BASE_URL` | 空 | 否 | 独立 Embedding 服务地址 |
| `OPENAI_API_KEY` | 空 | 是 | live 模式模型 Key |
| `OPENAI_MODEL` | `gpt-5.4-mini` | 否 | 模型服务支持的模型名 |
| `OPENAI_BASE_URL` | 空 | 否 | OpenAI-compatible API 地址 |
| `ECOMMERCE_API_BASE_URL` | `http://localhost:8080/api` | 否 | Java API 地址 |
| `REQUEST_TIMEOUT_SECONDS` | `15` | 否 | 后端/模型请求超时 |
| `MAX_TOOL_ROUNDS` | `5` | 否 | 最大工具调用轮数 |
| `REDIS_URL` | 空 | 可能 | 可选 Redis 连接串 |
| `CONVERSATION_MAX_MESSAGES` | `12` | 否 | 会话消息上限 |
| `CONVERSATION_TTL_SECONDS` | `1800` | 否 | 会话保留秒数 |
| `DB_TYPE` | `sqlite` | 否 | Agent 知识数据适配类型 |
| `SQLITE_PATH` | `agent_service_dev.db` | 否 | SQLite 开发文件路径 |
| `MYSQL_PASSWORD` | `123456` | 是 | MySQL 密码，生产必须替换 |

完整示例见 `agent-service/.env.example`。

## 分支与提交前检查

```powershell
git status --short
git diff
agent-service\.venv\Scripts\python.exe scripts\run-maven.py test
agent-service\.venv\Scripts\python.exe -m pytest -q agent-service\tests
docker compose config --services
```

确认没有 `.env`、数据库、日志、PID、虚拟环境或构建产物进入待提交列表。

当前 2.0 存在大量历史未提交内容，未跟踪源码不会被 Git 恢复。建议按 Java（含迁移与测试）→ Agent → Vue → 文档/验收脚本整理提交；共享脚本随依赖模块安排，每批检查暂存差异及必要回归，再推送备份。不要直接 `git add .` 混入既有删除和无关材料，也不要把这些中间提交都宣称为可独立部署。此说明不代表已提交或已推送。

`.playwright-cli/`、`.workbuddy/` 是忽略的本地工具目录，本轮仅添加忽略规则，已有日志、快照和工具记忆保留。Vitest `vmThreads` 暂不调整，后续有性能需求再对比耗时与隔离兼容性。
