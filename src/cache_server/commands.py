from .resp import bulk, error, integer, OK, PONG
from .store import Store


INT_MIN = -(1 << 63)
INT_MAX = (1 << 63) - 1


def _ascii_upper(value: bytes) -> bytes:
    return value.upper()


def parse_number(raw: bytes) -> int:
    if not raw:
        raise ValueError("value is not an integer or out of range")
    start = 1 if raw[:1] == b"-" else 0
    if start == len(raw):
        raise ValueError("value is not an integer or out of range")
    digits = raw[start:]
    if len(digits) > 19 or any(byte < 48 or byte > 57 for byte in digits):
        raise ValueError("value is not an integer or out of range")
    try:
        value = int(raw)
    except ValueError:
        raise ValueError("value is not an integer or out of range") from None
    if value < INT_MIN or value > INT_MAX:
        raise ValueError("value is not an integer or out of range")
    return value


def parse_duration(raw: bytes, seconds: bool) -> int:
    value = parse_number(raw)
    if seconds:
        if value > INT_MAX // 1000 or value < INT_MIN // 1000:
            raise ValueError("expiration is out of range")
        value *= 1000
    return value


def dispatch(store: Store, args: list[bytes]) -> bytes:
    try:
        if not args:
            raise ValueError("empty command")
        command = _ascii_upper(args[0])
        count = len(args) - 1

        if command == b"PING" and count in (0, 1):
            return bulk(args[1]) if count == 1 else PONG
        if command == b"ECHO" and count == 1:
            return bulk(args[1])
        if command == b"GET" and count == 1:
            return bulk(store.get(args[1]))
        if command == b"SET" and count >= 2:
            return _handle_set(store, args)
        if command == b"DEL" and count >= 1:
            deleted = sum(store.delete(key) for key in args[1:])
            return integer(deleted)
        if command == b"EXISTS" and count >= 1:
            found = sum(1 for key in args[1:] if store.exists(key))
            return integer(found)
        if command == b"TTL" and count == 1:
            return integer(store.ttl(args[1], False))
        if command == b"PTTL" and count == 1:
            return integer(store.ttl(args[1], True))
        if command == b"EXPIRE" and count == 2:
            return integer(store.expire(args[1], parse_duration(args[2], True)))
        if command == b"PEXPIRE" and count == 2:
            return integer(store.expire(args[1], parse_duration(args[2], False)))
        if command == b"PERSIST" and count == 1:
            return integer(store.persist(args[1]))
        if command == b"DBSIZE" and count == 0:
            store.sweep()
            return integer(store.size())
        if command == b"FLUSHDB" and count == 0:
            store.clear()
            return OK
        if command == b"SELECT" and count == 1:
            if parse_number(args[1]) != 0:
                raise ValueError("only database 0 is supported")
            return OK
        if (
            command == b"CLIENT"
            and count == 3
            and _ascii_upper(args[1]) == b"SETINFO"
            and _ascii_upper(args[2]) in (b"LIB-NAME", b"LIB-VER")
        ):
            return OK
        raise ValueError("unknown command, unsupported option, or wrong argument count")
    except (ValueError, OverflowError) as exc:
        return error(str(exc))


def _handle_set(store: Store, args: list[bytes]) -> bytes:
    key = args[1]
    value = args[2]
    ttl_ms = None
    condition = None
    i = 3
    while i < len(args):
        option = _ascii_upper(args[i])
        if option in (b"NX", b"XX") and condition is None:
            condition = option.decode("ascii")
        elif option in (b"EX", b"PX") and ttl_ms is None:
            i += 1
            if i >= len(args):
                raise ValueError("syntax error")
            ttl_ms = parse_duration(args[i], option == b"EX")
            if ttl_ms <= 0:
                raise ValueError("invalid expire time in SET")
        else:
            raise ValueError("syntax error")
        i += 1
    return OK if store.set(key, value, ttl_ms, condition) else bulk(None)
