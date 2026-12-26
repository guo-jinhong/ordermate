"""OrderMate 2.0 演示属性引导脚本（第二层 B）。

用途：给仓库自带的 10 件演示商品设置 product_type 和少量人工定义的演示属性，
并按需补充 101—105 演示商品。只在 ID 与名称同时匹配仓库种子时更新，
不改动已有商品的价格、库存、销量与旧分类；重复执行结果一致。

用法：
    # 预览将要发生的变更（默认，不写库）
    agent-service\\.venv\\Scripts\\python.exe scripts\\seed-v2-demo-catalog.py
    # 实际写入
    agent-service\\.venv\\Scripts\\python.exe scripts\\seed-v2-demo-catalog.py --apply

连接信息取自本地 .env：优先 DB_USERNAME/DB_PASSWORD（业务账号），
否则回退 MYSQL_USER/MYSQL_PASSWORD。脚本不打印口令。
"""
import json
import os
import sys
from pathlib import Path

root = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(root / "agent-service"))
try:  # 本地 .env 提供 DB_USERNAME/DB_PASSWORD，脚本不打印口令
    from dotenv import load_dotenv
    load_dotenv(root / ".env")
except ImportError:
    pass
from app.config import Settings  # noqa: E402
import pymysql  # noqa: E402

APPLY = "--apply" in sys.argv

SCHEMAS = {
    1: {  # Electronics
        "productTypes": ["smartphone", "headphones", "laptop", "charger", "keyboard", "mouse"],
        "attributes": {
            "product_type": {"type": "enum", "values": ["smartphone", "headphones", "laptop", "charger", "keyboard", "mouse"]},
            "brand": {"type": "bounded_string", "maxLength": 40},
            "wireless": {"type": "boolean"},
            "bluetooth": {"type": "boolean"},
            "storage_gb": {"type": "integer", "min": 32, "max": 4096, "unit": "GB"},
            "charging_port": {"type": "enum", "values": ["usb_c", "lightning", "micro_usb"],
                              "productTypes": ["smartphone", "headphones", "laptop", "keyboard", "mouse", "charger"]},
            "connector_type": {"type": "enum", "values": ["usb_c", "lightning", "micro_usb"],
                               "productTypes": ["charger"]},
        },
    },
    2: {  # Clothing
        "productTypes": ["t_shirt", "running_shoes"],
        "attributes": {
            "product_type": {"type": "enum", "values": ["t_shirt", "running_shoes"]},
            "brand": {"type": "bounded_string", "maxLength": 40},
            "size": {"type": "bounded_string", "maxLength": 10},
            "color": {"type": "bounded_string", "maxLength": 20},
            "gender": {"type": "enum", "values": ["men", "women", "unisex"]},
        },
    },
    3: {  # Home
        "productTypes": ["mug_set", "kettle"],
        "attributes": {
            "product_type": {"type": "enum", "values": ["mug_set", "kettle"]},
            "material": {"type": "enum", "values": ["ceramic", "stainless_steel", "glass"]},
            "capacity_ml": {"type": "integer", "min": 100, "max": 5000, "unit": "ml"},
        },
    },
    4: {  # Books
        "productTypes": ["book"],
        "attributes": {
            "product_type": {"type": "enum", "values": ["book"]},
            "author": {"type": "bounded_string", "maxLength": 60},
            "language": {"type": "enum", "values": ["zh", "en"]},
        },
    },
    5: {  # Sports
        "productTypes": ["yoga_mat", "dumbbells"],
        "attributes": {
            "product_type": {"type": "enum", "values": ["yoga_mat", "dumbbells"]},
            "weight_kg": {"type": "decimal", "maxScale": 1, "min": 0.5, "max": 50, "unit": "kg"},
            "thickness_mm": {"type": "integer", "min": 1, "max": 20, "unit": "mm"},
        },
    },
}

# 仅在 id 与 name 同时匹配仓库种子时更新（演示配置，不代表真实业务数据）。
PRODUCT_ATTRIBUTES = {
    1: ("Wireless Headphones", {"product_type": "headphones", "brand": "SoundWave", "wireless": True, "bluetooth": True}),
    2: ("Smartphone X", {"product_type": "smartphone", "brand": "Nova", "storage_gb": 256, "charging_port": "usb_c"}),
    3: ("Laptop Pro 14", {"product_type": "laptop", "brand": "Nova", "storage_gb": 1024, "charging_port": "usb_c"}),
    4: ("Cotton T-Shirt", {"product_type": "t_shirt", "brand": "Basics", "size": "M", "color": "white", "gender": "unisex"}),
    5: ("Running Sneakers", {"product_type": "running_shoes", "brand": "TrailX", "size": "42", "color": "black", "gender": "unisex"}),
    6: ("Ceramic Mug Set", {"product_type": "mug_set", "material": "ceramic", "capacity_ml": 350}),
    7: ("Stainless Steel Kettle", {"product_type": "kettle", "material": "stainless_steel", "capacity_ml": 1500}),
    8: ("Spring Framework Guide", {"product_type": "book", "author": "Craig Walls", "language": "en"}),
    9: ("Yoga Mat", {"product_type": "yoga_mat", "weight_kg": "1.0", "thickness_mm": 6}),
    10: ("Adjustable Dumbbells", {"product_type": "dumbbells", "weight_kg": "20.0"}),
}

DEMO_PRODUCTS = [
    (101, "Smartphone Lite", "入门款手机，演示用", "1999.00", 40, 1,
     {"product_type": "smartphone", "brand": "Nova", "storage_gb": 128, "charging_port": "usb_c"}),
    (102, "Bluetooth Earbuds", "真无线耳机，演示用", "299.00", 80, 1,
     {"product_type": "headphones", "brand": "SoundWave", "wireless": True, "bluetooth": True}),
    (103, "USB-C Charger", "65W 快充，演示用", "89.00", 100, 1,
     {"product_type": "charger", "brand": "Volt", "charging_port": "usb_c", "connector_type": "usb_c"}),
    (104, "Wireless Keyboard", "蓝牙键盘，演示用", "129.00", 60, 1,
     {"product_type": "keyboard", "brand": "KeyLab", "wireless": True}),
    (105, "Wireless Mouse", "静音无线鼠标，演示用", "99.00", 70, 1,
     {"product_type": "mouse", "brand": "KeyLab", "wireless": True}),
]

cfg = Settings.from_env()
user = os.getenv("DB_USERNAME") or cfg.mysql_user
password = os.getenv("DB_PASSWORD") or cfg.mysql_password
database = os.getenv("MYSQL_DATABASE", "ecommerce_db")
connection = pymysql.connect(host=cfg.mysql_host, port=int(cfg.mysql_port), user=user,
                             password=password, database=database, charset="utf8mb4",
                             autocommit=False)

changes = []
CATEGORY_NAMES = {1: "Electronics", 2: "Clothing", 3: "Home", 4: "Books", 5: "Sports"}
PRODUCT_CATEGORIES = {1: 1, 2: 1, 3: 1, 4: 2, 5: 2, 6: 3, 7: 3, 8: 4, 9: 5, 10: 5}
compatible_categories = set()


def dumps(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True)


try:
    with connection.cursor() as cursor:
        # 先检查固定演示 ID 冲突，发生冲突时整批失败，绝不提交其他初始化数据。
        for product_id, expected_name, *_ in DEMO_PRODUCTS:
            cursor.execute("SELECT name FROM products WHERE id=%s", (product_id,))
            existing = cursor.fetchone()
            if existing and existing[0] != expected_name:
                raise SystemExit(f"冲突：演示 ID {product_id} 已被其他商品占用，本批未写入")
        for category_id, schema in SCHEMAS.items():
            cursor.execute("SELECT name, attribute_schema, attribute_schema_version FROM categories WHERE id=%s FOR UPDATE",
                           (category_id,))
            row = cursor.fetchone()
            if row is None:
                changes.append(f"跳过分类 {category_id}：不存在")
                continue
            name, stored, version = row
            if name != CATEGORY_NAMES[category_id]:
                changes.append(f"跳过分类 {category_id}：名称不匹配仓库种子")
                continue
            version = int(version or 0)
            current = json.loads(stored) if stored else None
            if current and current.get("productTypes") == schema["productTypes"] \
                    and current.get("attributes") == schema["attributes"]:
                changes.append(f"分类schema 已是最新：{category_id} {name} v{version}")
                compatible_categories.add(category_id)
                continue
            if stored is not None or version != 0:
                changes.append(f"保留分类 {category_id}：已有人工维护的 schema 或版本")
                continue
            compatible_categories.add(category_id)
            new_version = version + 1
            payload = {"schemaVersion": new_version, "productTypes": schema["productTypes"],
                       "attributes": schema["attributes"]}
            changes.append(f"分类schema -> {category_id} {name} v{new_version}")
            if APPLY:
                cursor.execute("UPDATE categories SET attribute_schema=%s, attribute_schema_version=%s WHERE id=%s",
                               (dumps(payload), new_version, category_id))

        for product_id, (expected_name, attributes) in PRODUCT_ATTRIBUTES.items():
            cursor.execute("SELECT name, attributes, attributes_version, category_id FROM products WHERE id=%s FOR UPDATE", (product_id,))
            row = cursor.fetchone()
            if row is None:
                changes.append(f"跳过商品 {product_id}：不存在")
                continue
            name, stored, version, category_id = row
            if name != expected_name:
                changes.append(f"跳过商品 {product_id}：名称不匹配仓库种子（{name}）")
                continue
            if category_id != PRODUCT_CATEGORIES[product_id] or category_id not in compatible_categories:
                changes.append(f"跳过商品 {product_id}：分类或 schema 与演示配置不匹配")
                continue
            if stored is not None and dumps(json.loads(stored)) == dumps(attributes):
                changes.append(f"商品属性 已是最新：{product_id} {name}")
                continue
            if stored is not None or int(version or 0) != 0:
                changes.append(f"保留商品 {product_id}：已有人工维护的属性或版本")
                continue
            changes.append(f"商品属性 -> {product_id} {name} v{int(version or 0) + 1}")
            if APPLY:
                cursor.execute("UPDATE products SET attributes=%s, attributes_version=%s WHERE id=%s",
                               (dumps(attributes), int(version or 0) + 1, product_id))

        for product_id, name, description, price, stock, category_id, attributes in DEMO_PRODUCTS:
            if category_id not in compatible_categories:
                changes.append(f"跳过演示商品 {product_id}：分类 schema 与演示配置不匹配")
                continue
            cursor.execute("SELECT name, attributes FROM products WHERE id=%s", (product_id,))
            row = cursor.fetchone()
            if row is None:
                changes.append(f"新增演示商品 {product_id} {name} {price} x{stock}")
                if APPLY:
                    cursor.execute(
                        "INSERT INTO products(id,name,description,price,stock,sold_count,category_id,status,"
                        "attributes,attributes_version) VALUES (%s,%s,%s,%s,%s,0,%s,1,%s,1)",
                        (product_id, name, description, price, stock, category_id, dumps(attributes)))
                continue
            if row[0] != name:
                changes.append(f"冲突：ID {product_id} 已被其他商品占用（{row[0]}），不覆盖")
                continue
            changes.append(f"演示商品已存在：{product_id} {name}")
    if APPLY:
        connection.commit()
    else:
        connection.rollback()
finally:
    connection.close()

for line in changes:
    print(line)
print(f"\n{'已写入' if APPLY else '预览模式（加 --apply 写入）'}：{len(changes)} 项")
