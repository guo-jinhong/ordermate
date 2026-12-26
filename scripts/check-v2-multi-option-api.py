r"""v2 多候选 HTTP 验收（Java 增量第一批）。

用法（由 scripts/run-v2-java-http-check.py 在唯一临时库、随机端口下自动调用）：
    set V2_API_BASE=http://127.0.0.1:<port>/api
    set AGENT_SERVICE_TOKEN=<临时服务凭证>
    agent-service\.venv\Scripts\python.exe scripts\check-v2-multi-option-api.py

只走公开 HTTP：激活 MULTI、发布 1—3 套、显式选择、确认隔离、共同需求更新、
旧入口模式隔离、幂等重放、归属校验与一次成交。换荐接口本批不开放，不做 HTTP 验收。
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

BASE = os.environ.get("V2_API_BASE", "http://127.0.0.1:8080/api").rstrip("/")
SERVICE = os.environ.get("AGENT_SERVICE_TOKEN", "")
if len(SERVICE.encode()) < 32:
    print("缺少 AGENT_SERVICE_TOKEN（至少 32 字节），请先从环境变量注入")
    raise SystemExit(2)

PASSWORD = "V2Check!a1"
ok = 0
fail = 0


def call(method, path, body=None, jwt=None, headers=None):
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(BASE + path, data=data, method=method)
    request.add_header("Content-Type", "application/json")
    request.add_header("X-Forwarded-For", "127.0.0.2")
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


def catalog():
    status, body = call("GET", "/v2/agent/catalog/products?size=50", jwt=jwt, headers=service)
    if status != 200:
        raise SystemExit(f"候选读取失败: {status} {body}")
    return [item for item in body["data"]["products"] if item["stock"] >= 2]


def same_type(products):
    """同品类同类型商品可互相替换，用来构造不同组合。"""
    buckets = {}
    for product in products:
        buckets.setdefault((product["categoryId"], product["productType"]), []).append(product)
    for items in buckets.values():
        if len(items) >= 3:
            return items[:3]
    for items in buckets.values():
        if len(items) >= 2:
            return items[:2]
    raise SystemExit("同品类同类型商品不足 2 件，请先执行 scripts/seed-v2-demo-catalog.py")


def new_run(conversation_id, text):
    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs",
                        {"clientRequestId": str(uuid.uuid4()), "text": text}, jwt=jwt, headers=service)
    if status != 200:
        raise SystemExit(f"创建 run 失败: {status} {body}")
    return body["data"]["runId"], body["data"]["runOwner"]


def new_task(products, mode=None, two_requirements=False):
    conversation_id = str(uuid.uuid4())
    status, body = call("POST", "/v2/agent/conversations",
                        {"clientRequestId": conversation_id, "title": "多候选验收"},
                        jwt=jwt, headers=service)
    if status != 200:
        raise SystemExit(f"创建会话失败: {status} {body}")
    run_id, run_owner = new_run(conversation_id, "帮我挑一件同类商品")
    requirement_id = str(uuid.uuid4())
    first = products[0]
    requirements = {"schemaVersion": 1,
                    "items": [{"requirementId": requirement_id,
                               "categoryId": first["categoryId"],
                               "productType": first["productType"],
                               "quantity": 1, "constraints": [], "preferences": []}],
                    "compatibilityRules": [], "ranking": "PRICE_ASC"}
    if two_requirements:
        requirements["items"].append(dict(requirements["items"][0], requirementId=str(uuid.uuid4())))
    create_body = {"clientRequestId": str(uuid.uuid4()), "budget": "99999.00", "requirements": requirements}
    if mode is not None:
        create_body["recommendationMode"] = mode
    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/tasks", create_body,
                        jwt=jwt, headers={**service, "X-Agent-Run-Id": run_id,
                                          "X-Agent-Run-Owner": run_owner})
    if status != 200:
        raise SystemExit(f"创建任务失败: {status} {body}")
    return {"conversationId": conversation_id, "runId": run_id, "runOwner": run_owner,
            "task": body["data"], "requirementId": requirement_id, "requirements": requirements}


def task_headers(task, with_run=True):
    return {**service, "X-Agent-Run-Id": task["runId"],
            "X-Agent-Run-Owner": task["runOwner"]} if with_run else dict(service)


def reload_task(task):
    status, body = call("GET", f"/v2/agent/tasks/{task['task']['id']}", jwt=jwt, headers=service)
    if status != 200:
        raise SystemExit(f"读取任务失败: {status} {body}")
    return body["data"]["task"]


def slot_item(task, product, quantity=1):
    return {"productId": product["productId"],
            "requirementAllocations": [{"requirementId": task["requirementId"], "quantity": quantity}]}



def options_view(task):
    status, body = call("GET", f"/v2/agent/tasks/{task['task']['id']}/options", jwt=jwt, headers=service)
    assert status == 200, (status, body)
    return body["data"]


def write(task, suffix, payload, method="POST", headers=None, expected=200, code=None):
    status, body = call(method, f"/v2/agent/tasks/{task['task']['id']}" + suffix, payload,
                        jwt=jwt, headers=task_headers(task) if headers is None else headers)
    check(method + " " + suffix + (" " + code if code else ""),
          status == expected and (code is None or error_code(body) == code),
          (status, error_code(body)))
    if status != expected:
        raise SystemExit("Unexpected HTTP response; see server log (credentials omitted)")
    return body.get("data")


def activate(task):
    return write(task, "/multi-mode", {"clientRequestId": str(uuid.uuid4()),
                 "expectedTaskVersion": reload_task(task)["version"]})


def slots(task, products):
    return [{"slot": i + 1, "strategy": "BUDGET", "items": [slot_item(task, p)]}
            for i, p in enumerate(products)]


def publish(task, products, request=None):
    payload = request or {"clientRequestId": str(uuid.uuid4()),
        "expectedRequirementsVersion": options_view(task)["requirementsVersion"],
        "options": slots(task, products)}
    return write(task, "/option-groups", payload), payload


def select(task, option, request=None):
    view = options_view(task)
    payload = request or {"clientRequestId": str(uuid.uuid4()),
        "expectedRequirementsVersion": view["requirementsVersion"],
        "expectedSelectionVersion": view["selectionVersion"],
        "expectedOptionRevision": option["revision"], "planId": option["planId"]}
    return write(task, f"/options/{option['id']}/select", payload, headers=service), payload


def prepare_payload(task, option):
    view = options_view(task)
    return {"clientRequestId": str(uuid.uuid4()),
        "expectedRequirementsVersion": view["requirementsVersion"],
        "expectedSelectionVersion": view["selectionVersion"], "planId": option["planId"],
        "addressId": address_id, "paymentMethod": "DEMO", "remark": "验收"}


jwt = register("v2multi_" + uuid.uuid4().hex[:10])
service = {"X-Agent-Service-Token": SERVICE}
status, body = call("POST", "/addresses", {"name": "李四", "phone": "13900001111",
    "province": "广东省", "city": "深圳市", "district": "南山区", "address": "科技园 301",
    "isDefault": 1}, jwt=jwt)
assert status == 200
address_id = body["data"]["id"]
products = same_type(catalog())

# LEGACY pending confirmation survives explicit activation and run-independent replay.
task = new_task(products)
plan = write(task, "/plans", {"clientRequestId": str(uuid.uuid4()),
    "expectedTaskVersion": reload_task(task)["version"], "items": [slot_item(task, products[0])]})
legacy = write(task, "/confirmations", {"expectedTaskVersion": reload_task(task)["version"],
    "planId": plan["id"], "addressId": address_id, "paymentMethod": "DEMO"})
activation = {"clientRequestId": str(uuid.uuid4()), "expectedTaskVersion": reload_task(task)["version"]}
result = write(task, "/multi-mode", activation)
check("激活保留原选择和确认", result["state"]["selection"]["planId"] == plan["id"]
      and result["state"]["selection"]["activeConfirmation"]["id"] == legacy["id"])
replay = write(task, "/multi-mode", activation, headers=service)
check("激活重放先于旧版本和租期", replay["operation"]["replayed"] is True)
status, body = call("POST", f"/v2/agent/confirmations/{legacy['token']}/decision",
    {"conversationId": task["conversationId"], "approved": True}, jwt=jwt, headers=service)
check("激活后旧 token 仍可成交", status == 200 and body["data"]["status"] == "EXECUTED",
      (status, error_code(body)))

# Direct MULTI creation and three distinct combinations with shared SKU across two requirements.
task = new_task(products, mode="MULTI", two_requirements=True)
check("显式创建 MULTI 任务", options_view(task)["mode"] == "MULTI")
r1, r2 = [r["requirementId"] for r in task["requirements"]["items"]]
def allocated(product, reqs):
    return {"productId": product["productId"], "requirementAllocations": [
        {"requirementId": r, "quantity": 1} for r in reqs]}
three = [
    {"slot": 1, "strategy": "BUDGET", "items": [allocated(products[0], [r1, r2])]},
    {"slot": 2, "strategy": "BUDGET", "items": [allocated(products[0], [r1]), allocated(products[1], [r2])]},
    {"slot": 3, "strategy": "BUDGET", "items": [allocated(products[1], [r1, r2])]}]
payload = {"clientRequestId": str(uuid.uuid4()), "expectedRequirementsVersion": 1, "options": three}
result = write(task, "/option-groups", payload)
check("三套共享 SKU 按各套分别校验并按 slot 排序", len(result["state"]["group"]["options"]) == 3
      and [o["slot"] for o in result["state"]["group"]["options"]] == [1, 2, 3]
      and all(o["canSelect"] for o in result["state"]["group"]["options"]))
# New strategy unavailable and nested unknown fields cannot be smuggled in.
new_task_fixture = new_task(products, mode="MULTI")
write(new_task_fixture, "/option-groups", {"clientRequestId": str(uuid.uuid4()),
    "expectedRequirementsVersion": 1, "options": [dict(slots(new_task_fixture, products)[0], strategy="NEWEST")]},
    expected=409, code="STRATEGY_UNAVAILABLE")
write(new_task_fixture, "/option-groups", {"clientRequestId": str(uuid.uuid4()),
    "expectedRequirementsVersion": 1, "options": [dict(slots(new_task_fixture, products)[0],
        evidenceContext={"searchReport": {"madeUpScore": 99}})]}, expected=400, code="INVALID_ARGUMENT")
write(new_task_fixture, "/option-groups", {"clientRequestId": str(uuid.uuid4()),
    "expectedRequirementsVersion": 1, "options": [dict(slots(new_task_fixture, products)[0],
        evidenceContext={"searchReport": {"stopReason": "x" * 270000}})]}, expected=400, code="INVALID_ARGUMENT")

# Publish separate fixtures for 1/2/3 slots. Activation does not leave a group for an empty task.
for count in range(1, len(products) + 1):
    task = new_task(products)
    activate(task)
    result, group_request = publish(task, products[:count])
    view = result["state"]
    check(f"发布 {count} 套不自动选择", view["hasOptions"] and view["selection"] is None
          and len(view["group"]["options"]) == count)
    replay = write(task, "/option-groups", group_request, headers=service)
    check("组重放返回原结果及最新 state", replay["operation"]["replayed"] is True
          and replay["operation"]["result"] == result["operation"]["result"])

published = options_view(task)["group"]["options"]
selected, select_request = select(task, published[0])
confirmation_request = prepare_payload(task, published[0])
prepared = write(task, "/selected-confirmations", confirmation_request)
confirmation = prepared["state"]["confirmation"]
check("确认响应带独立绑定与槽位", confirmation["optionId"] == published[0]["id"]
      and confirmation["optionRevision"] == published[0]["revision"]
      and confirmation["requirementsVersion"] == 1
      and confirmation["selectionVersion"] == selected["state"]["selectionVersion"] + 1)
replay = write(task, "/selected-confirmations", confirmation_request, headers=service)
check("确认重放不创建新 token、不推进版本", replay["operation"]["replayed"] is True
      and replay["state"]["confirmation"]["id"] == confirmation["id"]
      and replay["state"]["confirmation"]["token"] == confirmation["token"]
      and replay["state"]["task"]["taskVersion"] == prepared["state"]["task"]["taskVersion"])
write(task, "/selected-confirmations", dict(confirmation_request, remark="changed"),
      headers=service, expected=409, code="REQUEST_ID_CONFLICT")
write(task, "/selected-confirmations", dict(confirmation_request, expectedTaskVersion=1),
      expected=400, code="INVALID_ARGUMENT")
# Same request ID must conflict across operation types.
write(task, "/requirements", {"clientRequestId": confirmation_request["clientRequestId"],
    "expectedRequirementsVersion": 1, "budget": "99999.00", "requirements": task["requirements"]},
    method="PATCH", expected=409, code="REQUEST_ID_CONFLICT")
# A fresh request with stale selection is a conflict, not a replacement confirmation.
write(task, "/selected-confirmations", dict(confirmation_request, clientRequestId=str(uuid.uuid4())),
      expected=409, code="SELECTION_VERSION_CONFLICT")
again, _ = select(task, published[0])
check("重复选择同一套不打断确认和版本", again["state"]["selectionVersion"] == confirmation["selectionVersion"]
      and again["state"]["taskVersion"] == prepared["state"]["task"]["taskVersion"]
      and again["state"]["selection"]["activeConfirmation"]["id"] == confirmation["id"])
other_jwt = register("v2other_" + uuid.uuid4().hex[:10])
status, body = call("POST", f"/v2/agent/tasks/{task['task']['id']}/selected-confirmations",
    confirmation_request, jwt=other_jwt, headers=service)
check("跨账号确认重放返回 404", status == 404)
select(task, published[1])
status, body = call("POST", f"/v2/agent/confirmations/{confirmation['token']}/decision",
    {"conversationId": task["conversationId"], "approved": True}, jwt=jwt, headers=service)
check("切换选择后旧确认不能成交", status == 409)

# Whole requirements update and replay, including versions > 3.
for _ in range(3):
    view = options_view(task)
    payload = {"clientRequestId": str(uuid.uuid4()),
        "expectedRequirementsVersion": view["requirementsVersion"],
        "budget": "99999.00", "requirements": task["requirements"]}
    updated = write(task, "/requirements", payload, method="PATCH")
    replay = write(task, "/requirements", payload, method="PATCH", headers=service)
    check("需求重放不重复递增并清空组", updated["state"]["requirementsVersion"] == view["requirementsVersion"] + 1
          and replay["state"]["requirementsVersion"] == updated["state"]["requirementsVersion"]
          and not updated["state"]["hasOptions"])
result, _ = publish(task, products[:2])
check("需求版本超过 3 仍可发布", result["state"]["requirementsVersion"] == 4)
view = options_view(task)
write(task, "/plans", {"clientRequestId": str(uuid.uuid4()),
    "expectedTaskVersion": reload_task(task)["version"], "items": [slot_item(task, products[0])]},
    expected=409, code="TASK_MODE_CONFLICT")
write(task, "/confirmations", {"expectedTaskVersion": reload_task(task)["version"],
    "planId": view["group"]["options"][0]["planId"], "addressId": address_id, "paymentMethod": "DEMO"},
    expected=409, code="TASK_MODE_CONFLICT")
write(task, "", {"expectedTaskVersion": reload_task(task)["version"],
    "budget": "99999.00", "requirements": task["requirements"]}, method="PATCH",
    expected=409, code="TASK_MODE_CONFLICT")
selected_option = view["group"]["options"][0]
select(task, selected_option)
payload = prepare_payload(task, selected_option)
result = write(task, "/selected-confirmations", payload)
token = result["state"]["confirmation"]["token"]
orders = []
for _ in range(2):
    status, body = call("POST", f"/v2/agent/confirmations/{token}/decision",
        {"conversationId": task["conversationId"], "approved": True}, jwt=jwt, headers=service)
    check("批准/重复批准返回原订单", status == 200 and body["data"]["status"] == "EXECUTED")
    orders.append(body["data"]["orderSummary"]["orderId"])
check("一次成交", orders[0] == orders[1])
replay = write(task, "/selected-confirmations", payload, headers=service)
check("成交后准备请求重放仍返回原确认", replay["state"]["confirmation"]["status"] == "EXECUTED")
other = view["group"]["options"][1]
fresh = {"clientRequestId": str(uuid.uuid4()), "expectedRequirementsVersion": 4,
    "expectedSelectionVersion": options_view(task)["selectionVersion"],
    "expectedOptionRevision": other["revision"], "planId": other["planId"]}
write(task, f"/options/{other['id']}/select", fresh, headers=service, expected=409, code="TASK_CLOSED")
print(f"合计：通过 {ok} 项，失败 {fail} 项")
sys.exit(0 if fail == 0 else 1)
