from collections import OrderedDict
from collections.abc import Callable
from time import monotonic
from typing import Optional


class Store:
    MAX_KEY = 1024
    MAX_VALUE = 1024 * 1024
    ENTRY_OVERHEAD = 64
    INT_MAX = (1 << 63) - 1

    def __init__(
        self,
        max_bytes: int = 16 * 1024 * 1024,
        clock: Callable[[], float] = monotonic,
    ) -> None:
        if max_bytes <= 0:
            raise ValueError("max_bytes must be positive")
        self.max_bytes = max_bytes
        self.clock = clock
        self.data: OrderedDict[bytes, bytes] = OrderedDict()
        self.deadlines: OrderedDict[bytes, float] = OrderedDict()
        self.used = 0

    def used_bytes(self) -> int:
        return self.used

    def size(self) -> int:
        return len(self.data)

    def delete(self, key: bytes) -> int:
        value = self.data.pop(key, None)
        deadline_removed = self.deadlines.pop(key, None)
        if value is None and deadline_removed is None:
            return 0
        if value is not None:
            self.used -= len(key) + len(value) + self.ENTRY_OVERHEAD
            return 1
        return 0

    def exists(self, key: bytes) -> bool:
        deadline = self.deadlines.get(key)
        if deadline is not None and deadline <= self.clock():
            self.delete(key)
        return key in self.data

    def get(self, key: bytes) -> Optional[bytes]:
        if not self.exists(key):
            return None
        value = self.data[key]
        self.data.move_to_end(key)
        return value

    def sweep(self, limit: int = -1) -> None:
        if limit < 0:
            count = len(self.deadlines)
        else:
            count = min(limit, len(self.deadlines))
        now = self.clock()
        for _ in range(count):
            if not self.deadlines:
                break
            key, deadline = next(iter(self.deadlines.items()))
            del self.deadlines[key]
            if deadline <= now:
                self.delete(key)
            else:
                self.deadlines[key] = deadline

    def set(
        self,
        key: bytes,
        value: bytes,
        ttl_ms: Optional[int],
        condition: Optional[str],
    ) -> bool:
        if len(key) > self.MAX_KEY or len(value) > self.MAX_VALUE:
            raise ValueError("key or value exceeds limit")
        cost = len(key) + len(value) + self.ENTRY_OVERHEAD
        if cost > self.max_bytes:
            raise ValueError("item exceeds logical memory budget")

        present = self.exists(key)
        if condition == "NX" and present:
            return False
        if condition == "XX" and not present:
            return False

        self.sweep()
        self.delete(key)
        while self.used + cost > self.max_bytes:
            if not self.data:
                break
            lru_key = next(iter(self.data))
            self.delete(lru_key)
        self.data[key] = value
        self.data.move_to_end(key)
        self.used += cost
        if ttl_ms is not None:
            self.deadlines[key] = self.clock() + ttl_ms / 1000.0
        else:
            self.deadlines.pop(key, None)
        return True

    def expire(self, key: bytes, ttl_ms: int) -> int:
        if not self.exists(key):
            return 0
        if ttl_ms <= 0:
            self.delete(key)
        else:
            self.deadlines[key] = self.clock() + ttl_ms / 1000.0
        return 1

    def ttl(self, key: bytes, milliseconds: bool = False) -> int:
        if not self.exists(key):
            return -2
        deadline = self.deadlines.get(key)
        if deadline is None:
            return -1
        remaining = max(0.0, deadline - self.clock())
        if milliseconds:
            return int(remaining * 1000)
        return int(remaining)

    def persist(self, key: bytes) -> int:
        if not self.exists(key):
            return 0
        if key not in self.deadlines:
            return 0
        del self.deadlines[key]
        return 1

    def clear(self) -> None:
        self.data.clear()
        self.deadlines.clear()
        self.used = 0
