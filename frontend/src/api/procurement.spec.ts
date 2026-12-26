import { describe, it, expect, vi } from 'vitest'
import { procurementApi, ProcurementError } from './procurement'

describe('采购通道', () => {
  it('使用 v2 与 Bearer 身份，提交原客户端请求ID和版本', async () => {
    const fetcher=vi.fn().mockResolvedValue(new Response(JSON.stringify({answer:'已读取'}),{status:200}))
    vi.stubGlobal('fetch',fetcher)
    await procurementApi.turn('conversation','jwt','request','选择这套',[{operation:'select',arguments:{optionId:'o',expectedOptionRevision:2}}])
    const [url,init]=fetcher.mock.calls[0]!
    expect(url).toBe('/v2/conversations/conversation/chat')
    expect(new Headers(init.headers).get('Authorization')).toBe('Bearer jwt')
    expect(JSON.parse(init.body)).toMatchObject({clientRequestId:'request',commands:[{arguments:{expectedOptionRevision:2}}]})
    vi.unstubAllGlobals()
  })
  it('保留结果未知标记，写请求不自动重发', async () => {
    const fetcher=vi.fn().mockResolvedValue(new Response(JSON.stringify({errorCode:'WRITE_RESULT_UNKNOWN',resultUnknown:true}),{status:503,headers:{'Content-Type':'application/json'}}))
    vi.stubGlobal('fetch',fetcher)
    await expect(procurementApi.decide('c','f',true,'jwt')).rejects.toMatchObject({unknown:true,code:'WRITE_RESULT_UNKNOWN'})
    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(ProcurementError).toBeDefined()
    vi.unstubAllGlobals()
  })
  it('网关丢失结构化回执时仍将写入视为待核实',async()=>{
    vi.stubGlobal('fetch',vi.fn().mockResolvedValue(new Response('{}',{status:502,headers:{'Content-Type':'application/json'}})))
    await expect(procurementApi.turn('c','jwt','r','生成方案')).rejects.toMatchObject({unknown:true})
    vi.unstubAllGlobals()
  })
})
