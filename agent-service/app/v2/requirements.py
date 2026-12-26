"""结合真实分类 schema 校验模型提取结果；更新默认保留未涉及的条件。"""
import copy
from decimal import Decimal, InvalidOperation
from uuid import UUID, uuid5
from app.v2.solver import cents, money


def normalize_requirements(args, catalog, request_id, previous=None):
    questions, missing = [], []
    def ask(field, text):
        missing.append(field); questions.append(text)
    if set(args) - {'budget', 'items', 'compatibilityRules', 'ranking'}:
        ask('arguments', '请使用预算、商品需求、兼容规则和品牌偏好描述采购条件。')
    old = (previous or {}).get('requirements', {})
    budget = args.get('budget', (previous or {}).get('budget'))
    if budget is None and 'budget' not in args and not previous:
        ask('budget', '请说明商品总预算，或明确不限预算。')
    elif budget is not None:
        try:
            budget = money(cents(budget))
            if cents(budget) == 0:
                raise ValueError()
        except (ValueError, TypeError):
            ask('budget', '预算请使用大于零、最多两位小数的金额。')
    items = copy.deepcopy(old.get('items', []))
    if 'items' in args:
        if not isinstance(args['items'], list):
            ask('items', '请列出需要的商品。')
        elif not previous:
            items = copy.deepcopy(args['items'])
        else:
            # 更新以稳定需求 ID 定位，不能用名称或列表下标猜测旧项。
            for patch in args['items']:
                rid = patch.get('requirementId') if isinstance(patch, dict) else None
                existing = next((r for r in items if r['requirementId'] == rid), None)
                if existing is None:
                    ask('requirementId', '请明确要修改的原需求；新增采购任务请先结束当前任务。')
                else:
                    existing.update(copy.deepcopy(patch))
    if not 1 <= len(items) <= 4:
        ask('items', '自动组合支持一到四类需求，请明确品类、类型和数量。')
    categories = {c['categoryId']: c for c in catalog['items']}
    for index, item in enumerate(items):
        if not isinstance(item, dict):
            ask('items', '商品需求格式不正确。'); continue
        if set(item) - {'requirementId', 'categoryId', 'productType', 'quantity', 'query', 'constraints', 'preferences'}:
            ask('items', '请区分硬条件 constraints 和品牌软偏好 preferences。')
        item.setdefault('requirementId', str(uuid5(UUID(request_id), f'requirement:{index}')))
        try:
            item['requirementId'] = str(UUID(item['requirementId']))
        except (ValueError, TypeError, AttributeError):
            ask('requirementId', '需求标识无效。')
        if type(item.get('quantity')) is not int or not 1 <= item['quantity'] <= 99:
            ask('quantity', f'第 {index + 1} 类商品需要多少件（1—99）？')
        category = categories.get(item.get('categoryId'))
        if not category or item.get('productType') not in category['productTypes']:
            ask('category', f'请明确第 {index + 1} 类商品对应的在售品类和类型。')
        schema = ((category or {}).get('attributeSchema') or {}).get('attributes', {})
        if item.get('query') is not None and (not isinstance(item['query'], str) or len(item['query']) > 200):
            ask('query', '商品关键词最多 200 字。')
        for field in ('constraints', 'preferences'):
            item.setdefault(field, [])
            if not isinstance(item[field], list):
                ask(field, '条件需要逐条列出。'); continue
            for condition in item[field]:
                if not isinstance(condition, dict) or set(condition) != {'attribute', 'operator', 'value'}:
                    ask(field, '条件需包含属性、操作符和取值。'); continue
                attr, op, value = condition['attribute'], condition['operator'], condition['value']
                if field == 'preferences':
                    if attr != 'brand' or op != 'in' or not isinstance(value, list) or not 1 <= len(value) <= 10 or any(not isinstance(v, str) or not v.strip() or len(v) > 40 for v in value):
                        ask(field, '目前软偏好支持按顺序列出的品牌；其他偏好请明确是否作为硬条件。')
                    continue
                definition = schema.get(attr)
                if not definition:
                    ask(field, f'商品资料未定义 {attr}，请调整该硬条件。'); continue
                if definition.get('productTypes') and item.get('productType') not in definition['productTypes']:
                    ask(field, f'{attr} 不适用于该商品类型。'); continue
                if not valid_constraint(definition, op, value):
                    ask(field, f'{attr} 的条件或取值不符合当前商品资料，请重新说明。')
    ranking = args.get('ranking', old.get('ranking', 'PRICE_ASC'))
    if any(r.get('preferences') for r in items if isinstance(r, dict)):
        ranking = 'BRAND_THEN_PRICE'
    if ranking not in {'PRICE_ASC', 'BRAND_THEN_PRICE'}:
        ask('ranking', '目前支持价格排序或品牌优先排序。')
    rules = args.get('compatibilityRules', old.get('compatibilityRules', []))
    ids = [r.get('requirementId') for r in items if isinstance(r, dict)]
    if len(ids) != len(set(ids)):
        ask('requirementId', '需求标识重复。')
    if not isinstance(rules, list) or len(rules) > 4:
        ask('compatibilityRules', '兼容规则最多四条。')
    else:
        for rule in rules:
            if not isinstance(rule, dict) or set(rule) != {'type', 'deviceRequirementId', 'accessoryRequirementId'} or rule['type'] != 'CHARGING_CONNECTOR_MATCH' or rule['deviceRequirementId'] not in ids or rule['accessoryRequirementId'] not in ids or rule['deviceRequirementId'] == rule['accessoryRequirementId']:
                ask('compatibilityRules', '请明确需要匹配充电接口的设备与配件需求。')
    return {'body': {'budget': budget, 'requirements': {'schemaVersion': 1, 'items': items,
                'compatibilityRules': rules, 'ranking': ranking}}, 'clarifications': list(dict.fromkeys(questions)),
            'missing': list(dict.fromkeys(missing))}


def valid_constraint(definition, op, value):
    kind = definition['type']
    allowed = {'eq'} if kind == 'boolean' else {'eq', 'in'} if kind in {'enum', 'bounded_string'} else {'eq', 'in', 'gte', 'lte'}
    if op not in allowed:
        return False
    values = value if op == 'in' and isinstance(value, list) else [value]
    if op == 'in' and (not isinstance(value, list) or not 1 <= len(value) <= 50):
        return False
    for v in values:
        if kind == 'boolean':
            if type(v) is not bool: return False
        elif kind == 'enum':
            if v not in definition['values']: return False
        elif kind == 'bounded_string':
            if not isinstance(v, str) or len(v) > definition['maxLength']: return False
        else:
            if kind == 'integer' and type(v) is not int or kind == 'decimal' and not isinstance(v, str): return False
            try:
                number = Decimal(str(v))
                if not number.is_finite(): return False
                if definition.get('min') is not None and number < Decimal(str(definition['min'])): return False
                if definition.get('max') is not None and number > Decimal(str(definition['max'])): return False
                if kind == 'decimal' and -number.as_tuple().exponent > definition.get('maxScale', 2): return False
            except InvalidOperation:
                return False
    return True
