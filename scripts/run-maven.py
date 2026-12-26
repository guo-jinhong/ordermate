"""从任意目录运行 Maven：沿用 Agent 的 .env 加载规则，保留 Maven 参数和退出码。"""
import os
from pathlib import Path
import subprocess
import sys


def main():
    root = Path(__file__).resolve().parents[1]
    sys.path.insert(0, str(root / "agent-service"))
    import app.config  # 加载项目 .env；已有进程环境变量优先。

    env = os.environ.copy()
    java_home = Path(env["JAVA_HOME"]) if env.get("JAVA_HOME") else None
    # 兼容旧终端把 JAVA_HOME 指向 bin；不改用户全局环境或 .env。
    if java_home and java_home.name.lower() == "bin" and (java_home / "javac.exe").is_file():
        env["JAVA_HOME"] = str(java_home.parent)
    command = (["cmd.exe", "/d", "/c", ".\\mvnw.cmd"] if os.name == "nt" else ["./mvnw"])
    return subprocess.call(command + sys.argv[1:], cwd=root, env=env)


if __name__ == "__main__":
    raise SystemExit(main())
