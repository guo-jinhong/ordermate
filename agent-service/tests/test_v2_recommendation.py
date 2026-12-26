import copy
from uuid import uuid4
import pytest
from app.v2.client import V2Error


class Backend:
    """只替换 HTTP 边界；候选与状态结构来自 Java v2 DTO。"""
    def __init__(self):
        self.view = {'taskId': 'task', 'requirementsVersion': 1, 'selectionVersion': 0, 'group': None,
                     'task': {'status': 'COLLECTING', 'budget': '10.00', 'requirements': {
                         'schemaVersion': 1, 'items': [dict(requirementId='a', categoryId=1, productType='phone', quantity=1,
                             constraints=[], preferences=[])], 'ranking': 'PRICE_ASC', 'compatibilityRules': []}}}
        self.writes = []
        self.rows = [dict(productId=1, name='A', price='1.00', stock=10, attributes={'brand': 'A'}),
                     dict(productId=2, name='B', price='2.00', stock=10, attributes={'brand': 'B'})]
        self.after = False
        self.race = False

    async def request(self, method, path, token, **kw):
        if path.endswith('/options'):
            return copy.deepcopy(self.view)
        if path.endswith('recommendation-capabilities'):
            return {'strategies': [dict(code=s, available=s == 'BUDGET', reason='MISSING_DATA', dataKind='DISABLED')
                                   for s in ('BUDGET', 'NEWEST', 'POPULAR')]}
        if path.endswith('candidate-search'):
            if self.race:
                self.view['requirementsVersion'] += 1
            return {'products': self.rows, 'hasMore': self.after, 'after': 'cursor' if self.after else None,
                    'truncated': False, 'stopReason': 'EXHAUSTED', 'scanned': len(self.rows)}
        self.writes.append((path, kw['body']))
        return {'state': self.view}


async def recommend(backend, **args):
    from app.v2.recommendation import RecommendationEngine
    return await RecommendationEngine(backend).recommend('task', 'jwt', str(uuid4()), None, args)


@pytest.mark.asyncio
async def test_recommend_publishes_real_combination_with_search_report_and_missing_data_explanation():
    backend = Backend()
    result = await recommend(backend)
    option = backend.writes[0][1]['options'][0]
    assert option['strategy'] == 'BUDGET'
    assert option['items'] == [{'productId': 1, 'requirementAllocations': [{'requirementId': 'a', 'quantity': 1}]}]
    assert option['evidenceContext']['searchReport']['truncated'] is False
    assert backend.writes[0][1]['expectedRequirementsVersion'] == 1
    assert len(result['limitations']) == 2


@pytest.mark.asyncio
async def test_no_solution_and_changed_requirements_never_publish():
    backend = Backend(); backend.rows = []
    result = await recommend(backend)
    assert not backend.writes and not result['generated']
    backend = Backend(); backend.race = True
    with pytest.raises(V2Error, match='REQUIREMENTS_VERSION_CONFLICT'):
        await recommend(backend)
    assert backend.writes == []


@pytest.mark.asyncio
async def test_candidate_cap_is_reported_as_truncation():
    backend = Backend()
    backend.rows = [dict(productId=i, price=str(i), stock=10, attributes={}) for i in range(1, 20)]
    result = await recommend(backend)
    assert result['reports'][0]['truncated'] is True
    assert result['reports'][0]['searchRequests'] == 1 and result['reports'][0]['scanned'] == 19
    assert backend.writes[0][1]['options'][0]['evidenceContext']['searchReport']['returnedPerRequirement'] == {'a': 12}


@pytest.mark.asyncio
async def test_whole_replacement_excludes_current_other_slots_and_history():
    from app.v2.recommendation import display_hash
    backend = Backend()
    backend.rows.append(dict(productId=3, price='3', stock=10, attributes={}))
    backend.view['group'] = {'options': [dict(id='o', revision=2, planId='p', strategy='BUDGET',
        totalAmount='1.00', items=[dict(productId=1, requirementAllocations=[dict(requirementId='a', quantity=1)])],
        exclusions={'combinations': [{'displayHash': display_hash(((2, 1),))}]}, exclusionLimitReached=False)]}
    await recommend(backend, optionId='o', kind='WHOLE')
    body = backend.writes[0][1]
    assert body['items'][0]['productId'] == 3 and body['expectedOptionRevision'] == 2 and body['basePlanId'] == 'p'


@pytest.mark.asyncio
async def test_item_no_alternative_does_not_write_or_change_selection():
    backend = Backend(); backend.rows = []
    backend.view['selectionVersion'] = 4
    backend.view['group'] = {'options': [dict(id='o', revision=2, planId='p', strategy='BUDGET',
        items=[dict(productId=1, requirementAllocations=[dict(requirementId='a', quantity=1)])], exclusions={})]}
    result = await recommend(backend, optionId='o', kind='ITEM', target={'requirementId': 'a', 'productId': 1})
    assert not result['generated'] and not backend.writes and backend.view['selectionVersion'] == 4


@pytest.mark.asyncio
async def test_high_level_service_recommend_is_wired_to_real_solver():
    from app.v2.service import ProcurementService
    backend = Backend()
    original = backend.request
    async def request(method, path, token, **kw):
        if path.startswith('/conversations/'):
            return {'activeTaskId': 'task'}
        return await original(method, path, token, **kw)
    backend.request = request
    result = await ProcurementService(backend).execute('c', 'jwt', str(uuid4()), 0, 'recommend', {}, None)
    assert result['generated'] and backend.writes[0][1]['options'][0]['items'][0]['productId'] == 1


def test_model_tools_exclude_direct_publish_and_raw_replacement():
    from app.v2.routes import ModelCommand
    from pydantic import ValidationError
    for op in ('publish', 'replace', 'create_task', 'update_requirements', 'approve'):
        with pytest.raises(ValidationError):
            ModelCommand(operation=op, arguments={})
    assert ModelCommand(operation='recommend').operation == 'recommend'


@pytest.mark.asyncio
async def test_three_strategies_deduplicate_and_pass_fact_versions():
    backend = Backend(); original = backend.request
    for i, row in enumerate(backend.rows):
        row['releaseFact'] = {'release_date': '2026-01-01', 'version': i + 4}
        row['salesMetric'] = {'units30d': 3, 'metricRunId': 'm'}
    backend.rows.append(dict(productId=3, price='3.00', stock=99, attributes={},
        releaseFact={'release_date': '2026-01-01', 'version': 6}, salesMetric={'units30d': 3, 'metricRunId': 'm'}))
    async def request(method, path, token, **kw):
        if path.endswith('recommendation-capabilities'):
            return {'strategies': [dict(code=s, available=True) for s in ('BUDGET', 'NEWEST', 'POPULAR')]}
        return await original(method, path, token, **kw)
    backend.request = request
    await recommend(backend)
    options = backend.writes[0][1]['options']
    assert [o['items'][0]['productId'] for o in options] == [1, 2, 3]
    assert options[1]['evidenceContext']['releaseFactVersions'] == [{'productId': 2, 'version': 5}]
    assert options[2]['evidenceContext']['metricRunId'] == 'm'


@pytest.mark.asyncio
async def test_item_replacement_preserves_split_allocations_and_all_quantities():
    backend = Backend()
    backend.view['group'] = {'options': [dict(id='o', revision=2, planId='p', strategy='BUDGET', totalAmount='5.00',
        items=[dict(productId=1, requirementAllocations=[dict(requirementId='a', quantity=2), dict(requirementId='b', quantity=1)]),
               dict(productId=9, requirementAllocations=[dict(requirementId='a', quantity=3)])], exclusions={})]}
    backend.rows = [backend.rows[1]]
    await recommend(backend, optionId='o', kind='ITEM', target={'requirementId': 'a', 'productId': 1})
    assert backend.writes[0][1]['items'] == [
        dict(productId=1, requirementAllocations=[dict(requirementId='b', quantity=1)]),
        dict(productId=2, requirementAllocations=[dict(requirementId='a', quantity=2)]),
        dict(productId=9, requirementAllocations=[dict(requirementId='a', quantity=3)])]


@pytest.mark.asyncio
async def test_popular_item_zero_sales_target_is_allowed_when_retained_item_has_sales():
    backend = Backend(); original = backend.request
    backend.rows = [dict(productId=2, price='2.00', stock=99, attributes={}, salesMetric={'units30d': 0, 'metricRunId': 'm'})]
    backend.view['group'] = {'options': [dict(id='o', revision=2, planId='p', strategy='POPULAR', totalAmount='5.00',
        items=[dict(productId=1, requirementAllocations=[dict(requirementId='a', quantity=1)]),
               dict(productId=9, requirementAllocations=[dict(requirementId='b', quantity=1)])],
        evidence={'metricRunId': 'm', 'items': [{'productId': 1, 'units30d': 0}, {'productId': 9, 'units30d': 10}]}, exclusions={})]}
    async def request(method, path, token, **kw):
        if path.endswith('recommendation-capabilities'):
            return {'strategies': [dict(code='POPULAR', available=True)]}
        return await original(method, path, token, **kw)
    backend.request = request
    result = await recommend(backend, optionId='o', kind='ITEM', target={'requirementId': 'a', 'productId': 1})
    assert result['generated'] and backend.writes[0][1]['items'][0]['productId'] == 2


def test_explanation_uses_java_amount_product_names_sources_and_real_difference():
    from app.v2.recommendation import explain
    view = {'task': {'requirements': {'ranking': 'PRICE_ASC'}}, 'group': {'options': [
        dict(strategy='BUDGET', totalAmount='10.01', items=[dict(name='基础款', quantity=1)], evidence={}),
        dict(strategy='NEWEST', totalAmount='11.12', items=[dict(name='新款', quantity=1)], evidence={
            'releaseFacts': [dict(productId=2, releaseDate='2026-12-01', sourceKind='MANUFACTURER', sourceRef='厂家资料', reviewStale=False)]})]}}
    text = explain(view, [], [])
    assert '1.11' in text and '新款' in text and '2026-12-01' in text and '厂家资料' in text


def test_replacement_explains_requote_of_retained_product():
    from app.v2.recommendation import explain
    previous = dict(id='o', totalAmount='2.00', items=[dict(productId=1,unitPrice='1.00')])
    view = {'task': {'requirements': {}}, 'group': {'options': [dict(id='o', strategy='BUDGET', totalAmount='3.00',
        items=[dict(productId=1,name='保留商品',quantity=1,unitPrice='2.00')], evidence={})]}}
    assert '重新报价' in explain(view, [], [], previous=previous)
