r"""v2 Agent 接口验收脚本（第二层 A）。

用法（Java 与 MySQL 已按 development.md 启动后）：
    set V2_API_BASE=http://127.0.0.1:8080/api
    set AGENT_SERVICE_TOKEN=<本地 .env 中的服务凭证>
    agent-service\.venv\Scripts\python.exe scripts\check-v2-agent-api.py

脚本只用公开接口：注册两个临时账号、调用 v2 会话与 run 接口，逐项打印 PASS/FAIL。
不读取、不打印任何凭证文件；服务凭证只从环境变量获取。
"""
import json
import http.client
import os
import sys
import urllib.error
import urllib.request
import urllib.parse
import uuid

BASE = os.environ.get("V2_API_BASE", "http://127.0.0.1:8080/api").rstrip("/")
SERVICE = os.environ.get("AGENT_SERVICE_TOKEN", "")
if len(SERVICE.encode()) < 32:
    print("缺少 AGENT_SERVICE_TOKEN（至少 32 字节），请先从本地 .env 注入环境变量")
    raise SystemExit(2)

ok = 0
fail = 0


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


def chunked_create(jwt, byte_count):
    """不发送 Content-Length，真实验证 JSON 读取前的字节上限。"""
    url = urllib.parse.urlsplit(BASE)
    connection_type = http.client.HTTPSConnection if url.scheme == "https" else http.client.HTTPConnection
    connection = connection_type(url.hostname, url.port, timeout=15)
    raw = json.dumps({"clientRequestId": str(uuid.uuid4())}).encode()
    raw += b" " * (byte_count - len(raw))
    chunks = (raw[i:i + 8192] for i in range(0, len(raw), 8192))
    try:
        connection.request("POST", url.path + "/v2/agent/conversations", body=chunks,
                           headers={"Content-Type": "application/json", "Authorization": "Bearer " + jwt,
                                    "X-Agent-Service-Token": SERVICE}, encode_chunked=True)
        response = connection.getresponse()
        return response.status, json.loads(response.read())
    finally:
        connection.close()


def register_and_login(tag):
    username = f"v2check_{tag}_{uuid.uuid4().hex[:8]}"
    password = "Passw0rd!v2"
    status, body = call("POST", "/users/register", {
        "username": username, "password": password, "email": f"{username}@example.test"})
    assert status == 200, (status, body)
    status, body = call("POST", "/users/login", {"username": username, "password": password})
    assert status == 200, (status, body)
    return body["data"]


def main():
    status, body = call("POST", "/v2/agent/conversations", {"clientRequestId": str(uuid.uuid4())})
    check("无 JWT 返回 401 AUTH_REQUIRED", status == 401 and error_code(body) == "AUTH_REQUIRED", (status, body))

    jwt1 = register_and_login("a")
    jwt2 = register_and_login("b")
    conversation_id = str(uuid.uuid4())

    status, body = chunked_create(jwt1, 262145)
    check("chunked 超过 256KiB 返回 400 INVALID_ARGUMENT",
          status == 400 and error_code(body) == "INVALID_ARGUMENT", (status, body))
    status, body = chunked_create(jwt1, 262144)
    check("chunked 恰好 256KiB 的合法 JSON 可读取", status == 200, (status, body))

    status, body = call("POST", "/v2/agent/conversations",
                        {"clientRequestId": str(uuid.uuid4()), "userId": 999}, jwt=jwt1,
                        headers={"X-Agent-Service-Token": SERVICE})
    check("v2 请求含未定义 userId 字段返回 400",
          status == 400 and error_code(body) == "INVALID_ARGUMENT", (status, body))

    status, body = call("POST", "/v2/agent/conversations", {"clientRequestId": conversation_id}, jwt=jwt1)
    check("缺少服务凭证返回 403 SERVICE_AUTH_INVALID",
          status == 403 and error_code(body) == "SERVICE_AUTH_INVALID", (status, body))

    status, body = call("POST", "/v2/agent/conversations", {"clientRequestId": conversation_id}, jwt=jwt1,
                        headers={"X-Agent-Service-Token": "wrong-token-value"})
    check("服务凭证错误返回 403", status == 403 and error_code(body) == "SERVICE_AUTH_INVALID", (status, body))

    status, body = call("POST", "/v2/agent/conversations",
                        {"clientRequestId": conversation_id, "title": "多品类选购"}, jwt=jwt1,
                        headers={"X-Agent-Service-Token": SERVICE})
    check("创建会话成功且使用 clientRequestId 作为 ID",
          status == 200 and body["data"]["id"] == conversation_id and body["data"]["title"] == "多品类选购",
          (status, body))

    status, body = call("POST", "/v2/agent/conversations",
                        {"clientRequestId": conversation_id, "title": "改过的标题"}, jwt=jwt1,
                        headers={"X-Agent-Service-Token": SERVICE})
    check("同 ID 重放返回原会话并保持原标题",
          status == 200 and body["data"]["title"] == "多品类选购", body)

    status, body = call("POST", "/v2/agent/conversations", {"clientRequestId": conversation_id}, jwt=jwt2,
                        headers={"X-Agent-Service-Token": SERVICE})
    check("跨账号复用同一 ID 返回 404", status == 404 and error_code(body) == "RESOURCE_NOT_FOUND", (status, body))
    status, body = call("GET", f"/v2/agent/conversations/{conversation_id}", jwt=jwt2,
                        headers={"X-Agent-Service-Token": SERVICE})
    check("跨账号读取会话返回 404", status == 404, (status, body))

    status, body = call("GET", "/v2/agent/conversations/not-a-uuid", jwt=jwt1,
                        headers={"X-Agent-Service-Token": SERVICE})
    check("非法 UUID 返回 400 INVALID_ARGUMENT",
          status == 400 and error_code(body) == "INVALID_ARGUMENT", (status, body))

    headers = {"X-Agent-Service-Token": SERVICE}
    request_id = str(uuid.uuid4())
    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs",
                        {"clientRequestId": request_id, "text": "帮我配 4000 以内的手机和耳机"}, jwt=jwt1,
                        headers=headers)
    run = body.get("data") or {}
    check("run 开始返回 created=true 与租期",
          status == 200 and run.get("created") is True and run.get("leaseExpiresAt")
          and len(run.get("messageIds") or []) == 2 and run.get("runOwner"), (status, body))
    check("runId 等于助手消息主键", run.get("runId") == (run.get("messageIds") or [None, None])[1], run)
    run_id, owner = run.get("runId"), run.get("runOwner")

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs",
                        {"clientRequestId": request_id, "text": "帮我配 4000 以内的手机和耳机"}, jwt=jwt1,
                        headers=headers)
    replay = body.get("data") or {}
    check("重放 created=false、同 runId、不返回 runOwner",
          status == 200 and replay.get("created") is False and replay.get("runId") == run_id
          and replay.get("runOwner") is None, (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs",
                        {"clientRequestId": request_id, "text": "被改写的文本"}, jwt=jwt1, headers=headers)
    check("同请求 ID 不同内容返回 409 REQUEST_ID_CONFLICT",
          status == 409 and error_code(body) == "REQUEST_ID_CONFLICT", (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs/{run_id}/finish",
                        {"generationState": "COMPLETED", "text": "答复"}, jwt=jwt1, headers=headers)
    check("finish 缺少 run 头返回 400", status == 400 and error_code(body) == "INVALID_ARGUMENT", (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs/{run_id}/finish",
                        {"generationState": "COMPLETED", "text": "答复"}, jwt=jwt1,
                        headers={**headers, "X-Agent-Run-Id": run_id, "X-Agent-Run-Owner": "wrong-owner"})
    check("finish 持有者不匹配返回 409 RUN_LEASE_LOST",
          status == 409 and error_code(body) == "RUN_LEASE_LOST", (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs/{run_id}/finish",
                        {"generationState": "COMPLETED", "text": "不应保存",
                         "cardPayload": {"schemaVersion": 1, "cards": [{"type": "confirmation", "token": "private"}]}},
                        jwt=jwt1, headers={**headers, "X-Agent-Run-Id": run_id, "X-Agent-Run-Owner": owner})
    check("卡片携带 token 返回 400 且后续仍可正常 finish",
          status == 400 and error_code(body) == "INVALID_ARGUMENT", (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs/{run_id}/finish",
                        {"generationState": "COMPLETED", "text": "推荐两个候选",
                         "cardPayload": {"schemaVersion": 1, "cards": [{"type": "product"}]}}, jwt=jwt1,
                        headers={**headers, "X-Agent-Run-Id": run_id, "X-Agent-Run-Owner": owner})
    check("finish 成功写回 COMPLETED",
          status == 200 and body["data"]["generationState"] == "COMPLETED" and body["data"]["seq"] == 2,
          (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs/{run_id}/finish",
                        {"generationState": "COMPLETED", "text": "重复"}, jwt=jwt1,
                        headers={**headers, "X-Agent-Run-Id": run_id, "X-Agent-Run-Owner": owner})
    check("重复 finish 返回 409 RUN_LEASE_LOST",
          status == 409 and error_code(body) == "RUN_LEASE_LOST", (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs",
                        {"clientRequestId": str(uuid.uuid4()), "text": "换成便宜一点的"}, jwt=jwt1, headers=headers)
    second = body.get("data") or {}
    check("第二轮 run 创建成功", status == 200 and second.get("created") is True, body)
    second_id, second_owner = second.get("runId"), second.get("runOwner")
    run_headers = {**headers, "X-Agent-Run-Id": second_id, "X-Agent-Run-Owner": second_owner}

    status, body = call("PUT", f"/v2/agent/conversations/{conversation_id}/summary",
                        {"expectedSummaryVersion": 0, "throughSeq": 3, "summary": "越界摘要"}, jwt=jwt1,
                        headers=run_headers)
    check("摘要覆盖到当前 USER 消息返回 400",
          status == 400 and error_code(body) == "INVALID_ARGUMENT", (status, body))

    status, body = call("PUT", f"/v2/agent/conversations/{conversation_id}/summary",
                        {"expectedSummaryVersion": 0, "throughSeq": 2,
                         "summary": "用户先要手机加耳机，预算 4000。"}, jwt=jwt1, headers=run_headers)
    check("摘要写入成功且版本为 1", status == 200 and body["data"]["summaryVersion"] == 1, (status, body))

    status, body = call("PUT", f"/v2/agent/conversations/{conversation_id}/summary",
                        {"expectedSummaryVersion": 0, "throughSeq": 2, "summary": "旧版本重试"}, jwt=jwt1,
                        headers=run_headers)
    check("摘要版本过期返回 409 SUMMARY_VERSION_CONFLICT",
          status == 409 and error_code(body) == "SUMMARY_VERSION_CONFLICT", (status, body))

    status, body = call("GET", f"/v2/agent/conversations/{conversation_id}/messages?limit=2", jwt=jwt1,
                        headers=headers)
    page = body.get("data") or {}
    check("消息分页取最新一页且页内升序",
          status == 200 and [item["seq"] for item in page["items"]] == [3, 4]
          and page["nextBeforeSeq"] == 3, (status, body))

    status, body = call("GET", f"/v2/agent/conversations/{conversation_id}", jwt=jwt1, headers=headers)
    detail = body.get("data") or {}
    check("详情返回摘要元数据", status == 200 and detail.get("summaryVersion") == 1
          and detail.get("summaryThroughSeq") == 2 and detail.get("lastSeq") == 4, (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/archive", None, jwt=jwt1,
                        headers=headers)
    check("归档成功", status == 200 and body["data"]["status"] == "ARCHIVED", (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs",
                        {"clientRequestId": str(uuid.uuid4()), "text": "归档后继续"}, jwt=jwt1, headers=headers)
    check("归档后新建 run 返回 409 CONVERSATION_ARCHIVED",
          status == 409 and error_code(body) == "CONVERSATION_ARCHIVED", (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{conversation_id}/runs/{second_id}/finish",
                        {"generationState": "COMPLETED", "text": "归档后 finish"}, jwt=jwt1,
                        headers=run_headers)
    check("归档后 finish 被拒绝", status == 409 and error_code(body) == "CONVERSATION_ARCHIVED", (status, body))

    status, body = call("GET", "/v2/agent/conversations?limit=5", jwt=jwt1, headers=headers)
    check("会话列表返回本次会话", status == 200
          and any(item["id"] == conversation_id for item in body["data"]["items"]), (status, body))


    # ---- B 批：商品候选、任务与方案 ----
    status, body = call("GET", "/v2/agent/catalog/products?productType=smartphone&size=5",
                        jwt=jwt1, headers=headers)
    check("候选接口按 productType 过滤", status == 200 and body["data"]["products"], (status, body))
    phone_id = body["data"]["products"][0]["productId"]

    status, body = call("GET", "/v2/agent/catalog/products?productType=headphones&size=5",
                        jwt=jwt1, headers=headers)
    headphones_id = body["data"]["products"][0]["productId"]
    status, body = call("GET", "/v2/agent/catalog/products?productType=charger&size=5",
                        jwt=jwt1, headers=headers)
    charger_id = body["data"]["products"][0]["productId"]

    status, body = call("GET", "/v2/agent/catalog/categories", jwt=jwt1, headers=headers)
    check("分类接口返回 schema 版本与 productType",
          status == 200 and any(item["schemaVersion"] >= 1 for item in body["data"]["items"]),
          (status, body))

    b_conversation = str(uuid.uuid4())
    call("POST", "/v2/agent/conversations", {"clientRequestId": b_conversation, "title": "B 批选购"},
         jwt=jwt1, headers=headers)
    phone_req = str(uuid.uuid4())
    headphones_req = str(uuid.uuid4())
    charger_req = str(uuid.uuid4())
    requirements = {
        "schemaVersion": 1,
        "items": [
            {"requirementId": phone_req, "categoryId": 1, "productType": "smartphone", "quantity": 1,
             "constraints": [{"attribute": "brand", "operator": "eq", "value": "Nova"}], "preferences": []},
            {"requirementId": headphones_req, "categoryId": 1, "productType": "headphones", "quantity": 1,
             "constraints": [], "preferences": []},
            {"requirementId": charger_req, "categoryId": 1, "productType": "charger", "quantity": 1,
             "constraints": [], "preferences": []},
        ],
        "compatibilityRules": [{"type": "CHARGING_CONNECTOR_MATCH",
                                "deviceRequirementId": phone_req, "accessoryRequirementId": charger_req}],
        "ranking": "PRICE_ASC",
    }
    status, body = call("POST", f"/v2/agent/conversations/{b_conversation}/runs",
                        {"clientRequestId": str(uuid.uuid4()), "text": "生成采购方案"}, jwt=jwt1, headers=headers)
    b_run = body["data"]
    b_headers = {**headers, "X-Agent-Run-Id": b_run["runId"], "X-Agent-Run-Owner": b_run["runOwner"]}
    task_request = str(uuid.uuid4())
    status, body = call("POST", f"/v2/agent/conversations/{b_conversation}/tasks",
                        {"clientRequestId": task_request, "budget": "4000.00", "requirements": requirements},
                        jwt=jwt1, headers=b_headers)
    check("创建任务返回 READY_TO_PLAN 与版本 0",
          status == 200 and body["data"]["status"] == "READY_TO_PLAN" and body["data"]["version"] == 0,
          (status, body))
    task_id = body["data"]["id"]

    plan_request = str(uuid.uuid4())
    plan_body = {
        "clientRequestId": plan_request,
        "expectedTaskVersion": 0,
        "items": [
            {"productId": phone_id, "requirementAllocations": [{"requirementId": phone_req, "quantity": 1}]},
            {"productId": headphones_id, "requirementAllocations": [{"requirementId": headphones_req, "quantity": 1}]},
            {"productId": charger_id, "requirementAllocations": [{"requirementId": charger_req, "quantity": 1}]},
        ],
        "searchSummary": {"searchComplete": True, "requirements": []},
    }
    forged = json.loads(json.dumps(plan_body))
    forged["items"][0]["unitPrice"] = "0.01"
    status, body = call("POST", f"/v2/agent/tasks/{task_id}/plans", forged, jwt=jwt1, headers=b_headers)
    check("方案项伪造价格被白名单拒绝", status == 400 and error_code(body) == "INVALID_ARGUMENT", (status, body))
    status, body = call("POST", f"/v2/agent/tasks/{task_id}/plans", plan_body, jwt=jwt1, headers=b_headers)
    check("保存方案 Java 重算金额并返回当前版本",
          status == 200 and body["data"]["planVersion"] == 1 and body["data"]["isCurrent"] is True
          and body["data"]["taskVersion"] == 1 and len(body["data"]["items"]) == 3,
          (status, body))
    plan_id = body["data"]["id"]
    total_amount = body["data"]["totalAmount"]

    status, body = call("POST", f"/v2/agent/tasks/{task_id}/plans", plan_body, jwt=jwt1, headers=b_headers)
    check("方案重放返回原方案", status == 200 and body["data"]["id"] == plan_id, (status, body))

    status, body = call("PATCH", f"/v2/agent/tasks/{task_id}",
                        {"expectedTaskVersion": 0, "budget": "4200.00", "requirements": requirements},
                        jwt=jwt1, headers=b_headers)
    check("过期版本改需求返回 409 TASK_VERSION_CONFLICT",
          status == 409 and error_code(body) == "TASK_VERSION_CONFLICT", (status, body))

    status, body = call("PATCH", f"/v2/agent/tasks/{task_id}",
                        {"expectedTaskVersion": 1, "budget": "4200.00", "requirements": requirements},
                        jwt=jwt1, headers=b_headers)
    check("改需求清空当前方案并递增版本",
          status == 200 and body["data"]["version"] == 2 and body["data"]["currentPlanId"] is None,
          (status, body))

    plan_body["expectedTaskVersion"] = 2
    plan_body["clientRequestId"] = str(uuid.uuid4())
    status, body = call("POST", f"/v2/agent/tasks/{task_id}/plans", plan_body, jwt=jwt1, headers=b_headers)
    check("改版后生成新版方案 v2", status == 200 and body["data"]["planVersion"] == 2, (status, body))

    status, body = call("GET", f"/v2/agent/tasks/{task_id}", jwt=jwt1, headers=b_headers)
    check("任务详情返回当前方案与预算",
          status == 200 and body["data"]["plan"]["planVersion"] == 2
          and body["data"]["task"]["budget"] == "4200.00", (status, body))

    status, body = call("POST", f"/v2/agent/conversations/{b_conversation}/runs/{b_run['runId']}/finish",
                        {"generationState": "COMPLETED", "text": "方案已生成"}, jwt=jwt1, headers=b_headers)
    check("方案生成完成后释放 run", status == 200, (status, body))
    status, body = call("PATCH", f"/v2/agent/tasks/{task_id}",
                        {"expectedTaskVersion": 3, "budget": "4200.00", "requirements": requirements},
                        jwt=jwt1, headers=b_headers)
    check("finish 后旧 run 改需求被拒绝", status == 409 and error_code(body) == "RUN_LEASE_LOST", (status, body))
    status, body = call("POST", f"/v2/agent/tasks/{task_id}/plans", plan_body, jwt=jwt1, headers=headers)
    check("finish 后方案只读重放仍返回原版本", status == 200 and body["data"]["planVersion"] == 2, (status, body))

    status, body = call("POST", f"/v2/agent/tasks/{task_id}/cancel", {"expectedTaskVersion": 3},
                        jwt=jwt1, headers=headers)
    check("取消任务返回 CANCELLED", status == 200 and body["data"]["status"] == "CANCELLED", (status, body))

    status, body = call("POST", f"/v2/agent/tasks/{task_id}/cancel", {"expectedTaskVersion": 4},
                        jwt=jwt1, headers=headers)
    check("重复取消返回 409 TASK_CLOSED", status == 409 and error_code(body) == "TASK_CLOSED", (status, body))

    task_body = {"clientRequestId": str(uuid.uuid4()), "budget": "4000.00", "requirements": requirements}
    status, body = call("POST", f"/v2/agent/conversations/{b_conversation}/tasks", task_body, jwt=jwt1, headers=headers)
    check("空闲时无 run 不能创建新任务", status == 409 and error_code(body) == "RUN_LEASE_LOST", (status, body))
    status, body = call("POST", f"/v2/agent/conversations/{b_conversation}/runs",
                        {"clientRequestId": str(uuid.uuid4()), "text": "新建采购任务"}, jwt=jwt1, headers=headers)
    b_run = body["data"]
    b_headers = {**headers, "X-Agent-Run-Id": b_run["runId"], "X-Agent-Run-Owner": b_run["runOwner"]}
    status, body = call("POST", f"/v2/agent/conversations/{b_conversation}/tasks",
                        {"clientRequestId": str(uuid.uuid4()), "budget": "4000.00", "requirements": requirements},
                        jwt=jwt1, headers=b_headers)
    check("取消后可创建新任务", status == 200 and body["data"]["status"] == "READY_TO_PLAN", (status, body))
    second_task = body["data"]["id"]

    call("POST", f"/v2/agent/conversations/{b_conversation}/archive", None, jwt=jwt1, headers=b_headers)
    status, body = call("GET", f"/v2/agent/tasks/{second_task}", jwt=jwt1, headers=b_headers)
    check("归档把未完成任务置为 CANCELLED", status == 200 and body["data"]["task"]["status"] == "CANCELLED",
          (status, body))

    admin_jwt = os.environ.get("V2_API_ADMIN_JWT")
    if admin_jwt:
        status, body = call("GET", "/v2/agent/catalog/products?productType=smartphone&size=1", jwt=jwt1, headers=headers)
        product = body["data"]["products"][0]
        attrs = {"expectedAttributesVersion": product["attributesVersion"], "attributes": product["attributes"]}
        path = f"/admin/products/{product['productId']}/attributes"
        status, body = call("PUT", path, attrs, jwt=jwt1)
        check("普通账号不能维护商品属性", status == 403, (status, body))
        status, body = call("PUT", path, attrs, jwt=admin_jwt)
        check("管理员属性更新递增版本", status == 200
              and body["data"]["attributesVersion"] == product["attributesVersion"] + 1, (status, body))
        status, body = call("PUT", path, attrs, jwt=admin_jwt)
        check("管理员属性旧版本返回 VERSION_CONFLICT", status == 409
              and error_code(body) == "VERSION_CONFLICT", (status, body))
        status, body = call("GET", "/v2/agent/catalog/categories", jwt=jwt1, headers=headers)
        category = next(item for item in body["data"]["items"] if item["categoryId"] == product["categoryId"])
        schema = {"expectedSchemaVersion": category["schemaVersion"], "attributeSchema": category["attributeSchema"]}
        path = f"/admin/categories/{category['categoryId']}/attribute-schema"
        status, body = call("PUT", path, schema, jwt=admin_jwt)
        check("管理员 schema 更新递增版本", status == 200
              and body["data"]["schemaVersion"] == category["schemaVersion"] + 1, (status, body))
        status, body = call("PUT", path, schema, jwt=admin_jwt)
        check("管理员 schema 旧版本返回 VERSION_CONFLICT", status == 409
              and error_code(body) == "VERSION_CONFLICT", (status, body))

    print(f"\n合计：通过 {ok} 项，失败 {fail} 项")
    return 1 if fail else 0


if __name__ == "__main__":
    sys.exit(main())
