r"""v2 确认流程 HTTP 验收（第二层 C）。

用法（Java 与 MySQL 已按 development.md 启动后）：
    set V2_API_BASE=http://127.0.0.1:8080/api
    set AGENT_SERVICE_TOKEN=<本地 .env 中的服务凭证>
    agent-service\.venv\Scripts\python.exe scripts\check-v2-confirmation-api.py

只使用公开接口：注册临时账号、创建会话、run、任务与方案，准备确认、批准、重放、
放弃、跨账号读取，并验证旧公开下单入口拒绝 om2_ 保留意图。
不读取、不打印任何凭证文件；服务凭证只从环境变量获取。
"""
import json
import os
import sys
import urllib.error
import urllib.request
import uuid
from pathlib import Path

root = Path(__file__).resolve().parents[1]
try:  # 本地 .env 提供 DB 与服务凭证；脚本不打印任何凭证
    from dotenv import load_dotenv
    load_dotenv(root / ".env")
except ImportError:
    pass

BASE = os.environ.get("V2_API_BASE", "http://127.0.0.1:8080/api").rstrip("/")
SERVICE = os.environ.get("AGENT_SERVICE_TOKEN", "")
if len(SERVICE.encode()) < 32:
    print("缺少 AGENT_SERVICE_TOKEN（至少 32 字节），请先从本地 .env 注入环境变量")
    raise SystemExit(2)

ok = 0
fail = 0
PASSWORD = "V2Check!a1"


def call(method, path, body=None, jwt=None, headers=None):
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(BASE + path, data=data, method=method)
    request.add_header("Content-Type", "application/json")
    if jwt:
        request.add_header("Authorization", "Bearer " + jwt)
    for key, value in (headers or {}).items():
        request.add_header(key, value)
    try:
        with urllib.request.urlopen(request) as response:
            return response.status, json.loads(response.read().decode() or "{}")
    except urllib.error.HTTPError as error:
        payload = error.read().decode()
        try:
            return error.code, json.loads(payload or "{}")
        except json.JSONDecodeError:
            return error.code, {"raw": payload}


def check(name, condition, detail=""):
    global ok, fail
    if condition:
        ok += 1
        print(f"PASS  {name}")
    else:
        fail += 1
        print(f"FAIL  {name} :: {detail}")


def error_code(body):
    return (body.get("data") or {}).get("errorCode")


def register(username):
    status, body = call("POST", "/users/register", {
        "username": username, "password": PASSWORD, "email": username + "@example.com"})
    if status != 200:
        raise SystemExit(f"注册失败: {status} {body}")
    status, body = call("POST", "/users/login", {"username": username, "password": PASSWORD})
    if status != 200:
        raise SystemExit(f"登录失败: {status} {body}")
    return body["data"]


def candidates():
    status, body = call("GET", "/v2/agent/catalog/products?size=50", jwt=jwt, headers=service_headers)
    if status != 200:
        raise SystemExit(f"候选读取失败: {status} {body}")
    return [item for item in body["data"]["products"] if item["stock"] > 0][:2]


def build_task(conversation_id, run_id, run_owner, products):
    items = []
    requirements = []
    for product in products:
        requirement_id = str(uuid.uuid4())
        requirements.append({
            "requirementId": requirement_id,
            "categoryId": product["categoryId"],
            "productType": product["productType"],
            "quantity": 1,
            "constraints": [],
            "preferences": [],
        })
        items.append({"productId": product["productId"],
                      "requirementAllocations": [{"requirementId": requirement_id, "quantity": 1}]})
    requirement_body = {"schemaVersion": 1, "items": requirements,
                        "compatibilityRules": [], "ranking": "PRICE_ASC"}
    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/tasks",
                        {"clientRequestId": str(uuid.uuid4()), "budget": "99999.00",
                         "requirements": requirement_body},
                        jwt=jwt, headers={**service_headers, "X-Agent-Run-Id": run_id,
                                          "X-Agent-Run-Owner": run_owner})
    if status != 200:
        raise SystemExit(f"创建任务失败: {status} {body}")
    task = body["data"]
    status, body = call("POST", f"/v2/agent/tasks/{task['id']}/plans",
                        {"clientRequestId": str(uuid.uuid4()), "expectedTaskVersion": task["version"],
                         "items": items},
                        jwt=jwt, headers={**service_headers, "X-Agent-Run-Id": run_id,
                                          "X-Agent-Run-Owner": run_owner})
    if status != 200:
        raise SystemExit(f"保存方案失败: {status} {body}")
    return task["id"], body["data"]["id"], body["data"]["taskVersion"], body["data"]["totalAmount"]


def new_conversation(run_text):
    conversation_id = str(uuid.uuid4())
    status, body = call("POST", "/v2/agent/conversations",
                        {"clientRequestId": conversation_id, "title": "C 批确认验收"},
                        jwt=jwt, headers=service_headers)
    if status != 200:
        raise SystemExit(f"创建会话失败: {status} {body}")
    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs",
                        {"clientRequestId": str(uuid.uuid4()), "text": run_text},
                        jwt=jwt, headers=service_headers)
    if status != 200:
        raise SystemExit(f"创建 run 失败: {status} {body}")
    return conversation_id, body["data"]["runId"], body["data"]["runOwner"]


username = "v2conf_" + uuid.uuid4().hex[:10]
jwt = register(username)
service_headers = {"X-Agent-Service-Token": SERVICE}

status, body = call("POST", "/addresses", {
    "name": "张三", "phone": "13812345678", "province": "广东省", "city": "深圳市",
    "district": "南山区", "address": "科技园南路 88 号 3 栋 501", "isDefault": 1}, jwt=jwt)
check("创建收货地址", status == 200 and body["data"]["id"], (status, body))
address_id = body["data"]["id"]

products = candidates()
if len(products) < 2:
    raise SystemExit("候选商品不足 2 件，请先执行 scripts/seed-v2-demo-catalog.py")

for product in products:
    status, body = call("POST", "/shopping-cart/add", {"productId": product["productId"], "quantity": 1}, jwt=jwt)
    check("验收商品预先加入购物车", status == 200, status)

# ---- 批准成功与回执重放 ----
conversation_id, run_id, run_owner = new_conversation("帮我买这两件商品")
task_id, plan_id, task_version, total = build_task(conversation_id, run_id, run_owner, products)

status, body = call("POST", f"/v2/agent/tasks/{task_id}/confirmations",
                    {"expectedTaskVersion": task_version, "planId": plan_id,
                     "addressId": address_id, "paymentMethod": "DEMO", "remark": "验收备注"},
                    jwt=jwt, headers={**service_headers, "X-Agent-Run-Id": run_id,
                                      "X-Agent-Run-Owner": run_owner})
check("准备确认返回 PENDING 与 47 字符 token",
      status == 200 and body["data"]["status"] == "PENDING"
      and len(body["data"]["token"]) == 47 and body["data"]["token"].startswith("om2_")
      and body["data"]["totalAmount"] == total,
      (status, body))
token = body["data"]["token"]
confirmation_id = body["data"]["id"]
check("确认展示脱敏收货信息",
      body["data"]["shippingSummary"]["phone"] == "138****5678"
      and "****" in body["data"]["shippingSummary"]["address"],
      body["data"]["shippingSummary"])

status, body = call("GET", f"/v2/agent/confirmations/{confirmation_id}?conversationId={conversation_id}",
                    jwt=jwt, headers=service_headers)
check("仅保存 confirmationId 也可恢复所属用户确认交互",
      status == 200 and body["data"]["confirmation"]["token"] == token, status)
status, body = call("GET", f"/v2/agent/confirmations/{token}?conversationId={conversation_id}", jwt=jwt)
check("有 JWT 但缺少服务凭证不能读取确认", status == 403, status)

status, body = call("POST", f"/v2/agent/confirmations/{token}/decision",
                    {"conversationId": conversation_id, "approved": True}, jwt=jwt, headers=service_headers)
check("批准下单返回 EXECUTED 与订单",
      status == 200 and body["data"]["status"] == "EXECUTED"
      and body["data"]["orderSummary"]["orderId"],
      (status, body))
order_id = body["data"]["orderSummary"]["orderId"]
total_amount = body["data"]["orderSummary"]["totalAmount"]

status, body = call("POST", f"/v2/agent/confirmations/{token}/decision",
                    {"conversationId": conversation_id, "approved": True}, jwt=jwt, headers=service_headers)
check("重复批准返回同一订单",
      status == 200 and body["data"]["orderSummary"]["orderId"] == order_id, (status, body))

status, body = call("GET", f"/v2/agent/confirmations/{token}?conversationId={conversation_id}",
                    jwt=jwt, headers=service_headers)
check("按原 token 只读恢复同一订单",
      status == 200 and body["data"]["confirmation"]["status"] == "EXECUTED"
      and body["data"]["orderSummary"]["orderId"] == order_id
      and body["data"]["expired"] is False,
      (status, body))

status, body = call("GET", f"/v2/agent/tasks/{task_id}", jwt=jwt, headers=service_headers)
check("任务 COMPLETED 并关联订单",
      status == 200 and body["data"]["task"]["status"] == "COMPLETED"
      and body["data"]["task"]["orderSummary"]["orderId"] == order_id,
      (status, body))

# 订单金额与快照一致，且购物车已清理
status, body = call("GET", f"/orders/{order_id}", jwt=jwt)
check("订单金额与确认快照一致",
      status == 200 and abs(float(body["data"]["finalAmount"]) - float(total_amount)) < 0.005,
      (status, body))
status, body = call("GET", "/shopping-cart", jwt=jwt)
check("下单后购物车不含已购商品",
      status == 200 and all(item["productId"] not in [p["productId"] for p in products]
                            for item in (body["data"] or [])),
      (status, body))

# ---- 放弃后再次确认 ----
conversation2, run2, owner2 = new_conversation("第二笔，先准备再放弃")
task2, plan2, version2, _ = build_task(conversation2, run2, owner2, products)
status, body = call("POST", f"/v2/agent/tasks/{task2}/confirmations",
                    {"expectedTaskVersion": version2, "planId": plan2, "addressId": address_id,
                     "paymentMethod": "DEMO"},
                    jwt=jwt, headers={**service_headers, "X-Agent-Run-Id": run2,
                                      "X-Agent-Run-Owner": owner2})
token2 = body["data"]["token"]
status, body = call("POST", f"/v2/agent/confirmations/{token2}/decision",
                    {"conversationId": conversation2, "approved": False}, jwt=jwt, headers=service_headers)
check("放弃确认返回 CANCELLED", status == 200 and body["data"]["status"] == "CANCELLED", (status, body))
status, body = call("POST", f"/v2/agent/confirmations/{token2}/decision",
                    {"conversationId": conversation2, "approved": False}, jwt=jwt, headers=service_headers)
check("重复放弃幂等返回 200 CANCELLED", status == 200 and body["data"]["status"] == "CANCELLED", status)
status, body = call("POST", f"/v2/agent/confirmations/{token2}/decision",
                    {"conversationId": conversation2, "approved": True}, jwt=jwt, headers=service_headers)
check("已放弃确认再批准返回 409 CONFIRMATION_CANCELLED",
      status == 409 and error_code(body) == "CONFIRMATION_CANCELLED", (status, body))
status, body = call("GET", f"/v2/agent/tasks/{task2}", jwt=jwt, headers=service_headers)
check("放弃后任务仍为 PLAN_READY",
      status == 200 and body["data"]["task"]["status"] == "PLAN_READY", (status, body))

# ---- 保留意图与跨账号 ----
reserved = "om2_" + uuid.uuid4().hex + uuid.uuid4().hex[:16]
status, body = call("POST", "/orders", {
    "addressId": address_id, "paymentMethod": "DEMO", "idempotencyKey": reserved,
    "items": [{"productId": products[0]["productId"], "quantity": 1}]}, jwt=jwt)
check("旧公开下单入口返回 RESERVED_INTENT_KEY（400）",
      status == 400 and error_code(body) == "RESERVED_INTENT_KEY", (status, body))
status, body = call("POST", "/orders", {
    "addressId": address_id, "paymentMethod": "DEMO", "idempotencyKey": reserved.upper(),
    "items": [{"productId": products[0]["productId"], "quantity": 1}]}, jwt=jwt)
check("旧公开下单入口也拒绝大写保留意图",
      status == 400 and error_code(body) == "RESERVED_INTENT_KEY", (status, body))

other_jwt = register("v2conf_other_" + uuid.uuid4().hex[:8])
status, body = call("GET", f"/v2/agent/confirmations/{token}?conversationId={conversation_id}",
                    jwt=other_jwt, headers=service_headers)
check("跨账号读取确认返回 404", status == 404, (status, body))
status, body = call("GET", f"/v2/agent/confirmations/{confirmation_id}?conversationId={conversation_id}",
                    jwt=other_jwt, headers=service_headers)
check("按 confirmationId 恢复也拒绝跨账号", status == 404, status)
status, body = call("POST", f"/v2/agent/confirmations/{token}/decision",
                    {"conversationId": conversation_id, "approved": True},
                    jwt=other_jwt, headers=service_headers)
check("跨账号批准确认返回 404", status == 404, (status, body))

# ---- 缺 run 头不能准备确认 ----
status, body = call("POST", f"/v2/agent/tasks/{task2}/confirmations",
                    {"expectedTaskVersion": version2, "planId": plan2, "addressId": address_id,
                     "paymentMethod": "DEMO"}, jwt=jwt, headers=service_headers)
check("准备确认缺少 run 头返回 409 RUN_LEASE_LOST",
      status == 409 and error_code(body) == "RUN_LEASE_LOST", (status, body))

print(f"\n合计：通过 {ok} 项，失败 {fail} 项")
sys.exit(0 if fail == 0 else 1)
