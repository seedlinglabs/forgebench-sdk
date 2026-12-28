"""Trust a private CA: with FORGEBENCH_CA_BUNDLE set, also trust that PEM file and the OS store.

Without it, httpx verifies exactly as it always does.
"""

from __future__ import annotations

import os
import re
import ssl
import warnings
from pathlib import Path
from typing import Union

import certifi

CA_BUNDLE_ENV = "FORGEBENCH_CA_BUNDLE"


def ssl_context() -> Union[bool, ssl.SSLContext]:
    """httpx's ``verify``: its own default (True) unless a bundle is set."""
    if not os.environ.get(CA_BUNDLE_ENV):
        return True
    try:
        import truststore  # Python 3.10+: the OS verifies the chain

        context: ssl.SSLContext = truststore.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    except ImportError:
        context = ssl.create_default_context()
    context.load_verify_locations(cafile=certifi.where())  # what httpx trusted before
    # httpx stops reading SSL_CERT_FILE once it is handed a context.
    for name in ("SSL_CERT_FILE", CA_BUNDLE_ENV):
        path = os.environ.get(name)
        if not path:
            continue
        try:
            context.load_verify_locations(cafile=path)
        except OSError as exc:
            warnings.warn(f"Forgebench: could not load {name}={path}: {exc}", stacklevel=2)
    # By file: the OS verifier on macOS and Windows takes no certificate directory.
    for directory in filter(None, os.environ.get("SSL_CERT_DIR", "").split(os.pathsep)):
        for entry in Path(directory).glob("*.*"):
            if re.fullmatch(r"[0-9a-f]{8}\.\d+", entry.name):
                try:
                    context.load_verify_locations(cafile=str(entry))
                except OSError as exc:
                    warnings.warn(f"Forgebench: could not load {entry}: {exc}", stacklevel=2)
    return context
