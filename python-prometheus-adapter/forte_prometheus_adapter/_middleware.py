"""Dependency-free ASGI and WSGI wrappers that report completed responses."""

from __future__ import annotations

from typing import Any, Callable, Iterable, Iterator

Callback = Callable[[], None]


def wrap_asgi(app: Any, on_complete: Callback) -> Any:
    async def middleware(scope: Any, receive: Any, send: Any) -> None:
        if scope.get("type") != "http":
            await app(scope, receive, send)
            return

        async def send_and_notify(message: Any) -> None:
            await send(message)
            if message.get("type") == "http.response.body" and not message.get("more_body", False):
                on_complete()

        await app(scope, receive, send_and_notify)

    return middleware


class _NotifyOnClose:
    """WSGI servers call close() once the response is fully sent (PEP 3333)."""

    def __init__(self, iterable: Iterable[bytes], on_close: Callback) -> None:
        self._iterable = iterable
        self._on_close = on_close

    def __iter__(self) -> Iterator[bytes]:
        return iter(self._iterable)

    def close(self) -> None:
        try:
            close = getattr(self._iterable, "close", None)
            if close is not None:
                close()
        finally:
            self._on_close()


def wrap_wsgi(app: Any, on_complete: Callback) -> Any:
    def middleware(environ: Any, start_response: Any) -> Iterable[bytes]:
        return _NotifyOnClose(app(environ, start_response), on_complete)

    return middleware
