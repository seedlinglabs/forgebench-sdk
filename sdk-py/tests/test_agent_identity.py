"""Signing a chat in a backend, and checking the end user in a tool server. Statements of the deployment are made here
with ``cryptography`` alone, not with the SDK's own code."""

from __future__ import annotations

import base64
import hashlib
import importlib.util
import inspect
import json
import types
import uuid
from pathlib import Path

import httpx
import pytest
import respx
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature

from forgebench import SUBJECT_META_KEY, ChatSigner, SubjectCheck, SubjectRefused, fetch_subject_keys

ISSUER, SERVER = "https://agents.example.test", "https://orders.example.test/mcp"
WORKSPACE, OTHER_WORKSPACE = str(uuid.uuid4()), str(uuid.uuid4())
AGENT, TOOL, NOW = str(uuid.uuid4()), "list_orders", 1_800_000_000
FACTS = {"customer": "marker-4711"}


def b64(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def raw_signature(key, signed: str) -> bytes:
    r, s = decode_dss_signature(key.sign(signed.encode(), ec.ECDSA(hashes.SHA256())))
    return r.to_bytes(32, "big") + s.to_bytes(32, "big")


def jwks(*keys, **over) -> dict:
    entries = []
    for number, key in enumerate(keys):
        point = key.public_key().public_numbers()
        entries.append({"kty": "EC", "crv": "P-256", "kid": f"k{number}", "x": b64(point.x.to_bytes(32, "big")),
                        "y": b64(point.y.to_bytes(32, "big")), **over})
    return {"keys": entries}


CONTRACT = json.loads(
    (Path(__file__).parents[2] / "sdk-contract" / "agent-identity.json").read_text(encoding="utf-8"))
KEY, OTHER_KEY = (ec.generate_private_key(ec.SECP256R1()) for _ in range(2))


def statement(*, key=KEY, header=None, **over) -> str:
    """As the deployment signs it. A value of None takes the claim out."""
    claims = {
        "iss": ISSUER, "aud": SERVER, "workspace": WORKSPACE, "environment": "prod", "agent": AGENT, "session": "ref",
        "tool": TOOL, "jti": uuid.uuid4().hex, "iat": NOW, "exp": NOW + 60, "subject": FACTS, "level": "verified", **over}
    claims = {name: value for name, value in claims.items() if value is not None}
    head = {"alg": "ES256", "typ": "forgebench-subject+jws", "kid": "k0"} if header is None else header
    signed = ".".join(b64(json.dumps(part).encode()) for part in (head, claims))
    return f"{signed}.{b64(raw_signature(key, signed))}"


def meta(text) -> dict:
    return {SUBJECT_META_KEY: text, "progressToken": 1}


def checker(**over) -> SubjectCheck:
    return SubjectCheck(**{"issuer": ISSUER, "audience": SERVER, "workspace": WORKSPACE, "accept": "verified",
                           "keys": jwks(KEY), "clock": lambda: NOW + 5, **over})


def refused(check: SubjectCheck, what, tool: str = TOOL) -> str:
    with pytest.raises(SubjectRefused) as found:
        check.check(what, tool=tool)
    assert "marker" not in str(found.value) and found.value.__cause__ is None
    return found.value.reason


# --- the tool server --------------------------------------------------------------------------------------------------


def test_a_good_statement_says_whose_data_may_be_read():
    who = checker(environment="prod", agent=AGENT).check(meta(statement()), tool=TOOL)
    assert (who.subject, who.level, who.session, who.environment, who.agent) == (FACTS, "verified", "ref", "prod", AGENT)
    assert "marker" not in repr(who)


@pytest.mark.parametrize("over, reason", [
    ({"aud": "https://weather.example.test/mcp"}, "audience"), ({"aud": None}, "audience"), ({"aud": [SERVER]}, "audience"),
    ({"iss": "https://other.example.test"}, "issuer"), ({"iss": None}, "issuer"),
    ({"tool": "delete_order"}, "tool"), ({"tool": None}, "tool"),
    ({"workspace": OTHER_WORKSPACE}, "workspace"), ({"workspace": None}, "workspace"),
    ({"environment": "dev"}, "environment"), ({"agent": str(uuid.uuid4())}, "agent"),
    ({"level": "claimed"}, "level"), ({"level": "sure"}, "form"), ({"level": None}, "form"),
    ({"jti": None}, "form"), ({"jti": 7}, "form"), ({"subject": None}, "form"), ({"subject": "4711"}, "form"),
    ({"exp": NOW + 61}, "form"), ({"exp": NOW + 3600}, "form"), ({"exp": None}, "form"), ({"iat": True}, "form"),
    ({"iat": NOW - 60, "exp": NOW}, "expired"), ({"iat": NOW + 40, "exp": NOW + 90}, "not_yet"),
])
def test_a_statement_for_something_else_is_refused(over, reason):
    """Another workspace too, at the same server: issuer and key are the same for all of a deployment."""
    assert refused(checker(environment="prod", agent=AGENT), meta(statement(**over))) == reason


@pytest.mark.parametrize("seconds, good", [(0, True), (59, True), (59.9, True), (60, False), (61, False)])
def test_it_is_good_for_60_seconds_and_not_one_more(seconds, good):
    check = checker(clock=lambda: NOW + seconds)
    if good:
        check.check(meta(statement()), tool=TOOL)
    else:
        assert refused(check, meta(statement())) == "expired"


def test_each_statement_is_good_once():
    check, first = checker(), statement()
    check.check(meta(first), tool=TOOL)
    assert refused(check, meta(first)) == "used"
    check.check(meta(statement()), tool=TOOL)


def test_a_refused_statement_is_not_used_up():
    check, good = checker(), statement()
    assert refused(check, meta(good), tool="delete_order") == "tool"
    check.check(meta(good), tool=TOOL)


def test_what_was_seen_is_forgotten_only_when_it_is_too_old():
    now = [NOW]
    check, first = checker(clock=lambda: now[0]), statement()
    check.check(meta(first), tool=TOOL)
    now[0] = NOW + 59
    check.check(meta(statement()), tool=TOOL)
    assert refused(check, meta(first)) == "used"
    now[0] = NOW + 60
    assert refused(check, meta(first)) == "expired"


def test_a_shared_memory_is_asked_as_well():
    seen: dict = {}

    def first_use(jti: str, until: int) -> bool:
        new = jti not in seen
        seen[jti] = until
        return new

    one, two, text = checker(first_use=first_use), checker(first_use=first_use), statement()
    one.check(meta(text), tool=TOOL)
    assert refused(two, meta(text)) == "used" and list(seen.values()) == [NOW + 60]


def test_only_a_plain_true_counts_as_new():
    for answer in (None, False, "OK", 1):
        assert refused(checker(first_use=lambda *_, said=answer: said), meta(statement())) == "used"

    async def first_use(jti: str, until: int) -> bool:
        return True

    with pytest.raises(TypeError, match="async"):
        checker(first_use=first_use).check(meta(statement()), tool=TOOL)


def test_the_meta_of_the_mcp_sdk_is_read():
    """A pydantic model that keeps the field among its extra ones, as mcp 1.30 gives it."""
    def model(**extra):
        return types.SimpleNamespace(progressToken=1, model_extra=extra)

    assert checker().check(model(**{SUBJECT_META_KEY: statement()}), tool=TOOL).subject == FACTS
    assert refused(checker(), model()) == "missing"
    assert refused(checker(), types.SimpleNamespace(model_extra=None)) == "missing"


@pytest.mark.parametrize("what", [None, {}, [], "text", {"ai.forgebench/other": "x"}, {SUBJECT_META_KEY: None}])
def test_a_call_without_a_statement_is_refused(what):
    assert refused(checker(), what) == "missing"


@pytest.mark.parametrize("change", [
    lambda t: t + "=", lambda t: t.rsplit(".", 1)[0], lambda t: t.rsplit(".", 1)[0] + ".", lambda t: t + ".x",
    lambda t: 7, lambda t: "", lambda t: "a" * 30_000, lambda t: t.replace(".", ". ", 1),
])
def test_another_form_is_refused(change):
    assert refused(checker(), meta(change(statement()))) == "form"


GOOD_HEADER = {"alg": "ES256", "typ": "forgebench-subject+jws", "kid": "k0"}


@pytest.mark.parametrize("header", [
    {**GOOD_HEADER, "alg": "none"}, {**GOOD_HEADER, "alg": "HS256"}, {**GOOD_HEADER, "typ": "forgebench-open+jws"},
    {**GOOD_HEADER, "typ": "JWT"}, {**GOOD_HEADER, "jwk": jwks(OTHER_KEY)["keys"][0]},
    {**GOOD_HEADER, "jku": "https://x.example.test"}, {"alg": "ES256", "kid": "k0"}, {**GOOD_HEADER, "kid": 0},
])
def test_another_header_is_refused(header):
    assert refused(checker(), meta(statement(header=header))) == "header"


def test_another_key_is_refused():
    assert refused(checker(), meta(statement(key=OTHER_KEY))) == "signature"
    assert refused(checker(), meta(statement(header={**GOOD_HEADER, "kid": "k1"}))) == "unknown_key"
    head, body, signature = statement().split(".")
    forged = b64(json.dumps({**json.loads(base64.urlsafe_b64decode(body + "==")), "subject": {"customer": "1"}}).encode())
    assert refused(checker(), meta(f"{head}.{forged}.{signature}")) == "signature"
    assert refused(checker(), meta(f"{head}.{body}.{b64(bytes(64))}")) == "signature"


def test_a_claimed_end_user_passes_only_where_the_developer_said_so():
    assert checker(accept="claimed").check(meta(statement(level="claimed")), tool=TOOL).level == "claimed"
    assert checker(accept="claimed").check(meta(statement()), tool=TOOL).level == "verified"
    for missing in ("accept", "workspace"):  # neither has a default
        assert inspect.signature(SubjectCheck).parameters[missing].default is inspect.Parameter.empty
        with pytest.raises(ValueError):
            checker(**{missing: None})


def test_a_last_slash_does_not_matter_and_nothing_else_of_an_address_is_loose():
    checker(issuer=ISSUER + "/", audience=SERVER + "/").check(meta(statement()), tool=TOOL)
    checker(workspace=WORKSPACE.upper()).check(meta(statement()), tool=TOOL)
    assert refused(checker(), meta(statement(aud=SERVER + "//"))) == "audience"
    assert refused(checker(), meta(statement(aud=SERVER + "/other"))) == "audience"


def test_keys_that_are_fetched_are_fetched_again_for_a_new_one_but_not_for_every_call():
    now, listed, asked = [NOW], [jwks(OTHER_KEY)], []

    def keys():
        asked.append(now[0])
        return listed[0]

    check = checker(keys=keys, clock=lambda: now[0])
    unknown = {**GOOD_HEADER, "kid": "k1"}
    assert refused(check, meta(statement(header=unknown))) == "unknown_key"
    listed[0] = jwks(OTHER_KEY, KEY)
    assert refused(check, meta(statement(header=unknown))) == "unknown_key" and asked == [NOW]
    now[0] = NOW + 60
    check.check(meta(statement(header=unknown, iat=NOW + 60, exp=NOW + 120)), tool=TOOL)
    assert asked == [NOW, NOW + 60]


@pytest.mark.parametrize("keys", [
    {}, {"keys": []}, {"keys": [{"kty": "oct", "k": "eA", "kid": "k0"}]}, jwks(KEY, crv="P-384"), jwks(KEY, x="AA"),
    jwks(KEY, y=b64(bytes(32))),
])
def test_pinned_keys_without_a_usable_one_are_an_error_at_the_start(keys):
    with pytest.raises(ValueError):
        checker(keys=keys)


@respx.mock
def test_the_keys_of_a_deployment():
    route = respx.get(f"{ISSUER}/v1/agent-runtime/subject-keys").mock(return_value=httpx.Response(200, json=jwks(KEY)))
    checker(keys=fetch_subject_keys(ISSUER + "/")).check(meta(statement()), tool=TOOL)
    route.mock(return_value=httpx.Response(503))
    with pytest.raises(httpx.HTTPStatusError):
        fetch_subject_keys(ISSUER)


# --- the sample tool server -------------------------------------------------------------------------------------------


def _sample():
    spec = importlib.util.spec_from_file_location(
        "agent_tool_server", Path(__file__).parent.parent / "examples" / "agent_tool_server.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.mark.parametrize("over, seconds", [
    ({"aud": "https://weather.example.test/mcp"}, 5), ({"tool": "delete_order"}, 5), ({}, 61),
    ({"workspace": OTHER_WORKSPACE}, 5),
])
def test_the_sample_refuses_what_is_not_for_it(over, seconds):
    sample, check = _sample(), checker(clock=lambda: NOW + seconds)
    call = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
            "params": {"name": TOOL, "arguments": {"customer": "4712"}, "_meta": meta(statement(**over))}}
    result = sample.answer(call, check)["result"]
    assert result["isError"] is True and "B-2001" not in json.dumps(result)


def test_the_sample_answers_for_the_signed_customer_only():
    call = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {
        "name": TOOL, "arguments": {"customer": "4712"}, "_meta": meta(statement(subject={"customer": "4711"}))}}
    sample, check = _sample(), checker()
    assert json.loads(sample.answer(call, check)["result"]["content"][0]["text"]) == ["A-1001", "A-1002"]
    assert sample.answer(call, check)["result"]["isError"] is True  # the same one again


# --- the backend ------------------------------------------------------------------------------------------------------


def _pem(key) -> str:
    return key.private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()).decode()


def signer(**over) -> ChatSigner:
    return ChatSigner(**{"private_key": _pem(KEY), "address": ISSUER + "/", "workspace": WORKSPACE,
                         "environment": "prod", "agent": AGENT, **over})


OPENING = {"end_user": "user-1", "subject": FACTS, "level": "verified", "now": NOW + 0.9}


def test_an_opening_is_what_the_deployment_expects():
    text = signer().open(**OPENING)
    head, body, signature = (base64.urlsafe_b64decode(part + "=" * (-len(part) % 4)) for part in text.split("."))
    der = KEY.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    KEY.public_key().verify(
        encode_dss_signature(int.from_bytes(signature[:32], "big"), int.from_bytes(signature[32:], "big")),
        text.rsplit(".", 1)[0].encode(), ec.ECDSA(hashes.SHA256()))
    assert json.loads(head) == {
        "alg": "ES256", "typ": "forgebench-open+jws", "kid": "sha256:" + hashlib.sha256(der).hexdigest()}
    claims = json.loads(body)
    assert (sorted(claims), sorted(json.loads(head))) == (CONTRACT["opening"]["claims"], CONTRACT["header"])
    assert 16 <= len(claims.pop("jti")) <= 64
    assert claims == {
        "aud": ISSUER, "workspace": WORKSPACE, "environment": "prod", "agent": AGENT, "iat": NOW, "exp": NOW + 60,
        "end_user": "user-1", "subject": FACTS, "level": "verified", "channel": "chat"}


def test_each_opening_has_its_own_id():
    assert signer().open(**OPENING).split(".")[1] != signer().open(**OPENING).split(".")[1]


def test_the_developer_must_say_verified_or_claimed():
    assert inspect.signature(ChatSigner.open).parameters["level"].default is inspect.Parameter.empty
    with pytest.raises(TypeError):
        signer().open(end_user="user-1", subject=FACTS)
    for level in (None, "", "Verified", True):
        with pytest.raises(ValueError):
            signer().open(**{**OPENING, "level": level})


@pytest.mark.parametrize("over", [
    {"end_user": ""}, {"end_user": "x" * 257}, {"end_user": None}, {"subject": ["4711"]}, {"subject": {"a": "x" * 4096}},
    {"subject": {"a": float("nan")}}, {"channel": "mail"},
    {"subject": {"customer": 2**53}}, {"subject": {"a": [{"b": -(2**53)}]}}, {"subject": {"a": 1e300}},
])
def test_an_opening_that_the_deployment_would_refuse_is_not_signed(over):
    with pytest.raises(ValueError):
        signer().open(**{**OPENING, **over})


def test_smaller_numbers_and_large_ones_as_text_are_signed():
    signer().open(**{**OPENING, "subject": {"a": 2**53 - 1, "b": 0.5, "c": True, "d": None, "e": str(2**60)}})


@pytest.mark.parametrize("key", ["marker", "", _pem(ec.generate_private_key(ec.SECP384R1()))])
def test_another_key_signs_nothing_and_is_not_repeated(key):
    with pytest.raises(ValueError) as found:
        signer(private_key=key)
    assert "marker" not in str(found.value) and found.value.__cause__ is None
