import io
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

from cache_server.commands import dispatch
from cache_server.resp import ProtocolError, bulk, encode_request, read_request
from cache_server.store import Store


def call(store: Store, *args: str | bytes) -> bytes:
    raw = [arg if isinstance(arg, bytes) else arg.encode() for arg in args]
    return dispatch(store, raw)


class StoreTest(unittest.TestCase):
    def setUp(self) -> None:
        self.now = 100.0
        self.store = Store(clock=lambda: self.now)

    def test_expiration_persist_and_replacement(self) -> None:
        store = self.store
        self.assertEqual(-2, store.ttl(b"k"))
        self.assertTrue(store.set(b"k", b"v", 2000, None))
        self.assertEqual(2, store.ttl(b"k"))
        self.now += 1.0
        self.assertEqual(1, store.persist(b"k"))
        self.now += 5.0
        self.assertEqual(b"v", store.get(b"k"))
        self.assertEqual(-1, store.ttl(b"k"))
        self.assertEqual(0, store.persist(b"k"))
        self.assertEqual(1, store.expire(b"k", 100))
        self.assertTrue(store.set(b"k", b"new", None, None))
        self.assertEqual(-1, store.ttl(b"k"))
        self.assertEqual(1, store.expire(b"k", 100))
        self.now += 1.0
        self.assertIsNone(store.get(b"k"))
        self.assertEqual(0, store.used_bytes())

    def test_lru_accounting_and_conditionals(self) -> None:
        unit = Store.ENTRY_OVERHEAD + 2
        store = Store(unit * 2, clock=lambda: self.now)
        self.assertTrue(store.set(b"a", b"1", None, None))
        self.assertTrue(store.set(b"b", b"2", None, None))
        self.assertFalse(store.set(b"a", b"3", None, "NX"))
        self.assertFalse(store.set(b"c", b"3", None, "XX"))
        self.assertEqual(unit * 2, store.used_bytes())
        self.assertEqual(b"1", store.get(b"a"))
        self.assertTrue(store.set(b"c", b"3", None, None))
        self.assertIsNone(store.get(b"b"))
        self.assertEqual(b"1", store.get(b"a"))
        self.assertTrue(store.set(b"a", b"", None, None))
        self.assertEqual(unit * 2 - 1, store.used_bytes())

    def test_expired_entries_removed_before_eviction(self) -> None:
        unit = Store.ENTRY_OVERHEAD + 2
        store = Store(unit * 2, clock=lambda: self.now)
        store.set(b"a", b"1", None, None)
        store.set(b"b", b"2", 100, None)
        self.now += 1.0
        store.set(b"c", b"3", None, None)
        self.assertEqual(b"1", store.get(b"a"))
        self.assertEqual(b"3", store.get(b"c"))
        self.assertIsNone(store.get(b"b"))

    def test_bounded_sweep_visits_deadlines(self) -> None:
        store = Store(clock=lambda: self.now)
        for i in range(300):
            store.set(str(i).encode(), b"v", 1000, None)
        self.now += 2.0
        store.sweep(128)
        self.assertEqual(172, store.size())
        store.sweep(128)
        store.sweep(128)
        self.assertEqual(0, store.used_bytes())


class ProtocolTest(unittest.TestCase):
    def test_binary_and_pipeline(self) -> None:
        request = encode_request([b"ECHO", b"\x00\xff\r\n"]) + encode_request([b"PING"])
        stream = io.BytesIO(request)
        self.assertEqual([b"ECHO", b"\x00\xff\r\n"], read_request(stream))
        self.assertEqual([b"PING"], read_request(stream))

    def test_rejects_bad_frames_and_limits(self) -> None:
        frames = [
            b"*0\r\n",
            b"*129\r\n",
            b"PING\r\n",
            b"*-1\r\n",
            b"*1\r\n$-1\r\n",
            b"*1\r\n$x\r\n",
            b"*1\r\n$1048577\r\n",
        ]
        for frame in frames:
            with self.subTest(frame=frame):
                with self.assertRaises(ProtocolError):
                    read_request(io.BytesIO(frame))

    def test_bad_bulk_terminator_and_truncated_frame(self) -> None:
        with self.assertRaises(ProtocolError):
            read_request(io.BytesIO(b"*1\r\n$1\r\naXX"))
        with self.assertRaises(EOFError):
            read_request(io.BytesIO(b"*1\r\n$5\r\nabc"))


class CommandsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.store = Store()

    def test_command_shapes(self) -> None:
        self.assertEqual(b"+PONG\r\n", call(self.store, "ping"))
        self.assertEqual(bulk(b"hello"), call(self.store, "PING", "hello"))
        self.assertIsNone(self.store.get(b"absent"))
        self.assertEqual(b"+OK\r\n", call(self.store, "SET", "k", "v"))
        self.assertEqual(bulk(b"v"), call(self.store, "GET", "k"))
        self.assertEqual(b":2\r\n", call(self.store, "EXISTS", "k", "k", "absent"))

    def test_options_and_invalid_mutations(self) -> None:
        self.assertEqual(b"+OK\r\n", call(self.store, "SET", "k", "old"))
        bad_options = [
            ("EX",),
            ("EX", "0"),
            ("PX", "-1"),
            ("NX", "XX"),
            ("NX", "NX"),
            ("EX", "1", "PX", "1"),
            ("EX", "x"),
            ("EX", "9223372036854775807"),
            ("PX", "1_000"),
        ]
        for options in bad_options:
            with self.subTest(options=options):
                reply = call(self.store, "SET", "k", "new", *options)
                self.assertTrue(reply.startswith(b"-ERR "))
                self.assertEqual(b"old", self.store.get(b"k"))
        self.assertEqual(b"$-1\r\n", call(self.store, "SET", "absent", "v", "XX"))


if __name__ == "__main__":
    unittest.main()
