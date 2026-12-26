"""受信 Java v2 通道。只有显式只读调用可以重试，写回执丢失不重放。"""
from __future__ import annotations
import asyncio
from contextvars import ContextVar
business_write_started = ContextVar("v2_business_write_started", default=False)
import httpx
from dataclasses import dataclass, field
from typing import Any
from app.tracing import get_trace_id

@dataclass(frozen=True)
class Run:
    id: str
    owner: str = field(repr=False)

class V2Error(RuntimeError):
    def __init__(self,code:str,status:int=503,*,unknown:bool=False,retryable:bool=False):
        super().__init__(code)
        self.code,self.status,self.unknown,self.retryable=code,status,unknown,retryable

class V2Client:
    def __init__(self,base_url:str,service_token:str,*,http=None,timeout:float=15):
        self._service_token=service_token
        self._http=http or httpx.AsyncClient(base_url=base_url.rstrip('/'),timeout=httpx.Timeout(timeout,connect=5),trust_env=False)
    async def close(self):await self._http.aclose()
    async def request(self,method:str,path:str,token:str,*,body=None,params=None,run:Run|None=None,read_only:bool=False)->Any:
        if not token:raise V2Error("AUTH_REQUIRED",401)
        if len(self._service_token.encode())<32:raise V2Error("AGENT_SERVICE_UNAVAILABLE",503)
        if not path.startswith('/') or '..' in path or '?' in path:raise ValueError("invalid v2 path")
        readonly=method=='GET' or read_only and method=='POST' and path.endswith('/candidate-search')
        if not readonly and (path.startswith('/tasks/') or path.endswith('/tasks')):business_write_started.set(True)
        headers={'Authorization':'Bearer '+token,'X-Agent-Service-Token':self._service_token,'X-Trace-Id':get_trace_id()}
        if run:headers.update({'X-Agent-Run-Id':run.id,'X-Agent-Run-Owner':run.owner})
        for attempt in range(2 if readonly else 1):
            try:
                target='/addresses' if method=='GET' and path=='/account-addresses' else '/v2/agent'+path
                response=await self._http.request(method,target,headers=headers,json=body,params=params)
                try:payload=response.json()
                except ValueError:raise V2Error('INVALID_BACKEND_RESPONSE',502,unknown=not readonly)
                if not isinstance(payload,dict) or 'code' not in payload:raise V2Error('INVALID_BACKEND_RESPONSE',502,unknown=not readonly)
                if response.status_code>=400 or payload.get('code')!=200:
                    data=payload.get('data') if isinstance(payload.get('data'),dict) else {}
                    status=response.status_code if response.status_code>=400 else 502
                    if readonly and status>=500 and attempt==0:
                        await asyncio.sleep(.1);continue
                    raise V2Error(data.get('errorCode','BACKEND_ERROR'),status,unknown=not readonly and status>=500,
                                  retryable=readonly and bool(data.get('retryable',status>=500)))
                return payload.get('data')
            except httpx.HTTPError as exc:
                if readonly and attempt==0:await asyncio.sleep(.1);continue
                raise V2Error('WRITE_RESULT_UNKNOWN' if not readonly else 'BACKEND_UNAVAILABLE',503,
                              unknown=not readonly,retryable=readonly) from exc
