"""第二批 HTTP 回归，由隔离 runner 调用，不直接连接开发库。"""
from pathlib import Path
# 复用第一批 HTTP 工具函数，不执行它的测试主体。
source=(Path(__file__).parent/"check-v2-multi-option-api.py").read_text(encoding="utf-8")
exec(compile(source[:source.index('jwt = register(')], __file__, 'exec'))
jwt=register("v2recommend_"+uuid.uuid4().hex[:10])
service={"X-Agent-Service-Token":SERVICE}
products=same_type(catalog())
task=new_task(products,mode="MULTI")
result,_=publish(task,products[:1])
option=result["state"]["group"]["options"][0]
payload={"clientRequestId":str(uuid.uuid4()),"expectedRequirementsVersion":1,
    "expectedOptionRevision":1,"basePlanId":option["planId"],"kind":"ITEM",
    "target":{"requirementId":task["requirementId"],"productId":products[0]["productId"]},
    "replaceAllProducts":False,"items":[slot_item(task,products[1])]}
changed=write(task,f"/options/{option['id']}/replacements",payload)
check("单项换荐只发布目标套",changed["state"]["group"]["options"][0]["revision"]==2)
replay=write(task,f"/options/{option['id']}/replacements",payload,headers=service)
check("换荐无 run 重放原结果",replay["operation"]["replayed"] and replay["operation"]["result"]==changed["operation"]["result"])
current=changed["state"]["group"]["options"][0]
back=dict(payload,clientRequestId=str(uuid.uuid4()),expectedOptionRevision=2,basePlanId=current["planId"],
    target={"requirementId":task["requirementId"],"productId":products[1]["productId"]},items=[slot_item(task,products[0])])
write(task,f"/options/{option['id']}/replacements",back,expected=409,code="DUPLICATE_COMBINATION")
reset=write(task,f"/options/{option['id']}/reset-exclusions",{"clientRequestId":str(uuid.uuid4()),
    "expectedRequirementsVersion":1,"expectedOptionRevision":2},headers=service)
check("重置只递增槽位 revision",reset["state"]["group"]["options"][0]["revision"]==3
    and reset["state"]["selectionVersion"]==changed["state"]["selectionVersion"])
write(task,f"/options/{option['id']}/replacements",dict(back,clientRequestId=str(uuid.uuid4()),expectedOptionRevision=3))
status,body=call("GET","/v2/agent/recommendation-capabilities",jwt=jwt,headers=service)
check("默认关闭新品和热销",status==200 and all(not x["available"] for x in body["data"]["strategies"] if x["code"]!="BUDGET"))
search={"requirementsVersion":1,"strategy":"BUDGET","requirementId":task["requirementId"],"limit":1}
first=write(task,"/candidate-search",search,headers=service)
check("召回返回签名游标",len(first["products"])==1 and first["after"])
second=write(task,"/candidate-search",dict(search,after=first["after"]),headers=service)
check("分页不重复首条商品",first["products"][0]["productId"]!=second["products"][0]["productId"])
write(task,"/candidate-search",dict(search,after=first["after"]+"tampered"),headers=service,expected=400,code="SEARCH_CURSOR_INVALID")
product=products[0]["productId"]
release={"expectedVersion":0,"releaseDate":"2025-01-01","sourceKind":"MANUFACTURER","sourceRef":"manufacturer:acceptance-fixture"}
status,body=call("PUT",f"/v2/agent/admin/products/{product}/release-fact",release,jwt=jwt,headers=service)
check("普通账号不能维护上市资料",status==403)
admin=os.environ["V2_API_ADMIN_JWT"]
status,body=call("PUT",f"/v2/agent/admin/products/{product}/release-fact",release,jwt=admin,headers=service)
check("管理员新增资料",status==200 and body["data"]["version"]==1)
status,body=call("PUT",f"/v2/agent/admin/products/{product}/release-fact",release,jwt=admin,headers=service)
check("上市资料旧版本被拒绝",status==409 and error_code(body)=="VERSION_CONFLICT")
status,body=call("DELETE",f"/v2/agent/admin/products/{product}/release-fact?expectedVersion=1",jwt=admin,headers=service)
check("删除保留递增版本",status==200 and body["data"]["version"]==2 and body["data"].get("release_date") is None)
status,body=call("POST","/v2/agent/admin/recommendation-metrics/refresh",jwt=admin,headers=service)
check("默认域不能生成演示指标",status==409 and error_code(body)=="STRATEGY_UNAVAILABLE")
print(f"合计：通过 {ok} 项，失败 {fail} 项")
sys.exit(0 if fail==0 else 1)
