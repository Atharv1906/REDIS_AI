import asyncio
import logging
import signal
from typing import Optional

from .commands import dispatch
from .resp import (
    MAX_ARGS,
    MAX_BULK,
    MAX_LINE,
    MAX_REQUEST,
    ProtocolError,
    error,
)
from .store import Store


class CacheServer:
    def __init__(
        self,
        store: Optional[Store] = None,
        max_clients: int = 100,
        timeout: float = 30.0,
    ) -> None:
        if max_clients <= 0 or timeout <= 0:
            raise ValueError("client limit and timeout must be positive")
        self.store = store or Store()
        self.max_clients = max_clients
        self.timeout = timeout
        self._server: Optional[asyncio.AbstractServer] = None
        self._writers: set[asyncio.StreamWriter] = set()
        self._client_count = 0
        self._closing = False
        self._janitor: Optional[asyncio.Task] = None

    def connection_count(self) -> int:
        return len(self._writers)

    async def start(self, host: str = "127.0.0.1", port: int = 6379) -> int:
        self._closing = False
        self._server = await asyncio.start_server(
            self._handle, host, port, limit=MAX_REQUEST
        )
        sockets = self._server.sockets or []
        if sockets:
            actual_port = sockets[0].getsockname()[1]
        else:
            actual_port = port
        self._janitor = asyncio.create_task(self._sweep_forever())
        return actual_port

    async def _sweep_forever(self) -> None:
        while not self._closing:
            await asyncio.sleep(1)
            self.store.sweep(128)

    async def _read_line(self, reader: asyncio.StreamReader, deadline: float) -> bytes:
        buf = bytearray()
        while True:
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                raise TimeoutError
            byte = await asyncio.wait_for(reader.read(1), remaining)
            if byte == b"":
                raise EOFError
            buf.extend(byte)
            if len(buf) > MAX_LINE:
                raise ProtocolError("request line too long")
            if len(buf) >= 2 and buf[-2:] == b"\r\n":
                return bytes(buf)

    def _parse_length(self, line: bytes, prefix: int, maximum: int) -> int:
        if len(line) < 3 or line[:1] != bytes([prefix]):
            raise ProtocolError("expected nonnegative RESP length")
        digits = line[1:-2]
        if not digits or any(byte < 48 or byte > 57 for byte in digits):
            raise ProtocolError("expected nonnegative RESP length")
        value = int(digits)
        if value > maximum:
            raise ProtocolError("RESP length exceeds limit")
        return value

    async def _read_request(
        self, reader: asyncio.StreamReader
    ) -> list[bytes]:
        deadline = asyncio.get_running_loop().time() + self.timeout
        line = await self._read_line(reader, deadline)
        size = len(line)
        count = self._parse_length(line, ord("*"), MAX_ARGS)
        if count == 0:
            raise ProtocolError("empty command")
        args: list[bytes] = []
        for _ in range(count):
            header = await self._read_line(reader, deadline)
            length = self._parse_length(header, ord("$"), MAX_BULK)
            size += len(header) + length + 2
            if size > MAX_REQUEST:
                raise ProtocolError("request exceeds limit")
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                raise TimeoutError
            payload = await asyncio.wait_for(reader.readexactly(length + 2), remaining)
            if payload[length:] != b"\r\n":
                raise ProtocolError("invalid bulk terminator")
            args.append(payload[:length])
        return args

    async def _write_reply(
        self, writer: asyncio.StreamWriter, reply: bytes
    ) -> None:
        try:
            writer.write(reply)
            await asyncio.wait_for(writer.drain(), self.timeout)
        except (asyncio.TimeoutError, ConnectionError, BrokenPipeError):
            writer.close()
            await writer.wait_closed()
            raise

    async def _handle(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        self._writers.add(writer)
        admitted = self._client_count < self.max_clients
        if admitted:
            self._client_count += 1
        try:
            if not admitted:
                await self._write_reply(writer, error("maximum clients reached"))
                return
            while not self._closing:
                try:
                    args = await self._read_request(reader)
                except EOFError:
                    return
                except TimeoutError:
                    await self._write_reply(writer, error("request timed out"))
                    return
                except ProtocolError as exc:
                    await self._write_reply(writer, error(str(exc)))
                    return
                reply = dispatch(self.store, args)
                await self._write_reply(writer, reply)
        except (ConnectionError, BrokenPipeError):
            return
        finally:
            if admitted:
                self._client_count -= 1
            self._writers.discard(writer)
            writer.close()
            try:
                await writer.wait_closed()
            except ConnectionError:
                pass

    async def close(self) -> None:
        self._closing = True
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()
        if self._janitor is not None:
            self._janitor.cancel()
            try:
                await self._janitor
            except asyncio.CancelledError:
                pass
        writers = list(self._writers)
        for writer in writers:
            writer.close()
        await asyncio.gather(
            *(writer.wait_closed() for writer in writers),
            return_exceptions=True,
        )
