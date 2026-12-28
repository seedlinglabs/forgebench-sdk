"""HTTP transport shared by the sync and async clients.

Centralizes: base-URL handling, the ``Authorization: Bearer sk_...`` header
(the SDK is the permanent programmatic/api-key path), JSON (de)serialization,
typed error mapping, bounded retries on transient failures, and Server-Sent
Events parsing for streamed chat completions.

Retries (contract: packages/sdk-contract/retry.json): reads (GET/PUT/DELETE)
retry on 408/425/429/5xx, read timeouts and transport errors. Writes
(POST/PATCH) retry ONLY when the server cannot have processed them: a 429, or
a failure to connect. Never on a 5xx or a dropped connection mid-request — a
replay would be a second effect. A write the caller marks ``idempotent``
(sending it twice has the same effect as once — trace batches, stored by step
id) retries like a read. So does a POST to an ``_IDEMPOTENCY_KEY_PATHS`` route
(chat): it carries one ``Idempotency-Key`` per logical call, the same on each
retry, and the control plane claims the key before any budget hold or upstream
call, so a retry replays the stored response or answers 409 and is never
billed twice. Such a call also retries a 409 ``idempotency_key_in_flight``
(the first call with its key is still running) after its ``Retry-After``; a
409 completed or reused is final. The key is on the raised error
(``idempotency_key``). A stream follows its request's rule before it opens;
once it has started nothing is retried.
"""

from __future__ import annotations

import asyncio
import json
import logging
import random
import re
import time
import uuid
from typing import Any, Callable, Dict, Iterator, Mapping, Optional
from urllib.parse import quote

import httpx

from ._exceptions import (
    APIError,
    ForgebenchConnectionError,
    ForgebenchError,
    StreamError,
    raise_for_response,
)
from ._planes import Addresses
from ._trust import ssl_context
from .version import __version__

logger = logging.getLogger("forgebench")

DEFAULT_BASE_URL = "https://api.forgebench.ai"
DEFAULT_TIMEOUT = 60.0
DEFAULT_MAX_RETRIES = 2
_RETRY_STATUSES = frozenset({408, 425, 429, 500, 502, 503, 504})

# httpx's ``timeout`` only bounds each individual socket read -- a connection
# that stays open and technically alive, but trickles (or stops sending)
# data slower than that per-read window never trips it and the stream never
# ends. This is a SEPARATE, cumulative wall-clock deadline over the WHOLE
# streamed call, so a stalled-but-alive stream still gets closed out.
DEFAULT_STREAM_TIMEOUT = 300.0


def _normalize_base_url(base_url: str) -> str:
    # Ensure a single trailing slash so urljoin treats it as a directory.
    return base_url.rstrip("/") + "/"


def _build_headers(api_key: Optional[str], extra: Optional[Mapping[str, str]]) -> Dict[str, str]:
    headers = {
        "Accept": "application/json",
        "User-Agent": f"forgebench-sdk-python/{__version__}",
    }
    if api_key:
        headers["Authorization"] = f"Bearer {api_key}"
    if extra:
        headers.update(_without_idempotency_key(extra))
    return headers


_warned_default_key = False


def _without_idempotency_key(headers: Mapping[str, str]) -> Dict[str, str]:
    """Client-wide headers minus any ``Idempotency-Key``: one key shared by every
    call would make the second call a replay or a 409. Warns once per process."""
    global _warned_default_key
    name = "idempotency-key"
    kept = {k: v for k, v in headers.items() if k.lower() != name}
    if len(kept) != len(headers) and not _warned_default_key:
        _warned_default_key = True
        logger.warning(
            "forgebench: ignoring the Idempotency-Key in the client's default headers; every call would share "
            "it. Each chat call mints its own key; pass one per call in extra_headers to choose it."
        )
    return kept


def _strip_client_idempotency_key(client_headers: httpx.Headers) -> None:
    """The same rule for a caller-supplied httpx client's own default headers."""
    if "idempotency-key" in client_headers:
        _without_idempotency_key({IDEMPOTENCY_KEY_HEADER: client_headers["idempotency-key"]})
        del client_headers["idempotency-key"]


_UNSAFE_METHODS = frozenset({"POST", "PATCH"})
# Raised before a single request byte reached the server.
_CONNECT_ERRORS = (httpx.ConnectError, httpx.ConnectTimeout)


IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
_IDEMPOTENCY_KEY_PATHS = frozenset({"/v1/chat/completions", "/v1/responses", "/v1/messages"})


def _mints_idempotency_key(method: str, path: str) -> bool:
    """Whether a request gets an ``Idempotency-Key`` (and so retries as idempotent)."""
    route = "/" + path.lstrip("/").split("?", 1)[0]
    return method.upper() == "POST" and route in _IDEMPOTENCY_KEY_PATHS


def _with_idempotency_key(
    headers: Optional[Mapping[str, Optional[str]]],
) -> "tuple[Dict[str, Optional[str]], str]":
    """``headers`` plus a fresh uuid4 key unless the caller set one for this call
    (in any case), and the key sent. A client-wide default never counts."""
    out = dict(headers or {})
    name = IDEMPOTENCY_KEY_HEADER.lower()
    for k, v in out.items():
        if k.lower() == name and v is not None:
            return out, v
    key = str(uuid.uuid4())
    out[IDEMPOTENCY_KEY_HEADER] = key
    return out, key


IDEMPOTENCY_KEY_IN_FLIGHT = "idempotency_key_in_flight"


def _retry_conflict(code: Optional[str]) -> bool:
    """Whether a 409 with ``code`` may be retried: only while the first call with the key still runs."""
    return code == IDEMPOTENCY_KEY_IN_FLIGHT


def _api_error(response: httpx.Response) -> APIError:
    """The typed error for a read non-2xx response (not raised)."""
    try:
        raise_for_response(response)
    except APIError as exc:
        return exc
    raise AssertionError("not an error response")  # pragma: no cover


def _retry_status(method: str, status: int, idempotent: bool = False) -> bool:
    if method.upper() in _UNSAFE_METHODS and not idempotent:
        return status == 429
    return status in _RETRY_STATUSES


def _retry_exc(method: str, exc: BaseException, idempotent: bool = False) -> bool:
    return idempotent or method.upper() not in _UNSAFE_METHODS or isinstance(exc, _CONNECT_ERRORS)


# Backoff and Retry-After: the same numbers in all three SDKs (retry.json).
_RETRY_AFTER_MAX_S = 30.0


def _backoff_seconds(attempt: int) -> float:
    """Exponential backoff, 0.5s doubling to 8s, with equal jitter (half to full)."""
    base = min(0.5 * (2 ** attempt), 8.0)
    return base / 2 + random.random() * base / 2


def seg(value: Any) -> str:
    """One percent-encoded URL path segment; refuses ids that would change the route (``""``, ``.``, ``..``)."""
    text = str(value)
    if text in ("", ".", ".."):
        raise ValueError("id must be a non-empty path segment (not '.' or '..')")
    return quote(text, safe="")


# retry.json: plain non-negative decimal seconds only ("1_0", "0x10", "5d", "1e1" are not).
_RETRY_AFTER_DECIMAL = re.compile(r"[0-9]+(\.[0-9]+)?")


def _retry_after_seconds(response: httpx.Response, attempt: int) -> float:
    ra = (response.headers.get("retry-after") or "").strip()
    if _RETRY_AFTER_DECIMAL.fullmatch(ra):  # anything else (an HTTP-date, ...): fall back to backoff
        return min(float(ra), _RETRY_AFTER_MAX_S)
    return _backoff_seconds(attempt)


class SyncTransport:
    def __init__(
        self,
        *,
        api_key: Optional[str],
        base_url: str,
        timeout: float,
        max_retries: int,
        default_headers: Optional[Mapping[str, str]],
        http_client: Optional[httpx.Client] = None,
        control_url: Optional[str] = None,
    ) -> None:
        self._base_url = _normalize_base_url(base_url)
        self._addresses = Addresses(base_url, control_url)
        self._api_key = api_key
        self._max_retries = max(0, int(max_retries))
        self._owns_client = http_client is None
        self._client = http_client or httpx.Client(
            verify=ssl_context(),
            timeout=timeout,
            headers=_build_headers(api_key, default_headers),
        )
        if http_client is not None:
            # Caller-supplied client: merge our auth/UA without clobbering theirs.
            for k, v in _build_headers(api_key, default_headers).items():
                self._client.headers.setdefault(k, v)
            _strip_client_idempotency_key(self._client.headers)

    @property
    def base_url(self) -> str:
        return self._base_url

    def request(
        self,
        method: str,
        path: str,
        *,
        json_body: Optional[Any] = None,
        params: Optional[Mapping[str, Any]] = None,
        headers: Optional[Mapping[str, str]] = None,
        idempotent: bool = False,
    ) -> Any:
        response = self._send(
            method, path, json_body=json_body, params=params, headers=headers, stream=False,
            idempotent=idempotent,
        )
        if self._addresses.read_from_control(method, path, response):
            response = self._held_by_control(method, path, params, headers, response)
        try:
            raise_for_response(response)
            if response.status_code == 204 or not response.content:
                return None
            return response.json()
        finally:
            response.close()

    def _held_by_control(
        self,
        method: str,
        path: str,
        params: Optional[Mapping[str, Any]],
        headers: Optional[Mapping[str, str]],
        plane_answer: httpx.Response,
    ) -> httpx.Response:
        """The control plane's copy of a run or task, or ``plane_answer`` when it has none to give."""
        try:
            response = self._send(
                method, path, json_body=None, params=params, headers=headers, stream=False, from_control=True
            )
        except ForgebenchError:
            return plane_answer
        return response if response.is_success else plane_answer

    def request_raw(
        self,
        method: str,
        path: str,
        *,
        json_body: Optional[Any] = None,
        data: Optional[Mapping[str, Any]] = None,
        files: Optional[Any] = None,
        params: Optional[Mapping[str, Any]] = None,
        headers: Optional[Mapping[str, str]] = None,
    ) -> httpx.Response:
        """Like :meth:`request` but returns the (fully read) response, for
        multipart uploads and binary bodies (audio) whose headers matter."""
        response = self._send(
            method,
            path,
            json_body=json_body,
            params=params,
            headers=headers,
            stream=False,
            data=data,
            files=files,
        )
        try:
            raise_for_response(response)
            response.read()
            return response
        finally:
            response.close()

    def stream_sse(
        self,
        method: str,
        path: str,
        *,
        json_body: Optional[Any] = None,
        params: Optional[Mapping[str, Any]] = None,
        headers: Optional[Mapping[str, str]] = None,
        max_stream_seconds: float = DEFAULT_STREAM_TIMEOUT,
        require_terminal: bool = False,
        on_response: Optional[Callable[[httpx.Response], None]] = None,
    ) -> Iterator[Dict[str, Any]]:
        response = self._send(
            method, path, json_body=json_body, params=params, headers=headers, stream=True
        )
        try:
            if not response.is_success:
                response.read()
                raise_for_response(response)
            if on_response is not None:
                on_response(response)
            reader = _SseReader(require_terminal)
            deadline = time.monotonic() + max_stream_seconds
            for raw_line in response.iter_lines():
                if time.monotonic() >= deadline:
                    raise ForgebenchConnectionError(
                        f"stream exceeded overall timeout of {max_stream_seconds}s "
                        "(connection stayed open but stopped making progress)"
                    )
                for data in reader.feed(raw_line):
                    yield data
            reader.finish()
        finally:
            response.close()

    def _send(
        self,
        method: str,
        path: str,
        *,
        json_body: Optional[Any],
        params: Optional[Mapping[str, Any]],
        stream: bool,
        headers: Optional[Mapping[str, str]] = None,
        data: Optional[Mapping[str, Any]] = None,
        files: Optional[Any] = None,
        idempotent: bool = False,
        from_control: bool = False,
    ) -> httpx.Response:
        url = self._addresses.resolve(self._client, path, from_control=from_control)
        key: Optional[str] = None
        if _mints_idempotency_key(method, path):
            # One key per logical call, sent on each of its retries.
            headers, key = _with_idempotency_key(headers)
            idempotent = True
        last_exc: Optional[BaseException] = None
        for attempt in range(self._max_retries + 1):
            try:
                req = self._client.build_request(
                    method,
                    url,
                    json=json_body,
                    data=data,
                    files=files,
                    params=_clean_params(params),
                    headers=_clean_headers(headers),
                )
                response = self._client.send(req, stream=stream)
            except httpx.HTTPError as exc:
                last_exc = exc
                if attempt < self._max_retries and _retry_exc(method, exc, idempotent):
                    time.sleep(_backoff_seconds(attempt))
                    continue
                err = ForgebenchConnectionError(f"failed to reach control plane at {url}: {exc}", cause=exc)
                err.idempotency_key = key
                raise err from exc

            if _retry_status(method, response.status_code, idempotent) and attempt < self._max_retries:
                delay = _retry_after_seconds(response, attempt)
                response.close()
                time.sleep(delay)
                continue
            if key is not None and not response.is_success:
                # A keyed call's error is raised here, carrying its key; an in-flight 409 is waited out.
                response.read()
                api_err = _api_error(response)
                response.close()
                if response.status_code == 409 and _retry_conflict(api_err.code) and attempt < self._max_retries:
                    time.sleep(_retry_after_seconds(response, attempt))
                    continue
                api_err.idempotency_key = key
                raise api_err
            return response
        # Unreachable, but keeps type-checkers happy.
        raise ForgebenchConnectionError(  # pragma: no cover
            f"failed to reach control plane at {url}", cause=last_exc
        )

    def close(self) -> None:
        if self._owns_client:
            self._client.close()

    def __enter__(self) -> "SyncTransport":
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()


class AsyncTransport:
    def __init__(
        self,
        *,
        api_key: Optional[str],
        base_url: str,
        timeout: float,
        max_retries: int,
        default_headers: Optional[Mapping[str, str]],
        http_client: Optional[httpx.AsyncClient] = None,
        control_url: Optional[str] = None,
    ) -> None:
        self._base_url = _normalize_base_url(base_url)
        self._addresses = Addresses(base_url, control_url)
        self._api_key = api_key
        self._max_retries = max(0, int(max_retries))
        self._owns_client = http_client is None
        self._client = http_client or httpx.AsyncClient(
            verify=ssl_context(),
            timeout=timeout,
            headers=_build_headers(api_key, default_headers),
        )
        if http_client is not None:
            for k, v in _build_headers(api_key, default_headers).items():
                self._client.headers.setdefault(k, v)
            _strip_client_idempotency_key(self._client.headers)

    @property
    def base_url(self) -> str:
        return self._base_url

    async def request(
        self,
        method: str,
        path: str,
        *,
        json_body: Optional[Any] = None,
        params: Optional[Mapping[str, Any]] = None,
        headers: Optional[Mapping[str, str]] = None,
        idempotent: bool = False,
    ) -> Any:
        response = await self._send(
            method, path, json_body=json_body, params=params, headers=headers, stream=False,
            idempotent=idempotent,
        )
        if self._addresses.read_from_control(method, path, response):
            response = await self._held_by_control(method, path, params, headers, response)
        try:
            raise_for_response(response)
            if response.status_code == 204 or not response.content:
                return None
            return response.json()
        finally:
            await response.aclose()

    async def _held_by_control(
        self,
        method: str,
        path: str,
        params: Optional[Mapping[str, Any]],
        headers: Optional[Mapping[str, str]],
        plane_answer: httpx.Response,
    ) -> httpx.Response:
        """See :meth:`SyncTransport._held_by_control`."""
        try:
            response = await self._send(
                method, path, json_body=None, params=params, headers=headers, stream=False, from_control=True
            )
        except ForgebenchError:
            return plane_answer
        return response if response.is_success else plane_answer

    async def request_raw(
        self,
        method: str,
        path: str,
        *,
        json_body: Optional[Any] = None,
        data: Optional[Mapping[str, Any]] = None,
        files: Optional[Any] = None,
        params: Optional[Mapping[str, Any]] = None,
        headers: Optional[Mapping[str, str]] = None,
    ) -> httpx.Response:
        """Async twin of :meth:`SyncTransport.request_raw`."""
        response = await self._send(
            method,
            path,
            json_body=json_body,
            params=params,
            headers=headers,
            stream=False,
            data=data,
            files=files,
        )
        try:
            raise_for_response(response)
            await response.aread()
            return response
        finally:
            await response.aclose()

    async def stream_sse(
        self,
        method: str,
        path: str,
        *,
        json_body: Optional[Any] = None,
        params: Optional[Mapping[str, Any]] = None,
        headers: Optional[Mapping[str, str]] = None,
        max_stream_seconds: float = DEFAULT_STREAM_TIMEOUT,
        require_terminal: bool = False,
        on_response: Optional[Callable[[httpx.Response], None]] = None,
    ):
        response = await self._send(
            method, path, json_body=json_body, params=params, headers=headers, stream=True
        )
        try:
            if not response.is_success:
                await response.aread()
                raise_for_response(response)
            if on_response is not None:
                on_response(response)
            reader = _SseReader(require_terminal)
            deadline = time.monotonic() + max_stream_seconds
            line_iter = response.aiter_lines()
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise ForgebenchConnectionError(
                        f"stream exceeded overall timeout of {max_stream_seconds}s "
                        "(connection stayed open but stopped making progress)"
                    )
                try:
                    line = await asyncio.wait_for(line_iter.__anext__(), timeout=remaining)
                except StopAsyncIteration:
                    break
                except asyncio.TimeoutError as exc:
                    raise ForgebenchConnectionError(
                        f"stream exceeded overall timeout of {max_stream_seconds}s "
                        "(connection stayed open but stopped making progress)"
                    ) from exc
                for data in reader.feed(line):
                    yield data
            reader.finish()
        finally:
            await response.aclose()

    async def _send(
        self,
        method: str,
        path: str,
        *,
        json_body: Optional[Any],
        params: Optional[Mapping[str, Any]],
        stream: bool,
        headers: Optional[Mapping[str, str]] = None,
        data: Optional[Mapping[str, Any]] = None,
        files: Optional[Any] = None,
        idempotent: bool = False,
        from_control: bool = False,
    ) -> httpx.Response:
        url = await self._addresses.aresolve(self._client, path, from_control=from_control)
        key: Optional[str] = None
        if _mints_idempotency_key(method, path):
            # One key per logical call, sent on each of its retries.
            headers, key = _with_idempotency_key(headers)
            idempotent = True
        last_exc: Optional[BaseException] = None
        for attempt in range(self._max_retries + 1):
            try:
                req = self._client.build_request(
                    method,
                    url,
                    json=json_body,
                    data=data,
                    files=files,
                    params=_clean_params(params),
                    headers=_clean_headers(headers),
                )
                response = await self._client.send(req, stream=stream)
            except httpx.HTTPError as exc:
                last_exc = exc
                if attempt < self._max_retries and _retry_exc(method, exc, idempotent):
                    await asyncio.sleep(_backoff_seconds(attempt))
                    continue
                err = ForgebenchConnectionError(f"failed to reach control plane at {url}: {exc}", cause=exc)
                err.idempotency_key = key
                raise err from exc

            if _retry_status(method, response.status_code, idempotent) and attempt < self._max_retries:
                delay = _retry_after_seconds(response, attempt)
                await response.aclose()
                await asyncio.sleep(delay)
                continue
            if key is not None and not response.is_success:
                # A keyed call's error is raised here, carrying its key; an in-flight 409 is waited out.
                await response.aread()
                api_err = _api_error(response)
                await response.aclose()
                if response.status_code == 409 and _retry_conflict(api_err.code) and attempt < self._max_retries:
                    await asyncio.sleep(_retry_after_seconds(response, attempt))
                    continue
                api_err.idempotency_key = key
                raise api_err
            return response
        raise ForgebenchConnectionError(  # pragma: no cover
            f"failed to reach control plane at {url}", cause=last_exc
        )

    async def aclose(self) -> None:
        if self._owns_client:
            await self._client.aclose()

    async def __aenter__(self) -> "AsyncTransport":
        return self

    async def __aexit__(self, *exc: Any) -> None:
        await self.aclose()


def _clean_params(params: Optional[Mapping[str, Any]]) -> Optional[Dict[str, Any]]:
    if not params:
        return None
    return {k: v for k, v in params.items() if v is not None}


def _clean_headers(headers: Optional[Mapping[str, str]]) -> Optional[Dict[str, str]]:
    """Per-request headers with unset values dropped, so a caller can pass
    ``{"X-Parent-Call": parent}`` unconditionally and an absent parent simply
    sends no header (the server treats a missing header as "this call is a
    root"). Merged by httpx over the client-level defaults (auth, user-agent)."""
    if not headers:
        return None
    return {k: v for k, v in headers.items() if v is not None}


# ---------------------------------------------------------------------------
# Server-Sent Events parsing.
#
# The chat chokepoint passes the gateway's SSE stream through unchanged: each
# event is a ``data: <json>`` line, terminated by ``data: [DONE]``. We parse
# only the ``data:`` field (OpenAI/LiteLLM stream format).
# ---------------------------------------------------------------------------
class _SseReader:
    """Line-by-line SSE reader. Yields each ``data:`` JSON object; raises
    :class:`StreamError` on an ``event: error`` frame. With ``require_terminal``
    (agent runs) :meth:`finish` raises if the stream ended without
    ``agent.run.completed`` or ``[DONE]``."""

    def __init__(self, require_terminal: bool = False) -> None:
        self._event: Optional[str] = None
        self._require_terminal = require_terminal
        self._terminal = False

    def feed(self, raw: Optional[str]):
        line = raw.rstrip("\r\n") if raw is not None else ""
        if not line:
            self._event = None
            return
        if line.startswith(":"):
            return
        if line.startswith("event:"):
            self._event = line[len("event:"):].strip()
            return
        if not line.startswith("data:"):
            return
        payload = line[len("data:"):].strip()
        if payload == "[DONE]":
            self._terminal = True
            return
        if not payload:
            return
        try:
            obj = json.loads(payload)
        except json.JSONDecodeError:
            if self._event == "error":
                raise StreamError("stream error: " + payload[:200])
            return
        if self._event == "error":
            err = obj.get("error") if isinstance(obj, dict) else None
            err = err if isinstance(err, dict) else {}
            raise StreamError(
                str(err.get("message") or "stream error"), code=err.get("code")
            )
        if isinstance(obj, dict):
            if obj.get("type") == "agent.run.completed":
                self._terminal = True
            yield obj

    def finish(self) -> None:
        if self._require_terminal and not self._terminal:
            raise StreamError(
                "stream ended without agent.run.completed or [DONE] (truncated)",
                code="stream_truncated",
            )


def _parse_sse_data_line(raw: str):
    """Stateless single-line parse (no ``event:`` tracking); kept for callers
    that replay a transport loop line by line."""
    return _SseReader().feed(raw)
