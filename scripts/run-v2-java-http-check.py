"""第二层 Java HTTP 验收：最新构建、唯一临时库、本机随机端口，结束自动清理。

使用项目 Python 执行本文件；数据库连接和专用测试账号沿用工程检查配置。
不会连接开发库启动应用，也不会停止已有服务。包含 Agent 基础和独立 Redis；真实模型探针须显式加 --live-model，不包含 Vue 或复杂组合评测。
"""
import json
import argparse
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "agent-service"))
from app.config import Settings
import pymysql


def java_environment():
    env = os.environ.copy()
    candidates = []
    if env.get("JAVA_HOME"):
        candidate = Path(env["JAVA_HOME"])
        candidates.append(candidate.parent if candidate.name.lower() == "bin" else candidate)
    candidates.append(Path(os.environ.get("ProgramFiles", "C:/Program Files")) / "Java/jdk-17")
    for candidate in candidates:
        java = candidate / "bin/java.exe"
        if not java.is_file():
            continue
        result = subprocess.run([str(java), "-version"], capture_output=True, text=True)
        version = re.search(r'version "(\d+)', result.stdout + result.stderr)
        if result.returncode == 0 and version and int(version.group(1)) >= 17:
            env["JAVA_HOME"] = str(candidate)
            return java, env
    raise SystemExit("请将 JAVA_HOME 指向本机 JDK 17 或更新版本的根目录")


def main(run_live_model=False, recommendation_demo=False, agent_only=False, frontend=False):
    cfg = Settings.from_env()
    java, env = java_environment()
    env["PYTHONUTF8"] = "1"
    env["ORDERMATE_V2_LIVE_MODEL"] = "1" if run_live_model else "0"
    if recommendation_demo:
        env['AGENT_RECOMMENDATION_DATA_DOMAIN']='DEMO'
    subprocess.run(["cmd.exe", "/d", "/c", ".\\mvnw.cmd", "-o", "-DskipTests", "package", "-q"],
                   cwd=ROOT, env=env, check=True)
    database = "ordermate_check_" + uuid.uuid4().hex
    user = os.environ.get("ORDERMATE_MYSQL_CHECK_USER", cfg.mysql_user)
    password = os.environ.get("ORDERMATE_MYSQL_CHECK_PASSWORD", cfg.mysql_password)
    connection = pymysql.connect(host=cfg.mysql_host, port=int(cfg.mysql_port), user=user,
                                 password=password, connect_timeout=3, autocommit=True)
    # 由操作系统分配端口；直接启动 Java 的单个 PID，便于仅回收本轮进程。
    env.update(SPRING_DATASOURCE_URL=f"jdbc:mysql://{cfg.mysql_host}:{cfg.mysql_port}/{database}"
               "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
               SPRING_DATASOURCE_USERNAME=user, SPRING_DATASOURCE_PASSWORD=password,
               SPRING_PROFILES_ACTIVE="dev", SPRING_JPA_HIBERNATE_DDL_AUTO="validate",
               SERVER_PORT="0", SERVER_ADDRESS="127.0.0.1", AGENT_SERVICE_TOKEN=secrets.token_urlsafe(48),
               LOGGING_LEVEL_COM_ECOMMERCE="WARN", LOGGING_LEVEL_ORG_HIBERNATE_SQL="OFF",
               LOGGING_LEVEL_ORG_HIBERNATE_ORM_JDBC_BIND="OFF",
               LOGGING_LEVEL_ORG_SPRINGFRAMEWORK_WEB="WARN")
    runtime = ROOT / ".runtime"
    runtime.mkdir(exist_ok=True)
    log_path = runtime / "v2-java-http-server.log"
    process = None
    created = False
    try:
        with connection.cursor() as cursor:
            cursor.execute(f"CREATE DATABASE `{database}` CHARACTER SET utf8mb4")
            created = True
        with log_path.open("w", encoding="utf-8") as log:
            process = subprocess.Popen([str(java), "-jar", str(ROOT / "target/ecommerce-order-system-1.0.0.jar")],
                                       cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT,
                                       creationflags=subprocess.CREATE_NO_WINDOW)
            deadline = time.monotonic() + 60
            while True:
                if process.poll() is not None:
                    raise RuntimeError(f"临时后端退出，请检查 {log_path}")
                output = log_path.read_text(encoding="utf-8", errors="replace")
                port = re.search(r"Tomcat started on port\(s\): (\d+)", output)
                if port:
                    env["V2_API_BASE"] = f"http://127.0.0.1:{port.group(1)}/api"
                    try:
                        with urllib.request.urlopen(env["V2_API_BASE"] + "/products?page=0&size=1", timeout=1):
                            break
                    except OSError:
                        pass
                if time.monotonic() >= deadline:
                    raise RuntimeError(f"临时后端启动超时，请检查 {log_path}")
                time.sleep(0.3)

            connection.select_db(database)
            fixture = (ROOT / "src/main/resources/sql/data.sql").read_text(encoding="utf-8")
            statements = re.findall(r"INSERT INTO (?:users|categories|products) \([\s\S]*?;", fixture)
            assert len(statements) == 3
            with connection.cursor() as cursor:
                for statement in statements:
                    cursor.execute(statement)
                cursor.execute("SELECT id,price,stock,sold_count FROM products ORDER BY id")
                original = cursor.fetchall()
            seed_env = env.copy()
            seed_env.update(DB_USERNAME=user, DB_PASSWORD=password, MYSQL_DATABASE=database,
                            MYSQL_HOST=cfg.mysql_host, MYSQL_PORT=str(cfg.mysql_port))
            for attempt in range(2):
                subprocess.run([sys.executable, str(ROOT / "scripts/seed-v2-demo-catalog.py"), "--apply"],
                               cwd=ROOT, env=seed_env, check=True, stdout=subprocess.DEVNULL)
                with connection.cursor() as cursor:
                    cursor.execute("SELECT id,attribute_schema,attribute_schema_version FROM categories ORDER BY id")
                    schemas = cursor.fetchall()
                    cursor.execute("SELECT id,attributes,attributes_version FROM products ORDER BY id")
                    attributes = cursor.fetchall()
                if attempt == 0:
                    initial = (schemas, attributes)
                else:
                    assert (schemas, attributes) == initial
            with connection.cursor() as cursor:
                cursor.execute("SELECT id,price,stock,sold_count FROM products WHERE id<=10 ORDER BY id")
                assert cursor.fetchall() == original
                cursor.execute("SELECT version,success FROM flyway_schema_history WHERE version IN ('1','2','3','4','5','6','7') ORDER BY version")
                assert cursor.fetchall() == tuple((str(i), 1) for i in range(1, 8))
            if recommendation_demo:
                # 明确标记的人工快照，仅测试 Agent 与 Java 策略契约；统计订单过滤另由 Java 集成测覆盖。
                with connection.cursor() as cursor:
                    cursor.execute("SELECT id FROM products WHERE JSON_UNQUOTE(JSON_EXTRACT(attributes,'$.product_type'))='smartphone' ORDER BY price,id")
                    phones=[row[0] for row in cursor.fetchall()]
                    assert len(phones)>=2
                    metric=str(uuid.uuid4())
                    cursor.execute("INSERT INTO om_sales_metric_runs(id,refresh_key,data_kind,status,window_start,window_end,as_of,completed_at) VALUES(%s,%s,'DEMO','COMPLETE',UTC_TIMESTAMP()-INTERVAL 30 DAY,UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP())",(metric,'DEMO:agent-fixture:'+metric))
                    for index,pid in enumerate(phones):
                        cursor.execute("INSERT INTO om_sales_metric_items(metric_run_id,product_id,units_30d) VALUES(%s,%s,%s)",(metric,pid,20-index))
            print("PASS 临时库 V1—V7 / dev validate / 演示脚本幂等与旧数据保留", flush=True)
            login = urllib.request.Request(env["V2_API_BASE"] + "/users/login",
                                           data=json.dumps({"username": "admin", "password": "password"}).encode(),
                                           headers={"Content-Type": "application/json"})
            with urllib.request.urlopen(login, timeout=5) as response:
                env["V2_API_ADMIN_JWT"] = json.load(response)["data"]
            scripts=("serve-v2-frontend-check.py",) if frontend else ("check-v2-agent-strategies.py",) if recommendation_demo else ("check-v2-agent-recommendation.py",) if agent_only else ("check-v2-agent-api.py", "check-v2-confirmation-api.py",
                           "check-v2-multi-option-api.py", "check-v2-recommendation-api.py", "check-v2-agent-foundation.py",
                           "check-v2-agent-recommendation.py")
            for script in scripts:
                subprocess.run([sys.executable, str(ROOT / "scripts" / script)], cwd=ROOT, env=env, check=True)
    finally:
        if process is not None and process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        if created:
            with connection.cursor() as cursor:
                cursor.execute(f"DROP DATABASE `{database}`")
            print("PASS 已清理本轮临时库及后端进程", flush=True)
        connection.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--live-model", action="store_true", help="额外执行一次真实模型基础对话探针")
    parser.add_argument('--recommendation-demo',action='store_true',help='仅在唯一临时库中验证三策略及人工 DEMO 事实夹具')
    parser.add_argument('--agent-only',action='store_true',help='仅执行第四批 Agent 选购验收，仍创建独立临时库')
    parser.add_argument('--frontend',action='store_true',help='启动隔离 Vue/Agent 供浏览器验收，写入 .runtime/batch5-browser.stop 后清理')
    args=parser.parse_args()
    main(args.live_model,args.recommendation_demo,args.agent_only,args.frontend)
