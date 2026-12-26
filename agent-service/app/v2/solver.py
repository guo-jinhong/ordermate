"""有界确定性组合；仅使用 Java 返回的候选事实，最终写入仍由 Java 重验。"""
from datetime import date
from decimal import Decimal, InvalidOperation
from time import monotonic


def cents(value):
    try:
        amount = Decimal(str(value))
        if not amount.is_finite() or amount < 0 or amount * 100 != (amount * 100).to_integral_value():
            raise ValueError('金额必须是非负两位小数')
        return int(amount * 100)
    except InvalidOperation as exc:
        raise ValueError('金额格式错误') from exc


def money(value):
    return f'{value // 100}.{value % 100:02d}'


def matches(attributes, constraint):
    actual, expected = attributes.get(constraint['attribute']), constraint['value']
    if actual is None:
        return False
    op = constraint['operator']
    if op == 'eq':
        return actual == expected
    if op == 'in':
        return actual in expected
    if op in {'gte', 'lte'} and not isinstance(actual, bool):
        try:
            return Decimal(str(actual)) >= Decimal(str(expected)) if op == 'gte' else Decimal(str(actual)) <= Decimal(str(expected))
        except InvalidOperation:
            return False
    return False


def items_for(cells):
    grouped = {}
    for rid, product, quantity in cells:
        pid = product['productId']
        grouped.setdefault(pid, {'productId': pid, 'requirementAllocations': []})['requirementAllocations'].append(
            {'requirementId': rid, 'quantity': quantity})
    for item in grouped.values():
        item['requirementAllocations'].sort(key=lambda a: a['requirementId'])
    return [grouped[pid] for pid in sorted(grouped)]


def display_for(items):
    return tuple(sorted((item['productId'], sum(a['quantity'] for a in item['requirementAllocations'])) for item in items))


def solve(requirements, budget, pools, strategy, *, today=None, max_nodes=100000, seconds=1, retained_positive_sales=False):
    if strategy not in {'BUDGET', 'NEWEST', 'POPULAR'}:
        raise ValueError('不支持的策略')
    ordered = sorted(requirements['items'], key=lambda r: r['requirementId'])
    if not 1 <= len(ordered) <= 4:
        raise ValueError('自动组合支持 1—4 个需求')
    end = monotonic() + max(0, seconds)
    limit = cents(budget) if budget is not None else None
    nodes = evaluated = 0
    truncated = False
    solutions = []
    ranks = {}
    candidates = {}
    for req in ordered:
        rid = req['requirementId']
        rows = sorted(pools.get(rid, []), key=lambda p: p['productId'])
        candidates[rid] = rows
        if strategy == 'POPULAR':
            counts = sorted({p['salesMetric']['units30d'] for p in rows}, reverse=True)
            ranks[rid] = {n: i + 1 for i, n in enumerate(counts)}

    def visit(pos, cells, total, totals, stock, brand, score):
        nonlocal nodes, evaluated, truncated
        if nodes >= max_nodes or monotonic() >= end:
            truncated = True
            return
        nodes += 1
        if pos == len(ordered):
            evaluated += 1
            attributes = {rid: p['attributes'] for rid, p, _ in cells}
            for rule in requirements.get('compatibilityRules', []):
                if rule['type'] != 'CHARGING_CONNECTOR_MATCH':
                    return
                port = attributes[rule['deviceRequirementId']].get('charging_port')
                if not isinstance(port, str) or port != attributes[rule['accessoryRequirementId']].get('connector_type'):
                    return
            if strategy == 'POPULAR' and not retained_positive_sales and not any(p['salesMetric']['units30d'] > 0 for _, p, _ in cells):
                return
            ids = tuple(p['productId'] for _, p, _ in cells)
            items = items_for(cells)
            solutions.append({'items': items, 'display': display_for(items), 'productIds': ids,
                              'totalAmount': money(total), 'sortKey': (brand, score, total, ids),
                              'products': [p for _, p, _ in cells]})
            return
        req = ordered[pos]
        rid, quantity = req['requirementId'], req['quantity']
        for p in candidates[rid]:
            if truncated:
                break
            pid = p['productId']
            next_total = total + cents(p['price']) * quantity
            next_quantity = totals.get(pid, 0) + quantity
            available = min(stock.get(pid, p['stock']), p['stock'])
            if limit is not None and next_total > limit or next_quantity > min(99, available):
                continue
            if any(not matches(p['attributes'], c) for c in req.get('constraints', [])):
                continue
            preference = 0
            if requirements.get('ranking') == 'BRAND_THEN_PRICE':
                for pref in req.get('preferences', []):
                    brands = pref['value']
                    brand_name = p['attributes'].get('brand')
                    preference += brands.index(brand_name) if brand_name in brands else len(brands)
            value = 0
            if strategy == 'NEWEST':
                fact = p['releaseFact']
                release = date.fromisoformat(str(fact.get('release_date', fact.get('releaseDate')))[:10])
                if release > (today or date.today()):
                    continue
                value = -release.toordinal()
            elif strategy == 'POPULAR':
                value = ranks[rid][p['salesMetric']['units30d']]
            visit(pos + 1, cells + [(rid, p, quantity)], next_total,
                  totals | {pid: next_quantity}, stock | {pid: available}, brand + preference, score + value)

    visit(0, [], 0, {}, {}, 0, 0)
    solutions.sort(key=lambda s: s['sortKey'])
    return {'solutions': solutions, 'evaluatedCombinations': evaluated, 'nodes': nodes,
            'truncated': truncated, 'stopReason': 'SEARCH_TRUNCATED' if truncated else 'EXHAUSTED'}
