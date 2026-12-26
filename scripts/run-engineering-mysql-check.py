"""使用现有 MySQL 配置，在独立临时库验证迁移、锁、幂等及回滚；不打印凭证。"""
import os
import re
from pathlib import Path
import subprocess
import sys
import uuid

root = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(root / "agent-service"))
from app.config import Settings
import pymysql

cfg = Settings.from_env()
check_user = os.getenv("ORDERMATE_MYSQL_CHECK_USER", cfg.mysql_user)
check_password = os.getenv("ORDERMATE_MYSQL_CHECK_PASSWORD", cfg.mysql_password)
database = "ordermate_check_" + uuid.uuid4().hex
env = os.environ.copy()
# 迁移环境可能把 JAVA_HOME 指向 JDK 的 bin，Maven 需要 JDK 根目录。
java_home = Path(env["JAVA_HOME"]) if env.get("JAVA_HOME") else None
if java_home and java_home.name.lower() == "bin" and (java_home / "javac.exe").is_file():
    env["JAVA_HOME"] = str(java_home.parent)
env.update(ORDERMATE_MYSQL_CHECK="1", ORDERMATE_MYSQL_TEST_SCHEMA=database,
           ORDERMATE_MYSQL_JDBC_BASE=f"jdbc:mysql://{cfg.mysql_host}:{cfg.mysql_port}",
           ORDERMATE_MYSQL_USER=check_user, ORDERMATE_MYSQL_PASSWORD=check_password)
maven_command = ["cmd.exe", "/d", "/c", ".\\mvnw.cmd", "test", "-q"]
if len(sys.argv)>1:
    if len(sys.argv)!=2 or not re.fullmatch(r"[A-Za-z0-9_,#*]+",sys.argv[1]):
        raise SystemExit("仅接受一个测试类/方法筛选参数")
    maven_command.append("-Dtest="+sys.argv[1])

docker_api_version = os.getenv("ORDERMATE_DOCKER_API_VERSION")
if docker_api_version:
    maven_command.append(f"-DargLine=-Dapi.version={docker_api_version}")
try:
    result = subprocess.run(maven_command, cwd=root, env=env)
finally:
    # Spring 初始化失败时 AfterAll 可能不运行；仅回收本次生成的唯一测试库。
    connection = pymysql.connect(host=cfg.mysql_host, port=int(cfg.mysql_port), user=check_user,
                                 password=check_password, connect_timeout=3)
    try:
        with connection.cursor() as cursor:
            cursor.execute(f"DROP DATABASE IF EXISTS `{database}`")
    finally:
        connection.close()
raise SystemExit(result.returncode)
