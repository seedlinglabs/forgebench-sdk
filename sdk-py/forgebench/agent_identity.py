"""Who the end user of an agent's chat is: signed by your backend, checked in your tool server.

Two sides, both in your own code:

* **Your backend** signs the opening of a chat with :class:`ChatSigner`. The key pair is yours
  (``forgebench agent key new``); its public half stands in your agents file under ``backends``.
* **Your tool server** checks with :class:`SubjectCheck` what your deployment sends along with a tool call, and gets
  back whose data the call may read. The model never sees it and cannot make it up.

Needs the ``agents`` extra: ``pip install "forgebench-sdk[agents]"``.
"""

from __future__ import annotations

import base64
import hashlib
import inspect
import json
import re
import threading
import time
import uuid
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, Callable, Dict, List, Mapping, Optional, Tuple, Union

from ._exceptions import ForgebenchError

if TYPE_CHECKING:
    from cryptography.hazmat.primitives.asymmetric import ec

#: Where the statement stands in the ``_meta`` of an MCP ``tools/call``.
SUBJECT_META_KEY = "ai.forgebench/subject"
#: Where a deployment publishes the keys that it signs with.
SUBJECT_KEYS_PATH = "/v1/agent-runtime/subject-keys"

LEVELS = ("verified", "claimed")
_OPEN = "forgebench-open+jws"
_SUBJECT = "forgebench-subject+jws"
_LIFETIME_S = 60
_CLOCK_DIFFERENCE_S = 30  # for a statement from a clock that is ahead of ours; never for one that is too old
_REFETCH_S = 60
_MAX_STATEMENT = 24_576
_MAX_SUBJECT = 4096
_MAX_NUMBER = 2**53 - 1  # above it, JavaScript reads another number

_WHY = {
    "missing": "the call carries no signed end user",
    "form": "the statement is not a signed one",
    "header": "the statement has another header than a signed end user has",
    "unknown_key": "the statement is signed with a key that is not in the list",
    "signature": "the signature does not fit the key",
    "issuer": "the statement comes from another deployment",
    "audience": "the statement is for another tool server",
    "workspace": "the statement is for another workspace",
    "environment": "the statement is for another environment",
    "agent": "the statement is for another agent",
    "tool": "the statement is for another tool",
    "expired": "the statement is older than 60 seconds",
    "not_yet": "the statement is from the future; check the clocks",
    "level": "the end user is only claimed, and this tool wants a verified one",
    "used": "the statement was used before",
}


class SubjectRefused(ForgebenchError):
    """The call must not be answered. ``reason`` says which rule it was; the text never repeats the statement."""

    def __init__(self, reason: str) -> None:
        super().__init__(_WHY[reason])
        self.reason = reason


def _crypto() -> Any:
    try:
        import cryptography.hazmat.primitives.asymmetric.ec as ec
    except ImportError as exc:
        raise ForgebenchError('this needs the cryptography package: pip install "forgebench-sdk[agents]"') from exc
    return ec


def _encode(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def _decode(text: Any) -> Optional[bytes]:
    """base64url in its one spelling, or None."""
    if not isinstance(text, str) or not re.fullmatch(r"[A-Za-z0-9_-]+", text) or len(text) % 4 == 1:
        return None
    raw = base64.urlsafe_b64decode(text + "=" * (-len(text) % 4))
    return raw if _encode(raw) == text else None


def _object(raw: bytes) -> Optional[Dict[str, Any]]:
    def once(pairs: List[Tuple[str, Any]]) -> Dict[str, Any]:
        found = dict(pairs)
        if len(found) != len(pairs):
            raise ValueError
        return found

    try:
        value = json.loads(raw.decode("utf-8"), object_pairs_hook=once)
    except (ValueError, RecursionError):
        return None
    return value if isinstance(value, dict) else None


def _without_slash(address: str) -> str:
    return address[:-1] if address.endswith("/") else address


def _address(value: str, name: str) -> str:
    if not isinstance(value, str) or not re.match(r"https?://[^/\s]", value):
        raise ValueError(f"{name} must be an address that starts with https://")
    return _without_slash(value)


def _text(value: str, name: str) -> str:
    if not isinstance(value, str) or not value:
        raise ValueError(f"{name} must be a text")
    return value


def _workspace(value: Union[str, uuid.UUID]) -> str:
    try:
        return str(uuid.UUID(str(value)))
    except ValueError:
        raise ValueError("workspace must be the id of your workspace") from None


def _numbers_are_exact(value: Any) -> bool:
    if isinstance(value, Mapping):
        return all(_numbers_are_exact(one) for one in value.values())
    if isinstance(value, (list, tuple)):
        return all(_numbers_are_exact(one) for one in value)
    whole = isinstance(value, int) or (isinstance(value, float) and value.is_integer())
    return not whole or abs(value) <= _MAX_NUMBER


def _level(value: str, name: str) -> str:
    if value not in LEVELS:
        raise ValueError(f"{name} must be 'verified' or 'claimed'")
    return value


# --- your backend -----------------------------------------------------------------------------------------------------


class ChatSigner:
    """Signs openings of chats with your backend's key.

    ``private_key``: the PEM file that ``forgebench agent key new`` wrote, as text or bytes. ``address``: your
    deployment's address for agents (``dataPlane.agents.address``). ``workspace``, ``environment`` and ``agent``: as in
    your agents file.
    """

    def __init__(
        self, private_key: Union[str, bytes], *, address: str, workspace: Union[str, uuid.UUID], environment: str,
        agent: Union[str, uuid.UUID],
    ) -> None:
        ec = _crypto()
        from cryptography.hazmat.primitives import serialization

        pem = private_key.encode() if isinstance(private_key, str) else private_key
        try:
            key = serialization.load_pem_private_key(pem, password=None)
        except Exception:  # noqa: BLE001 - several types, and none of their texts may carry the key on
            key = None
        if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
            raise ValueError("private_key must be an unencrypted P-256 private key as PEM")
        der = key.public_key().public_bytes(
            serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        self._key: "ec.EllipticCurvePrivateKey" = key
        #: The key's fingerprint, as your agents file and the deployment name it.
        self.fingerprint = "sha256:" + hashlib.sha256(der).hexdigest()
        self._names = {
            "aud": _address(address, "address"), "workspace": _workspace(workspace),
            "environment": _text(environment, "environment"), "agent": _text(str(agent), "agent"),
        }

    def open(
        self, *, end_user: str, subject: Mapping[str, Any], level: str, channel: str = "chat",
        now: Optional[float] = None,
    ) -> str:
        """The ``statement`` of ``POST /v1/agents/{agent}/sessions``. Good for one use within 60 seconds: after a lost
        answer or a 409 ``statement_used``, sign a new one.

        ``end_user``: your own reference for this person, up to 256 characters. ``subject``: the facts that tools may
        know, for example ``{"customer": "4711"}``; every tool that needs the end user gets all of them. Put in what does
        not change during a chat, and ids as text: a whole number above 2**53 - 1 is refused. ``level``: ``"verified"`` if this person has signed in with you, ``"claimed"`` if they
        only said so. Only you know, so there is no default: a caller's phone number alone is ``"claimed"``.
        """
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature

        if len(_text(end_user, "end_user")) > 256:
            raise ValueError("end_user has at most 256 characters")
        if not isinstance(subject, Mapping):
            raise ValueError("subject must be an object")
        if channel not in ("chat", "voice"):
            raise ValueError("channel must be 'chat' or 'voice'")
        facts = dict(subject)
        if len(json.dumps(facts, ensure_ascii=False, allow_nan=False).encode("utf-8")) > _MAX_SUBJECT:
            raise ValueError("subject has at most 4 KiB")
        if not _numbers_are_exact(facts):
            raise ValueError("subject holds a whole number above 2**53 - 1, which not every tool server reads exactly: "
                             "send ids as text")
        issued = int(time.time() if now is None else now)
        claims = {
            **self._names, "iat": issued, "exp": issued + _LIFETIME_S, "jti": uuid.uuid4().hex,
            "end_user": end_user, "subject": facts, "level": _level(level, "level"), "channel": channel,
        }
        header = {"alg": "ES256", "typ": _OPEN, "kid": self.fingerprint}
        signed = ".".join(_encode(json.dumps(part, separators=(",", ":")).encode()) for part in (header, claims))
        r, s = decode_dss_signature(self._key.sign(signed.encode(), _crypto().ECDSA(hashes.SHA256())))
        return f"{signed}.{_encode(r.to_bytes(32, 'big') + s.to_bytes(32, 'big'))}"


# --- your tool server -------------------------------------------------------------------------------------------------


@dataclass(frozen=True)
class Subject:
    """Whose data this one call may read."""

    #: The facts that your backend signed, for example ``{"customer": "4711"}``.
    subject: Mapping[str, Any] = field(repr=False)
    #: ``"verified"`` or ``"claimed"``.
    level: str
    #: The same for all calls of one chat at this tool server. Not the chat's id, and different at each server.
    session: str
    environment: str
    agent: str


class _Once:
    """The ids seen by this process, each until its statement is too old anyway."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._seen: Dict[str, int] = {}

    def __call__(self, jti: str, expires_at: int, now: float) -> bool:
        with self._lock:
            for old in [key for key, until in self._seen.items() if until <= now]:
                del self._seen[old]
            if jti in self._seen:
                return False
            self._seen[jti] = expires_at
            return True


Keys = Mapping[str, Any]


class SubjectCheck:
    """Checks the signed end user of a tool call. Make one per tool server and keep it: it remembers what it has seen.

    ``issuer``: your deployment's address for agents. ``audience``: this tool server's own address, exactly as your agents
    file names it. ``workspace``: your workspace's id; it must be given, because every workspace of a deployment signs with
    the same key. ``environment``, ``agent``: compared too when given, and worth giving.

    ``accept``: ``"verified"`` refuses an end user who is only claimed, ``"claimed"`` takes both. There is no default.

    ``keys``: what ``GET {issuer}/v1/agent-runtime/subject-keys`` answers, pinned, or a function that gets it (for example
    ``lambda: fetch_subject_keys(issuer)``). The function is asked at the first call and again, at most once a minute,
    when a statement names a key that is not in the list.

    ``first_use``: several processes behind one address need one memory. Give a function that gets the statement's id and
    the time after which it can be forgotten, and answers ``True`` if it is new; anything else refuses the call. With
    Valkey: ``SET id 1 NX EXAT time``. No ``async`` function: this check does not wait for one.
    """

    def __init__(
        self, *, issuer: str, audience: str, workspace: Union[str, uuid.UUID], accept: str,
        keys: Union[Keys, Callable[[], Keys]], environment: Optional[str] = None, agent: Optional[str] = None,
        first_use: Optional[Callable[[str, int], bool]] = None, clock: Callable[[], float] = time.time,
    ) -> None:
        _crypto()
        self._issuer = _address(issuer, "issuer")
        self._audience = _address(audience, "audience")
        self._wanted = {"workspace": _workspace(workspace)}
        if environment is not None:
            self._wanted["environment"] = _text(environment, "environment")
        if agent is not None:
            self._wanted["agent"] = _text(str(agent), "agent")
        self._accept = _level(accept, "accept")
        self._fetch = keys if callable(keys) else None
        self._keys: Dict[str, Any] = {} if callable(keys) else _public_keys(keys)
        if not callable(keys) and not self._keys:
            raise ValueError("keys holds no P-256 public key")
        self._fetched_at: Optional[float] = None
        self._fetching = threading.Lock()
        self._first_use = first_use
        self._once = _Once()
        self._clock = clock

    def check(self, meta: Any, *, tool: str) -> Subject:
        """The end user of this call, or :class:`SubjectRefused`. Call it once per ``tools/call``, before anything else.

        ``meta``: the ``_meta`` of the call's ``params``, as a dict or as the object of the official MCP SDK
        (``ctx.request_context.meta``). ``tool``: the name of the tool that is about to run, from your own
        code or from ``params["name"]``."""
        name = _text(tool, "tool")
        # The MCP SDK gives a pydantic model, which keeps this field among its extra ones.
        fields = meta if isinstance(meta, Mapping) else getattr(meta, "model_extra", None)
        statement = fields.get(SUBJECT_META_KEY) if isinstance(fields, Mapping) else None
        if statement is None:
            raise SubjectRefused("missing")
        claims = self._signed(statement)
        now = self._clock()

        issuer, audience = claims.get("iss"), claims.get("aud")
        if not isinstance(issuer, str) or _without_slash(issuer) != self._issuer:
            raise SubjectRefused("issuer")
        if not isinstance(audience, str) or _without_slash(audience) != self._audience:
            raise SubjectRefused("audience")
        for claim, value in self._wanted.items():
            if claims.get(claim) != value:
                raise SubjectRefused(claim)
        if claims.get("tool") != name:
            raise SubjectRefused("tool")
        issued, expires, jti = claims.get("iat"), claims.get("exp"), claims.get("jti")
        subject, level = claims.get("subject"), claims.get("level")
        texts = [jti, claims.get("session"), claims.get("environment"), claims.get("agent")]
        if (
            type(issued) is not int or type(expires) is not int or not all(isinstance(t, str) and t for t in texts)
            or not isinstance(subject, dict) or level not in LEVELS or not 0 < expires - issued <= _LIFETIME_S
        ):
            raise SubjectRefused("form")
        if now >= expires:
            raise SubjectRefused("expired")
        if issued > now + _CLOCK_DIFFERENCE_S:
            raise SubjectRefused("not_yet")
        if self._accept == "verified" and level != "verified":
            raise SubjectRefused("level")
        # Last: only a statement that is good in every other way is used up.
        if not self._once(jti, expires, now):
            raise SubjectRefused("used")
        if self._first_use is not None:
            new = self._first_use(jti, expires)
            if inspect.isawaitable(new):
                if inspect.iscoroutine(new):
                    new.close()
                raise TypeError("first_use must not be an async function")
            if new is not True:
                raise SubjectRefused("used")
        return Subject(subject, level, claims["session"], claims["environment"], claims["agent"])

    def _signed(self, statement: Any) -> Dict[str, Any]:
        """The claims, if a listed key signed them."""
        from cryptography.exceptions import InvalidSignature
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature

        if not isinstance(statement, str) or len(statement) > _MAX_STATEMENT:
            raise SubjectRefused("form")
        parts = statement.split(".")
        raw = [_decode(part) for part in parts]
        if len(parts) != 3 or raw[0] is None or raw[1] is None or raw[2] is None or len(raw[2]) != 64:
            raise SubjectRefused("form")
        header = _object(raw[0])
        # Nothing but these three: a header that brings its own key, or an address of one, is not read.
        if header is None or header.keys() != {"alg", "typ", "kid"} or (header["alg"], header["typ"]) != (
            "ES256", _SUBJECT
        ) or not isinstance(header["kid"], str):
            raise SubjectRefused("header")
        key = self._key(header["kid"])
        signature = encode_dss_signature(int.from_bytes(raw[2][:32], "big"), int.from_bytes(raw[2][32:], "big"))
        try:
            key.verify(signature, f"{parts[0]}.{parts[1]}".encode(), _crypto().ECDSA(hashes.SHA256()))
        except InvalidSignature:
            raise SubjectRefused("signature") from None
        claims = _object(raw[1])
        if claims is None:
            raise SubjectRefused("form")
        return claims

    def _key(self, kid: str) -> Any:
        found = self._keys.get(kid)
        if found is None and self._fetch is not None:
            with self._fetching:
                now = self._clock()
                if kid not in self._keys and (self._fetched_at is None or now - self._fetched_at >= _REFETCH_S):
                    fetched = _public_keys(self._fetch())
                    self._fetched_at = now  # after it worked: a failed fetch raises, and the next call tries again
                    self._keys = fetched
                found = self._keys.get(kid)
        if found is None:
            raise SubjectRefused("unknown_key")
        return found


def _public_keys(document: Keys) -> Dict[str, Any]:
    """The P-256 keys of a JWKS by id. Others are left out: a statement that names one is refused."""
    ec = _crypto()
    listed = document.get("keys") if isinstance(document, Mapping) else None
    if not isinstance(listed, list):
        raise ValueError('keys must be {"keys": [...]}, as the deployment answers')
    found: Dict[str, Any] = {}
    for entry in listed:
        if not isinstance(entry, Mapping) or (entry.get("kty"), entry.get("crv")) != ("EC", "P-256"):
            continue
        x, y, kid = _decode(entry.get("x")), _decode(entry.get("y")), entry.get("kid")
        if x is None or y is None or len(x) != 32 or len(y) != 32 or not isinstance(kid, str):
            continue
        try:
            found[kid] = ec.EllipticCurvePublicNumbers(
                int.from_bytes(x, "big"), int.from_bytes(y, "big"), ec.SECP256R1()).public_key()
        except ValueError:  # not a point of the curve
            continue
    return found


def fetch_subject_keys(issuer: str, *, timeout: float = 10.0) -> Dict[str, Any]:
    """The public keys that this deployment signs with. No sign-in is needed. Fetch them over https only."""
    import httpx

    from ._trust import ssl_context

    answer = httpx.get(
        _address(issuer, "issuer") + SUBJECT_KEYS_PATH, timeout=timeout, follow_redirects=False,
        verify=ssl_context())
    answer.raise_for_status()
    found: Dict[str, Any] = answer.json()
    return found
