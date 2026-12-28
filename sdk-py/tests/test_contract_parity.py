"""Shared HTTP error and SSE wire contracts for the Python SDK."""

import json
from contextlib import nullcontext
from pathlib import Path

import httpx
import pytest

from forgebench import AsyncForgebench, Forgebench, _exceptions, _transport

CONTRACTS = Path(__file__).parents[2] / "sdk-contract"
ERRORS = json.loads((CONTRACTS / "errors.json").read_text())
STREAMS = json.loads((CONTRACTS / "streaming.json").read_text())


@pytest.mark.parametrize("case", ERRORS["status_cases"], ids=lambda case: str(case["status"]))
def test_error_status(case):
    status = case["status"]
    expected = getattr(_exceptions, case["types"][0])
    with pytest.raises(expected) as caught:
        _exceptions.raise_for_response(httpx.Response(status))
    assert type(caught.value) is expected
    assert caught.value.status_code == status
    assert _transport._retry_status("GET", status) is case["read_retry"]
    assert _transport._retry_status("POST", status) is case["write_retry"]
    assert _transport._retry_status("POST", status, idempotent=True) is case["read_retry"]


@pytest.mark.parametrize("case", ERRORS["body_cases"], ids=lambda case: case["id"])
def test_error_body(case):
    body = case["body"]
    wire = {"content": body} if isinstance(body, str) else {"json": body}
    response = httpx.Response(403, headers={"X-Request-ID": "test-request"}, **wire)
    with pytest.raises(_exceptions.PermissionDeniedError) as caught:
        _exceptions.raise_for_response(response)
    assert caught.value.code == case["code"]
    assert caught.value.message == case["message"]
    assert caught.value.body == body
    assert caught.value.request_id == "test-request"


@pytest.mark.parametrize("case", ERRORS["retry_after_cases"], ids=lambda case: repr(case["header"]))
def test_retry_after(case):
    headers = {} if case["header"] is None else {"Retry-After": case["header"]}
    delay = _transport._retry_after_seconds(httpx.Response(429, headers=headers), 1)
    if case["seconds"] is None:
        assert 0.5 <= delay <= 1
    else:
        assert delay == case["seconds"]


class Chunks(httpx.SyncByteStream, httpx.AsyncByteStream):
    def __init__(self, chunks):
        self.chunks = [chunk.encode("utf-8") for chunk in chunks]

    def __iter__(self):
        return iter(self.chunks)

    async def __aiter__(self):
        for chunk in self.chunks:
            yield chunk


@pytest.mark.asyncio
@pytest.mark.parametrize("async_client", [False, True], ids=["sync", "async"])
@pytest.mark.parametrize("case", STREAMS["cases"], ids=lambda case: case["id"])
async def test_stream_framing(case, async_client):
    def response(_request):
        return httpx.Response(200, stream=Chunks(case["chunks"]), headers={"Content-Type": "text/event-stream"})

    transport = httpx.MockTransport(response)
    kwargs = {"api_key": "test-key", "base_url": "https://example.test", "max_retries": 0}
    stream_kwargs = {"require_terminal": case["require_terminal"]}
    events = []
    with pytest.raises(_exceptions.StreamError) if "error" in case else nullcontext() as caught:
        if async_client:
            async with httpx.AsyncClient(transport=transport) as http, AsyncForgebench(http_client=http, **kwargs) as sdk:
                async for event in sdk._transport.stream_sse("GET", "/stream", **stream_kwargs):
                    events.append(event)
        else:
            with httpx.Client(transport=transport) as http, Forgebench(http_client=http, **kwargs) as sdk:
                for event in sdk._transport.stream_sse("GET", "/stream", **stream_kwargs):
                    events.append(event)
    assert events == case.get("line_reader_events", case["events"])
    if caught is not None:
        assert caught.value.code == case["error"]
        if "message" in case:
            assert caught.value.message == case["message"]
