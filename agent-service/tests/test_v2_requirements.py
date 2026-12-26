from uuid import uuid4
import pytest

CATALOG = {'items': [{'categoryId': 1, 'productTypes': ['phone'], 'attributeSchema': {'attributes': {
    'brand': {'type': 'bounded_string', 'maxLength': 40}, 'ram': {'type': 'integer', 'min': 1, 'max': 128}}}}]}


def normalize(args, previous=None):
    from app.v2.requirements import normalize_requirements
    return normalize_requirements(args, CATALOG, str(uuid4()), previous)


def test_missing_information_is_collected_and_unknown_attributes_are_not_written():
    result = normalize({'items': [{'categoryId': 1, 'productType': 'phone',
                        'constraints': [{'attribute': 'imaginary', 'operator': 'eq', 'value': True}]}]})
    assert result['clarifications'] and 'budget' in result['missing'] and 'quantity' in result['missing']
    assert 'imaginary' in ' '.join(result['clarifications'])


def test_budget_patch_keeps_ids_hard_conditions_and_quantities():
    previous = {'budget': '100.00', 'requirements': {'schemaVersion': 1, 'ranking': 'PRICE_ASC',
        'compatibilityRules': [], 'items': [{'requirementId': str(uuid4()), 'categoryId': 1, 'productType': 'phone',
        'quantity': 2, 'constraints': [{'attribute': 'ram', 'operator': 'gte', 'value': 8}], 'preferences': []}]}}
    result = normalize({'budget': '90.00'}, previous)
    assert result['body'] == {'budget': '90.00', 'requirements': previous['requirements']}
    assert not result['clarifications']


def test_brand_soft_preference_and_hard_constraint_stay_separate():
    result = normalize({'budget': '90.00', 'items': [{'categoryId': 1, 'productType': 'phone', 'quantity': 1,
        'constraints': [{'attribute': 'ram', 'operator': 'gte', 'value': 8}],
        'preferences': [{'attribute': 'brand', 'operator': 'in', 'value': ['A', 'B']}]}]})
    assert not result['clarifications'] and result['body']['requirements']['ranking'] == 'BRAND_THEN_PRICE'
    assert result['body']['requirements']['items'][0]['constraints'][0]['attribute'] == 'ram'


@pytest.mark.parametrize('quantity', [0, True, 1.5, 100])
def test_invalid_quantity_requires_clarification(quantity):
    result = normalize({'budget': '90', 'items': [{'categoryId': 1, 'productType': 'phone', 'quantity': quantity}]})
    assert result['clarifications']
