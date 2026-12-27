import asyncio
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

import redis

from cache_server.resp import encode_request
from cache_server.server import CacheServer
from cache_server.store import Store


class IntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.server = CacheServer(Store(), 100, 2.0)
        self.port = await self.server.start("127.0.0.1", 0)
        self.client = redis.Redis(
            host="127.0.0.1",
            port=self.port,
            protocol=2,
            socket_timeout=2,
            socket_connect_timeout=2,
        )

    async def asyncTearDown(self) -> None:
        self.client.close()
        await self.server.close()

    async def test_real_redis_client(self) -> None:
        self.assertTrue(await asyncio.to_thread(self.client.ping))
        self.assertTrue(await asyncio.to_thread(
            self.client.set, "product:101", '{"id":101}', ex=300
        ))
        self.assertEqual(
            b'{"id":101}',
            await asyncio.to_thread(self.client.get, "product:101"),
        )
        ttl = await asyncio.to_thread(self.client.ttl, "product:101")
        self.assertTrue(295 <= ttl <= 300)
        self.assertIsNone(await asyncio.to_thread(
            self.client.set, "product:101", "no", nx=True
        ))
        self.assertTrue(await asyncio.to_thread(
            self.client.set, "product:101", "yes", xx=True
        ))
        self.assertEqual(
            -1,
            await asyncio.to_thread(self.client.ttl, "product:101"),
        )
        self.assertEqual(
            1,
            await asyncio.to_thread(
                self.client.exists, "product:101", "missing"
            ),
        )
        self.assertEqual(
            1,
            await asyncio.to_thread(self.client.delete, "product:101"),
        )

    async def test_pipelining_and_flush(self) -> None:
        def pipeline() -> list:
            with self.client.pipeline(transaction=False) as pipe:
                pipe.set("pipe", "value")
                pipe.get("pipe")
                return pipe.execute()

        results = await asyncio.to_thread(pipeline)
        self.assertEqual([True, b"value"], results)
        self.assertTrue(await asyncio.to_thread(self.client.flushdb))

    async def test_wire_expiration(self) -> None:
        await asyncio.to_thread(self.client.set, "short", "value", px=30)
        await asyncio.sleep(0.05)
        self.assertIsNone(await asyncio.to_thread(self.client.get, "short"))
        self.assertEqual(
            -2,
            await asyncio.to_thread(self.client.pttl, "short"),
        )

    async def test_framing_error_closes_connection(self) -> None:
        reader, writer = await asyncio.open_connection("127.0.0.1", self.port)
        writer.write(b"*1\r\n$1\r\nxXX")
        await writer.drain()
        reply = await reader.readline()
        self.assertTrue(reply.startswith(b"-ERR "))
        trailing = await reader.read()
        self.assertEqual(b"", trailing)
        writer.close()
        await writer.wait_closed()
        reader, writer = await asyncio.open_connection("127.0.0.1", self.port)
        writer.write(encode_request([b"PING"]))
        await writer.drain()
        self.assertEqual(b"+PONG\r\n", await reader.readline())
        writer.close()
        await writer.wait_closed()

    async def test_request_timeout(self) -> None:
        limited = CacheServer(Store(), 1, 0.1)
        port = await limited.start("127.0.0.1", 0)
        try:
            reader, writer = await asyncio.open_connection("127.0.0.1", port)
            writer.write(b"*")
            await writer.drain()
            await asyncio.sleep(0.2)
            reply = await asyncio.wait_for(reader.readline(), 1)
            self.assertIn(b"request timed out", reply)
            writer.close()
            await writer.wait_closed()
        finally:
            await limited.close()

    async def test_command_error_keeps_connection_usable(self) -> None:
        reader, writer = await asyncio.open_connection("127.0.0.1", self.port)
        writer.write(encode_request([b"NOPE"]) + encode_request([b"PING"]))
        await writer.drain()
        first = await reader.readline()
        second = await reader.readline()
        self.assertTrue(first.startswith(b"-ERR "))
        self.assertEqual(b"+PONG\r\n", second)
        writer.close()
        await writer.wait_closed()


if __name__ == "__main__":
    unittest.main()
