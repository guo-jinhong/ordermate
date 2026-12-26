"""移除预算/聚合库存/兼容过滤或改变比较器时，这些行为断言必须失败。"""
from datetime import date
from itertools import product
import random

import pytest


def req(rid, quantity=1, **kw):
    return dict(requirementId=rid, quantity=quantity, **({'constraints': [], 'preferences': []} | kw))


def candidate(pid, price, stock=99, **kw):
    return dict(productId=pid, price=price, stock=stock, attributes=kw.pop('attributes', {}), **kw)


def solve(items, pools, budget='9999.00', strategy='BUDGET', **kw):
    from app.v2.solver import solve as actual
    return actual({'items': items, 'compatibilityRules': kw.pop('rules', []),
                   'ranking': kw.pop('ranking', 'PRICE_ASC')}, budget, pools, strategy,
                  today=date(2026, 12, 3), **kw)


def test_exact_money_and_uneven_quantities():
    result = solve([req('a', 3), req('b', 2)],
                   {'a': [candidate(1, '0.10')], 'b': [candidate(2, '0.20')]}, '0.70')
    assert result['solutions'][0]['totalAmount'] == '0.70'
    assert solve([req('a', 3)], {'a': [candidate(1, '0.10')]}, '0.29')['solutions'] == []


def test_shared_sku_stock_and_compatibility_are_joint_constraints():
    pools = {'a': [candidate(1, '1.00', stock=3), candidate(2, '2.00', attributes={'charging_port': 'USB_C'})],
             'b': [candidate(1, '1.00', stock=3), candidate(3, '2.00', attributes={'connector_type': 'USB_C'})]}
    assert solve([req('a', 2), req('b', 2)], pools)['solutions'][0]['totalAmount'] == '6.00'
    result = solve([req('a'), req('b')], pools, rules=[dict(type='CHARGING_CONNECTOR_MATCH',
                  deviceRequirementId='a', accessoryRequirementId='b')])
    assert result['solutions'][0]['display'] == ((2, 1), (3, 1))


def test_brand_priority_and_newest_are_deterministic():
    pools = {'a': [candidate(1, '1.00', attributes={'brand': 'A'}, releaseFact={'release_date': '2026-01-01'}),
                   candidate(2, '2.00', attributes={'brand': 'B'}, releaseFact={'release_date': '2026-12-01'})]}
    assert solve([req('a')], pools, strategy='NEWEST')['solutions'][0]['display'] == ((2, 1),)
    items = [req('a', preferences=[dict(attribute='brand', operator='in', value=['A', 'B'])])]
    assert solve(items, pools, strategy='NEWEST', ranking='BRAND_THEN_PRICE')['solutions'][0]['display'] == ((1, 1),)


def test_popular_dense_rank_uses_equal_requirement_weights_and_skips_zero_only():
    pools = {'a': [candidate(1, '1.00', salesMetric={'units30d': 4}), candidate(2, '0.50', salesMetric={'units30d': 4})],
             'b': [candidate(3, '1.00', salesMetric={'units30d': 0})]}
    assert solve([req('a', 2), req('b')], pools, strategy='POPULAR')['solutions'][0]['display'] == ((2, 2), (3, 1))
    assert solve([req('b')], {'b': pools['b']}, strategy='POPULAR')['solutions'] == []


def test_hard_constraints_and_bounded_search_report():
    items = [req('a', constraints=[dict(attribute='ram', operator='gte', value=8)])]
    pools = {'a': [candidate(1, '1.00', attributes={'ram': 4}), candidate(2, '2.00', attributes={'ram': 8})]}
    assert solve(items, pools)['solutions'][0]['display'] == ((2, 1),)
    assert solve(items, pools, max_nodes=0)['truncated'] is True
    assert solve(items, pools, seconds=0)['truncated'] is True


def test_small_pools_match_independent_exhaustive_oracle():
    rng = random.Random(42)
    for _ in range(35):
        items = [req('a', 2), req('b'), req('c', 3)]
        pools = {rid: [candidate(i * 10 + j, str(rng.randint(1, 20))) for j in range(1, 4)]
                 for i, rid in enumerate(('a', 'b', 'c'))}
        feasible = [(2 * int(a['price']) + int(b['price']) + 3 * int(c['price']),
                     (a['productId'], b['productId'], c['productId']))
                    for a, b, c in product(*pools.values())
                    if 2 * int(a['price']) + int(b['price']) + 3 * int(c['price']) <= 55]
        result = solve(items, pools, '55.00')
        assert bool(result['solutions']) == bool(feasible)
        if feasible:
            assert result['solutions'][0]['productIds'] == min(feasible)[1]
        shuffled = {rid: list(reversed(rows)) for rid, rows in pools.items()}
        assert solve(items, shuffled, '55.00')['solutions'] == result['solutions']


@pytest.mark.parametrize('strategy', ['NEWEST', 'POPULAR'])
def test_ranked_strategies_match_independent_exhaustive_oracle(strategy):
    rng = random.Random(93)
    for _ in range(25):
        pools = {rid: [candidate(i * 10 + j, str(rng.randint(1, 15)),
                    releaseFact={'release_date': f'2026-11-{rng.randint(1, 28):02d}'},
                    salesMetric={'units30d': rng.randint(0, 8)}) for j in range(1, 4)]
                 for i, rid in enumerate(('a', 'b'))}
        oracle = []
        counts = {rid: sorted({p['salesMetric']['units30d'] for p in rows}, reverse=True) for rid, rows in pools.items()}
        for a, b in product(pools['a'], pools['b']):
            total = int(a['price']) * 3 + int(b['price'])
            if total > 40: continue
            if strategy == 'NEWEST':
                score = -int(a['releaseFact']['release_date'][-2:]) - int(b['releaseFact']['release_date'][-2:])
            else:
                if a['salesMetric']['units30d'] == b['salesMetric']['units30d'] == 0: continue
                score = counts['a'].index(a['salesMetric']['units30d']) + counts['b'].index(b['salesMetric']['units30d'])
            oracle.append((score, total, (a['productId'], b['productId'])))
        result = solve([req('a', 3), req('b')], pools, '40', strategy=strategy)
        assert bool(result['solutions']) == bool(oracle)
        if oracle: assert result['solutions'][0]['productIds'] == min(oracle)[2]


def test_four_requirements_aggregate_sku_quantity_limit():
    items = [req(rid, 25) for rid in ('a', 'b', 'c', 'd')]
    pools = {rid: [candidate(1, '1', stock=200)] for rid in ('a', 'b', 'c', 'd')}
    assert not solve(items, pools)['solutions']
