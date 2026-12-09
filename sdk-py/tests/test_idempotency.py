"""Idempotency-Key on chat calls (packages/sdk-contract/retry.json ``idempotency_key``)."""

from __future__ import annotations

import re

import httpx
import pytest
import respx

from forgebench import AsyncForgebench, ConflictError, Forgebench, ForgebenchConnectionError

BASE = "http://testserver"
KEY = "sk_test_abc123"
CHAT = f"{BASE}/v1/chat/completions"
MSG = [{"role": "user", "content": "x"}]
OK = {"id": "1", "created": 1, "model": "m", "choices": [], "usage": {}}
UUID4 = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
SSE = 'data: {"id":"c1","object":"chat.completion.chunk","created":1,"model":"m","choices":[]}\n\ndata: [DONE]\n\n'


def _keys(route):
    return [c.request.headers.get("idempotency-key") for c in route.calls]


@pytest.fixture(autouse=True)
def _no_sleep(monkeypatch):
    monkeypatch.setattr("time.sleep", lambda _s: None)

    async def _asleep(_s):
        return None

    monkeypatch.setattr("asyncio.sleep", _asleep)


@respx.mock
def test_chat_retried_on_5xx_and_dropped_connection_with_the_same_key():
    route = respx.post(CHAT).mock(
        side_effect=[httpx.Response(502), httpx.ReadError("reset"), httpx.Response(200, json=OK)]
    )
    with Forgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        client.chat.completions.create(messages=MSG)
    keys = _keys(route)
    assert len(keys) == 3 and UUID4.match(keys[0]) and len(set(keys)) == 1


@respx.mock
def test_each_logical_call_gets_a_new_key():
    route = respx.post(CHAT).mock(return_value=httpx.Response(200, json=OK))
    with Forgebench(api_key=KEY, base_url=BASE) as client:
        client.chat.completions.create(messages=MSG)
        client.chat.completions.create(messages=MSG)
    a, b = _keys(route)
    assert a != b


@respx.mock
def test_a_caller_supplied_key_is_kept_on_every_retry():
    route = respx.post(CHAT).mock(side_effect=[httpx.Response(503), httpx.Response(200, json=OK)])
    with Forgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        client.chat.completions.create(messages=MSG, extra_headers={"idempotency-key": "mine-1"})
    assert _keys(route) == ["mine-1", "mine-1"]
    assert all(len(c.request.headers.get_list("idempotency-key")) == 1 for c in route.calls)


def _conflict(code, retry_after="0"):
    return httpx.Response(409, json={"detail": {"code": code, "message": code}}, headers={"retry-after": retry_after})


@respx.mock
def test_an_in_flight_409_is_retried_with_the_same_key_after_retry_after(monkeypatch):
    sleeps = []
    monkeypatch.setattr("time.sleep", sleeps.append)
    route = respx.post(CHAT).mock(
        side_effect=[_conflict("idempotency_key_in_flight", "1"), httpx.Response(200, json=OK)]
    )
    with Forgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        client.chat.completions.create(messages=MSG)
    keys = _keys(route)
    assert len(keys) == 2 and keys[0] == keys[1]
    assert sleeps == [1.0]


@respx.mock
@pytest.mark.parametrize("code", ["idempotency_key_completed", "idempotency_key_reused"])
def test_a_completed_or_reused_409_is_never_retried_and_carries_the_key(code):
    route = respx.post(CHAT).mock(side_effect=[_conflict(code), httpx.Response(200, json=OK)])
    with Forgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        with pytest.raises(ConflictError) as exc:
            client.chat.completions.create(messages=MSG)
    assert exc.value.code == code
    assert route.call_count == 1
    assert exc.value.idempotency_key == _keys(route)[0]


@respx.mock
def test_an_in_flight_409_past_max_retries_surfaces_with_the_key():
    route = respx.post(CHAT).mock(return_value=_conflict("idempotency_key_in_flight"))
    with Forgebench(api_key=KEY, base_url=BASE, max_retries=1) as client:
        with pytest.raises(ConflictError) as exc:
            client.chat.completions.create(messages=MSG, extra_headers={"Idempotency-Key": "mine-2"})
    assert exc.value.code == "idempotency_key_in_flight" and exc.value.idempotency_key == "mine-2"
    assert _keys(route) == ["mine-2", "mine-2"]


@respx.mock
def test_a_timeout_on_a_keyed_call_carries_the_key():
    route = respx.post(CHAT).mock(side_effect=httpx.ReadTimeout("slow"))
    with Forgebench(api_key=KEY, base_url=BASE, max_retries=1) as client:
        with pytest.raises(ForgebenchConnectionError) as exc:
            client.chat.completions.create(messages=MSG)
    keys = _keys(route)
    assert len(keys) == 2 and exc.value.idempotency_key == keys[0]


@respx.mock
def test_a_stream_409_reused_carries_the_key():
    route = respx.post(CHAT).mock(return_value=_conflict("idempotency_key_reused"))
    with Forgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        with pytest.raises(ConflictError) as exc:
            list(client.chat.completions.create(messages=MSG, stream=True))
    assert route.call_count == 1 and exc.value.idempotency_key == _keys(route)[0]


@respx.mock
def test_a_client_wide_default_key_is_never_shared(caplog, monkeypatch):
    monkeypatch.setattr("forgebench._transport._warned_default_key", False)
    route = respx.post(CHAT).mock(return_value=httpx.Response(200, json=OK))
    with caplog.at_level("WARNING", logger="forgebench"):
        with Forgebench(api_key=KEY, base_url=BASE, default_headers={"idempotency-key": "shared"}) as client:
            client.chat.completions.create(messages=MSG)
            client.chat.completions.create(messages=MSG)
            client.chat.completions.create(messages=MSG, extra_headers={"Idempotency-Key": "per-call"})
    a, b, c = _keys(route)
    assert UUID4.match(a) and UUID4.match(b) and a != b and c == "per-call"
    assert sum("Idempotency-Key" in r.getMessage() for r in caplog.records) == 1


@respx.mock
async def test_async_client_wide_default_key_is_never_shared():
    route = respx.post(CHAT).mock(return_value=httpx.Response(200, json=OK))
    async with AsyncForgebench(api_key=KEY, base_url=BASE, default_headers={"Idempotency-Key": "shared"}) as client:
        await client.chat.completions.create(messages=MSG)
        await client.chat.completions.create(messages=MSG)
    a, b = _keys(route)
    assert UUID4.match(a) and UUID4.match(b) and a != b


@respx.mock
def test_a_stream_keeps_its_key_across_retries_before_it_opens():
    route = respx.post(CHAT).mock(
        side_effect=[
            httpx.Response(500),
            httpx.Response(200, text=SSE, headers={"content-type": "text/event-stream"}),
        ]
    )
    with Forgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        list(client.chat.completions.create(messages=MSG, stream=True))
    keys = _keys(route)
    assert len(keys) == 2 and UUID4.match(keys[0]) and keys[0] == keys[1]


@respx.mock
def test_other_requests_carry_no_key():
    route = respx.get(f"{BASE}/v1/agents").mock(return_value=httpx.Response(200, json=[]))
    with Forgebench(api_key=KEY, base_url=BASE) as client:
        client.agents.list()
    assert _keys(route) == [None]


@respx.mock
async def test_async_chat_retried_with_one_key_and_a_new_key_per_call():
    route = respx.post(CHAT).mock(
        side_effect=[httpx.Response(504), httpx.Response(200, json=OK), httpx.Response(200, json=OK)]
    )
    async with AsyncForgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        await client.chat.completions.create(messages=MSG)
        await client.chat.completions.create(messages=MSG)
    k1, k1_retry, k2 = _keys(route)
    assert UUID4.match(k1) and k1 == k1_retry and k2 != k1


@respx.mock
async def test_async_in_flight_409_is_retried_then_served():
    route = respx.post(CHAT).mock(
        side_effect=[_conflict("idempotency_key_in_flight"), httpx.Response(200, json=OK)]
    )
    async with AsyncForgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        await client.chat.completions.create(messages=MSG)
    k1, k2 = _keys(route)
    assert k1 == k2


@respx.mock
async def test_async_reused_409_is_never_retried_and_caller_key_kept():
    route = respx.post(CHAT).mock(
        return_value=httpx.Response(409, json={"detail": {"code": "idempotency_key_reused", "message": "x"}})
    )
    async with AsyncForgebench(api_key=KEY, base_url=BASE, max_retries=2) as client:
        with pytest.raises(ConflictError):
            await client.chat.completions.create(messages=MSG, extra_headers={"Idempotency-Key": "k"})
    assert _keys(route) == ["k"]
