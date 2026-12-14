"""在 Windows 本机启动已有工程，验证三端连通、健康脱敏与双向内部鉴权。"""
from contextlib import ExitStack
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import build_opener, ProxyHandler, Request
from uuid import uuid4

from dotenv import dotenv_values

ROOT = Path(__file__).resolve().parents[1]
HTTP = build_opener(ProxyHandler({}))


def stop(process):
    """停止本次测试启动的进程及其子进程，等待它们退出。"""
    if process.poll() is None:
        subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
        process.wait(timeout=10)


def request(port, path, token=None, expected=200):
    """发起回环 HTTP 请求并核对状态码、追踪标识和鉴权错误格式。"""
    trace = f"req-{uuid4().hex}"
    headers = {"X-Request-Id": trace}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    try:
        response = HTTP.open(Request(f"http://127.0.0.1:{port}{path}", headers=headers), timeout=8)
    except HTTPError as error:
        response = error
    with response:
        if response.status != expected:
            raise RuntimeError(f"{port}{path} 返回 {response.status}，预期 {expected}")
        mime = response.headers.get_content_type()
        payload = json.load(response)
        if payload.get("requestId") != trace or response.headers.get("X-Request-Id") != trace:
            raise RuntimeError(f"{port} 的请求标识不一致")
        if expected == 401 and (mime != "application/problem+json" or payload.get("status") != 401):
            raise RuntimeError(f"{port} 的鉴权错误格式不正确")
        return payload.get("data", {})


def verify():
    """启动三个工程，验证数据库连通与双向鉴权，随后清理测试进程。"""
    backend = ROOT / "backend"
    ai = ROOT / "ai-service"
    frontend = ROOT / "frontend"
    java = Path(os.environ["JAVA_HOME"]) / "bin/java.exe"
    node = shutil.which("node")
    jars = list((backend / "target").glob("*.jar"))
    if len(jars) != 1 or not java.is_file() or not node:
        raise RuntimeError("请先配置 JAVA_HOME、安装 Node 并打包后端")
    ports = (8001, 8080, 5173)
    # 先同时占用并释放三个本机端口，避免接入开发者已启动的进程。
    with ExitStack() as sockets:
        for port in ports:
            probe = sockets.enter_context(socket.socket())
            probe.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            probe.bind(("127.0.0.1", port))

    local = dotenv_values(ai / ".env") | dict(os.environ)
    forward = local.get("INBOUND_SERVICE_TOKEN")
    reverse = local.get("OUTBOUND_SERVICE_TOKEN")
    if not forward or not reverse or forward == reverse:
        raise RuntimeError("请配置 AI 工程的两枚独立凭证")
    services = [
        (ai, [ai / ".venv/Scripts/python.exe", "-m", "uvicorn", "main:app", "--host", "127.0.0.1", "--port", "8001"],
         {}),
        (backend, [java, "-jar", jars[0]], {"SERVER_ADDRESS": "127.0.0.1", "SERVER_PORT": "8080",
         "AI_SERVICE_BASE_URL": "http://127.0.0.1:8001"}),
        (frontend, [node, "node_modules/vite/bin/vite.js", "--strictPort"], {}),
    ]
    with tempfile.TemporaryDirectory() as log_dir, ExitStack() as running:
        processes = []
        for cwd, command, overrides in services:
            log = running.enter_context((Path(log_dir) / f"{cwd.name}.log").open("wb"))
            process = subprocess.Popen(command, cwd=cwd, env=os.environ | overrides, stdout=log,
                                       stderr=subprocess.STDOUT, creationflags=subprocess.CREATE_NO_WINDOW)
            running.callback(stop, process)
            processes.append((cwd.name, process))
        deadline = time.monotonic() + 60
        last_error = ""
        while time.monotonic() < deadline:
            for name, process in processes:
                if process.poll() is not None:
                    raise RuntimeError(f"{name} 提前退出，请在工程目录单独启动并检查本地配置")
            try:
                health = request(5173, "/api/v1/health")
                if health.get("status") == "UP":
                    break
                last_error = "健康状态为 " + str(health.get("status"))
            except (URLError, TimeoutError, RuntimeError, ValueError) as error:
                last_error = str(error)
            time.sleep(0.5)
        else:
            raise RuntimeError(f"等待三端就绪超时。{last_error}")
        db = health.get("database") or {}
        ai_svc = health.get("aiService") or {}
        if db.get("status") != "UP" or ai_svc.get("status") != "UP":
            raise RuntimeError("公开健康检查下级依赖状态异常")
        if "schema" in db or "tableCount" in db or "storage" in health:
            raise RuntimeError("匿名健康检查未正确脱敏数据库或存储明细")
        for port, token in [(8001, forward), (8080, reverse)]:
            request(port, "/internal/v1/health", expected=401)
            if request(port, "/internal/v1/health", token)["status"] != "UP":
                raise RuntimeError(f"{port} 内部服务未就绪")
        print("三端联动通过。匿名健康检查已脱敏、请求标识与双向内部服务凭证均已核对。")


if __name__ == "__main__":
    verify()
