from io import BytesIO
from typing import BinaryIO, Optional


MAX_ARGS = 128
MAX_BULK = 1024 * 1024
MAX_REQUEST = 2 * MAX_BULK + 4096
MAX_LINE = 128

OK = b"+OK\r\n"
PONG = b"+PONG\r\n"
NIL = b"$-1\r\n"


class ProtocolError(ValueError):
    pass


def _read_line(stream: BinaryIO) -> bytes:
    buf = bytearray()
    while True:
        byte = stream.read(1)
        if byte == b"":
            raise EOFError("stream ended mid-line")
        buf.extend(byte)
        if len(buf) > MAX_LINE:
            raise ProtocolError("request line too long")
        if len(buf) >= 2 and buf[-2:] == b"\r\n":
            return bytes(buf)


def _parse_length(line: bytes, prefix: int, maximum: int) -> int:
    if len(line) < 3 or line[:1] != bytes([prefix]):
        raise ProtocolError("expected nonnegative RESP length")
    digits = line[1:-2]
    if not digits:
        raise ProtocolError("expected nonnegative RESP length")
    if any(byte < 48 or byte > 57 for byte in digits):
        raise ProtocolError("expected nonnegative RESP length")
    value = int(digits)
    if value > maximum:
        raise ProtocolError("RESP length exceeds limit")
    return value


def read_request(stream: BinaryIO) -> list[bytes]:
    line = _read_line(stream)
    size = len(line)
    count = _parse_length(line, ord("*"), MAX_ARGS)
    if count == 0:
        raise ProtocolError("empty command")
    args: list[bytes] = []
    for _ in range(count):
        header = _read_line(stream)
        length = _parse_length(header, ord("$"), MAX_BULK)
        size += len(header) + length + 2
        if size > MAX_REQUEST:
            raise ProtocolError("request exceeds limit")
        payload = stream.read(length + 2)
        if len(payload) != length + 2:
            raise EOFError("stream ended mid-bulk")
        if payload[length:] != b"\r\n":
            raise ProtocolError("invalid bulk terminator")
        args.append(payload[:length])
    return args


def bulk(value: Optional[bytes]) -> bytes:
    if value is None:
        return NIL
    return b"$" + str(len(value)).encode("ascii") + b"\r\n" + value + b"\r\n"


def integer(value: int) -> bytes:
    return b":" + str(value).encode("ascii") + b"\r\n"


def error(message: str) -> bytes:
    return b"-ERR " + message.encode("utf-8", "replace") + b"\r\n"


def encode_request(args: list[bytes]) -> bytes:
    return b"*" + str(len(args)).encode("ascii") + b"\r\n" + b"".join(
        bulk(arg) for arg in args
    )
