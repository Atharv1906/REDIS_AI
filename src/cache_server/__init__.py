import argparse
import asyncio
import logging
import signal

from .server import CacheServer
from .store import Store


def main() -> None:
    parser = argparse.ArgumentParser(description="Educational RESP2 cache server")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=6379)
    parser.add_argument("--max-bytes", type=int, default=16 * 1024 * 1024)
    parser.add_argument("--max-clients", type=int, default=100)
    parser.add_argument("--timeout", type=float, default=30.0)
    args = parser.parse_args()

    if not 0 <= args.port <= 65535:
        parser.error("port must be between 0 and 65535")
    if args.max_bytes <= 0 or args.max_clients <= 0 or args.timeout <= 0:
        parser.error("limits and timeout must be positive and finite")

    async def run() -> None:
        server = CacheServer(Store(args.max_bytes), args.max_clients, args.timeout)
        actual_port = await server.start(args.host, args.port)
        logging.info(
            "Listening on %s:%s (volatile, unauthenticated RESP2)",
            args.host,
            actual_port,
        )
        loop = asyncio.get_running_loop()
        stop = asyncio.Event()
        for sig in (signal.SIGINT, signal.SIGTERM):
            try:
                loop.add_signal_handler(sig, stop.set)
            except NotImplementedError:
                pass
        await stop.wait()
        await server.close()

    try:
        asyncio.run(run())
    except KeyboardInterrupt:
        pass
