import json
import os
from typing import Any

import redis


def default_cache() -> redis.Redis:
    host = os.getenv("REDIS_HOST", "127.0.0.1")
    port = int(os.getenv("REDIS_PORT", "6379"))
    return redis.Redis(
        host=host,
        port=port,
        protocol=2,
        socket_connect_timeout=5,
        socket_timeout=5,
        decode_responses=False,
    )


cache = default_cache()


def get_product_from_database(product_id: int) -> dict[str, Any]:
    return {"id": product_id, "name": "Laptop", "price": 65000}


def get_product(product_id: int) -> dict[str, Any]:
    key = f"product:{product_id}".encode("utf-8")
    cached = cache.get(key)
    if cached is not None:
        print("Cache hit")
        return json.loads(cached)
    print("Cache miss")
    product = get_product_from_database(product_id)
    cache.set(key, json.dumps(product), ex=300)
    return product


if __name__ == "__main__":
    try:
        print(get_product(101))
        print(get_product(101))
        print(get_product(102))
        print(get_product(102))
    finally:
        cache.close()
