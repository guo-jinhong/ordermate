"""召回、确定性求解、CAS 发布和依据解释。模型不能直接组装发布内容。"""
import asyncio
import copy
import hashlib
import json
from time import monotonic

from app.v2.client import V2Error
from app.v2.solver import solve, cents, money, display_for

STRATEGIES = ('BUDGET', 'NEWEST', 'POPULAR')
LABELS = {'BUDGET': '省预算', 'NEWEST': '新款优先', 'POPULAR': '演示销量优先'}


def display_hash(display):
    raw = json.dumps({str(pid): qty for pid, qty in display}, sort_keys=True, separators=(',', ':'))
    return hashlib.sha256(raw.encode()).hexdigest()


def evidence_context(strategy, products, report, original=None):
    context = {'searchReport': report}
    unique = {p['productId']: p for p in products}
    if strategy == 'NEWEST':
        versions = {f['productId']: f['version'] for f in (original or {}).get('releaseFacts', [])}
        for pid, p in unique.items():
            if p.get('releaseFact'):
                versions[pid] = p['releaseFact']['version']
        context['releaseFactVersions'] = [{'productId': pid, 'version': v} for pid, v in sorted(versions.items())]
    elif strategy == 'POPULAR':
        runs = {p['salesMetric']['metricRunId'] for p in unique.values() if p.get('salesMetric')}
        if original and original.get('metricRunId'):
            runs.add(original['metricRunId'])
        if len(runs) != 1:
            raise V2Error('EVIDENCE_STALE', 409)
        context['metricRunId'] = runs.pop()
    return context


class RecommendationEngine:
    def __init__(self, java):
        self.java = java

    async def recommend(self, task, token, request_id, run, args):
        view = await self.java.request('GET', f'/tasks/{task}/options', token)
        version = view['requirementsVersion']
        if args.get('expectedRequirementsVersion', version) != version:
            raise V2Error('REQUIREMENTS_VERSION_CONFLICT', 409)
        if view['task']['status'] in {'COMPLETED', 'CANCELLED', 'EXPIRED', 'RESULT_UNKNOWN'}:
            raise V2Error('TASK_CLOSED', 409)
        option = None
        if args.get('optionId'):
            option = next((o for o in (view.get('group') or {}).get('options', []) if o['id'] == args['optionId']), None)
            if option is None:
                raise V2Error('OPTION_NOT_FOUND', 404)
            if args.get('expectedOptionRevision', option['revision']) != option['revision'] or args.get('basePlanId', option['planId']) != option['planId']:
                raise V2Error('OPTION_VERSION_CONFLICT', 409)
            if option.get('exclusionLimitReached'):
                raise V2Error('EXCLUSION_LIMIT_REACHED', 409)
        elif any(k in args for k in ('kind', 'target', 'replaceAllProducts', 'basePlanId', 'expectedOptionRevision')):
            raise V2Error('INVALID_ARGUMENT', 400)
        elif view.get('group'):
            return {'state': view, 'generated': False, 'reports': [], 'limitations': [],
                    'answer': '当前已有备选方案。您可以选择一套，或指定要换的方案。'}
        replacement = {}
        requirements = copy.deepcopy(view['task']['requirements'])
        if any(not r.get('quantity') or not r.get('categoryId') or not r.get('productType') for r in requirements['items']):
            return {'state': view, 'generated': False, 'reports': [], 'limitations': [], 'answer': '请补充每类商品的品类、类型和数量。'}
        target = args.get('target')
        retained = []
        if option:
            kind = args.get('kind', 'WHOLE')
            if kind not in {'WHOLE', 'ITEM'} or kind == 'WHOLE' and target is not None or kind == 'ITEM' and (not target or args.get('replaceAllProducts')):
                raise V2Error('INVALID_ARGUMENT', 400)
            replacement = dict(optionId=option['id'], expectedOptionRevision=option['revision'], basePlanId=option['planId'],
                               kind=kind, target=target, replaceAllProducts=args.get('replaceAllProducts', False))
            if kind == 'ITEM':
                allocations = [(item, a) for item in option['items'] for a in item['requirementAllocations']]
                cell = next((a for item, a in allocations if item['productId'] == target['productId'] and a['requirementId'] == target['requirementId']), None)
                if cell is None:
                    raise V2Error('INVALID_ARGUMENT', 400)
                for item in option['items']:
                    kept = [a for a in item['requirementAllocations'] if not (item['productId'] == target['productId'] and a['requirementId'] == target['requirementId'])]
                    if kept:
                        retained.append({'productId': item['productId'], 'requirementAllocations': kept})
                requirements['items'] = [r for r in requirements['items'] if r['requirementId'] == target['requirementId']]
                requirements['items'][0]['quantity'] = cell['quantity']
                # Java candidate-search 已按全套当前报价、库存和兼容条件筛过单项候选。
                requirements['compatibilityRules'] = []
        strategies = [option['strategy'] if option['strategy'] != 'LEGACY' else 'BUDGET'] if option else list(STRATEGIES)
        reports, limitations, options = [], [], []
        seen = {display_hash(display_for(o['items'])) for o in (view.get('group') or {}).get('options', [])}
        history = {c['displayHash'] for c in (option or {}).get('exclusions', {}).get('combinations', [])}
        deadline = monotonic() + 10
        try:
            async with asyncio.timeout(10):
                caps = await self.java.request('GET', '/recommendation-capabilities', token, params={'taskId': task})
                for strategy in strategies:
                    capability = next((c for c in caps['strategies'] if c['code'] == strategy), {})
                    if not capability.get('available'):
                        limitations.append({'strategy': strategy, 'reason': capability.get('reason', 'UNAVAILABLE')})
                        continue
                    pools = {}; truncated = False; reasons = set(); requests = scanned = 0
                    for req in requirements['items']:
                        rows = {}; after = None
                        for _ in range(3):
                            if monotonic() >= deadline:
                                truncated = True; reasons.add('TIME_LIMIT'); break
                            query = dict(requirementsVersion=version, strategy=strategy, requirementId=req['requirementId'], limit=50, **replacement)
                            if after:
                                query['after'] = after
                            page = await self.java.request('POST', f'/tasks/{task}/candidate-search', token, body=query, read_only=True)
                            requests += 1; scanned += page.get('scanned',0)
                            for p in page['products']:
                                rows.setdefault(p['productId'], p)
                            truncated |= page.get('truncated', False)
                            if page.get('truncated'):
                                reasons.add(page.get('stopReason', 'SCAN_LIMIT'))
                            if len(rows) >= 12 or not page.get('hasMore'):
                                if len(rows) > 12 or page.get('hasMore'):
                                    truncated = True; reasons.add('CANDIDATE_LIMIT')
                                break
                            next_after = page.get('after')
                            if not next_after or next_after == after:
                                truncated = True; reasons.add('CURSOR_LIMIT'); break
                            after = next_after
                        else:
                            truncated = True; reasons.add('PAGE_LIMIT')
                        pools[req['requirementId']] = list(rows.values())[:12]
                    # 各策略计算各至多 1 秒，总计算至多 3 秒（不把召回耗时算入 CPU 配额）。
                    started = monotonic()
                    remaining = min(1, max(0, deadline - started), max(0, 3 - sum(r.get('computeSeconds', 0) for r in reports)))
                    retained_ids = {i['productId'] for i in retained}
                    positive = any(e['productId'] in retained_ids and e['units30d'] > 0
                                   for e in ((option or {}).get('evidence') or {}).get('items', []))
                    result = solve(requirements, view['task']['budget'], pools, strategy, seconds=remaining,
                                   retained_positive_sales=positive)
                    report = dict(strategy=strategy, returnedPerRequirement={rid: len(rows) for rid, rows in pools.items()},
                                  evaluatedCombinations=result['evaluatedCombinations'], truncated=truncated or result['truncated'],
                                  stopReason=','.join(sorted(reasons | ({'COMPUTE_LIMIT'} if result['truncated'] else set()))) or 'EXHAUSTED')
                    reports.append(report | {'computeSeconds': monotonic() - started, 'searchRequests': requests, 'scanned': scanned})
                    chosen = None
                    for solution in result['solutions']:
                        merged = copy.deepcopy(solution['items'])
                        if retained:
                            by_id = {i['productId']: i for i in merged}
                            for item in retained:
                                by_id.setdefault(item['productId'], {'productId': item['productId'], 'requirementAllocations': []})['requirementAllocations'].extend(item['requirementAllocations'])
                            merged = [by_id[pid] for pid in sorted(by_id)]
                        signature = display_hash(display_for(merged))
                        if signature in seen or option and replacement['kind'] == 'WHOLE' and signature in history:
                            continue
                        chosen = solution | {'items': merged}
                        seen.add(signature)
                        break
                    if not chosen:
                        limitations.append({'strategy': strategy, 'reason': 'SEARCH_NOT_FOUND' if report['truncated'] else 'NO_DISTINCT_FEASIBLE_COMBINATION'})
                        continue
                    context = evidence_context(strategy, chosen['products'], report, option.get('evidence') if retained else None)
                    options.append(dict(slot=len(options) + 1, strategy=strategy, items=chosen['items'], evidenceContext=context))
        except TimeoutError:
            # 搜索超时不写入；避免用部分策略结果悄悄覆盖已有结果。
            return {'state': view, 'generated': False, 'reports': reports, 'limitations': [{'reason': 'SEARCH_TRUNCATED'}],
                    'answer': '本轮搜索达到时间上限，未发布新方案。您可以稍后重试或缩小条件。'}
        if not options:
            return {'state': view, 'generated': False, 'reports': reports, 'limitations': limitations,
                    'answer': '本轮候选范围内未找到不同且满足条件的方案，原方案保持不变。可调整预算或条件后再试。'}
        latest = await self.java.request('GET', f'/tasks/{task}/options', token)
        if latest['requirementsVersion'] != version:
            raise V2Error('REQUIREMENTS_VERSION_CONFLICT', 409)
        if option:
            current = next((o for o in (latest.get('group') or {}).get('options', []) if o['id'] == option['id']), {})
            if current.get('revision') != option['revision'] or current.get('planId') != option['planId']:
                raise V2Error('OPTION_VERSION_CONFLICT', 409)
        body = dict(clientRequestId=request_id, expectedRequirementsVersion=version)
        if option:
            path = f"/tasks/{task}/options/{option['id']}/replacements"
            body.update({k: v for k, v in replacement.items() if k != 'optionId'})
            body.update({k: v for k, v in options[0].items() if k != 'slot'})
        else:
            path = f'/tasks/{task}/option-groups'; body['options'] = options
        published = await self.java.request('POST', path, token, body=body, run=run)
        return {**published, 'generated': True, 'reports': reports, 'limitations': limitations,
                'answer': explain(published['state'], reports, limitations, previous=option)}


def explain(view, reports, limitations, previous=None):
    options = (view.get('group') or {}).get('options', [])
    budget = next((cents(o['totalAmount']) for o in options if o['strategy'] == 'BUDGET'), None)
    lines = ['先满足您的数量、预算和硬条件，再按以下依据比较。金额为商品合计，未含运费和优惠。']
    for option in options:
        strategy = option['strategy']; evidence = option.get('evidence') or {}
        reason = {'BUDGET': '优先降低商品合计', 'NEWEST': '按各需求有来源的上市日期等权比较',
                  'POPULAR': '按本轮候选近30天销量名次等权比较（仅演示订单样本）'}.get(strategy, '保留的原方案')
        names = '、'.join(f"{item.get('name', '商品')}×{item.get('quantity', sum(a['quantity'] for a in item.get('requirementAllocations', [])))}"
                         for item in option['items'])
        facts = []
        if strategy == 'NEWEST':
            for fact in evidence.get('releaseFacts', []):
                facts.append(f"上市 {fact['releaseDate']}（来源：{fact['sourceRef']}" +
                             ('，资料较久未复核' if fact.get('reviewStale') else '') + '）')
        if strategy == 'POPULAR':
            facts.append(f"统计窗口 {evidence.get('windowStart', '')} 至 {evidence.get('windowEnd', '')}")
            names_by_id = {i['productId']: i.get('name', '商品') for i in option['items']}
            facts.extend(f"{names_by_id.get(f['productId'], '商品')}：{f['units30d']}件" for f in evidence.get('items', []))
        total = option['totalAmount']
        difference = cents(total) - budget if budget is not None else None
        delta = f'，比省预算套高 {money(difference)} 元' if difference is not None and difference > 0 else ''
        report = next((r for r in reports if r['strategy'] == strategy), {})
        limitation = '搜索有截断，仅代表本轮已检查的候选' if report.get('truncated', True) else '仅比较本轮固定候选池，价格库存以提交时复核为准'
        if view['task']['requirements'].get('ranking') == 'BRAND_THEN_PRICE':
            reason = '先按您给出的品牌顺序，再' + reason
        lines.append(f"{LABELS.get(strategy, '保留方案')}：{total} 元{delta}；{reason}；{limitation}。")
        if names:lines.append(names + '。')
        if facts:lines.append('；'.join(facts) + '。')
        if previous and option.get('id') == previous['id']:
            prior_prices = {i['productId']: i.get('unitPrice') for i in previous['items']}
            if any(i['productId'] in prior_prices and i.get('unitPrice') != prior_prices[i['productId']] for i in option['items']):
                lines.append(f"保留商品已按当前价格重新报价；原商品合计 {previous['totalAmount']} 元，本次 {total} 元，请重新核对。")
    if limitations:
        lines.append('部分方向资料不足、不可用或与已有组合重复，因此少展示；没有凑满三套。')
    if len(options)>1:
        lines.append('已按商品数量组合去重，后续方向可能采用该方向排序中下一套不同的组合。')
    lines.append('请选择您需要的一套；选择后仍需核对并确认，当前尚未下单。')
    return '\n'.join(lines)
