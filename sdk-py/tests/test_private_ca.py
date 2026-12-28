"""A deployment behind a private CA: refused without FORGEBENCH_CA_BUNDLE, reached with it."""

from __future__ import annotations

import http.server
import shutil
import ssl
import subprocess
import threading

import certifi
import pytest

from forgebench import Forgebench, ForgebenchError
from forgebench._trust import ssl_context

pytestmark = pytest.mark.skipif(shutil.which("openssl") is None, reason="openssl is not installed")


class _Ok(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", "11")
        self.end_headers()
        self.wfile.write(b'{"data":[]}')

    def log_message(self, *args):
        pass


@pytest.fixture(scope="module")
def deployment(tmp_path_factory):
    d = tmp_path_factory.mktemp("pki")
    (d / "ca.cnf").write_text("[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=v3\n[dn]\nCN=Test Private CA\n"
                              "[v3]\nbasicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign,cRLSign\n"
                              "subjectKeyIdentifier=hash\n")
    (d / "leaf.ext").write_text("subjectAltName=DNS:localhost\nextendedKeyUsage=serverAuth\n"
                                "basicConstraints=CA:FALSE\nauthorityKeyIdentifier=keyid\n")
    for args in (["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "ca.key", "-out", "ca.pem", "-days",
                  "30", "-config", "ca.cnf"],
                 ["req", "-newkey", "rsa:2048", "-nodes", "-keyout", "leaf.key", "-out", "leaf.csr",
                  "-subj", "/CN=localhost"],
                 ["x509", "-req", "-in", "leaf.csr", "-CA", "ca.pem", "-CAkey", "ca.key", "-CAcreateserial",
                  "-out", "leaf.pem", "-days", "30", "-extfile", "leaf.ext"]):
        subprocess.run(["openssl", *args], cwd=d, check=True, capture_output=True)
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Ok)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(d / "leaf.pem", d / "leaf.key")
    server.socket = context.wrap_socket(server.socket, server_side=True)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield f"https://localhost:{server.server_port}", str(d / "ca.pem")
    server.shutdown()


def _call(url: str):
    with Forgebench(api_key="sk_test", base_url=url, max_retries=0) as client:
        return client._transport.request("GET", "/v1/models")


def test_without_the_bundle_the_private_ca_is_refused(deployment, monkeypatch):
    monkeypatch.delenv("FORGEBENCH_CA_BUNDLE", raising=False)
    with pytest.raises(ForgebenchError, match="(?i)certificate"):
        _call(deployment[0])


def test_with_the_bundle_it_is_reached(deployment, monkeypatch):
    monkeypatch.setenv("FORGEBENCH_CA_BUNDLE", deployment[1])
    assert _call(deployment[0]) == {"data": []}


def _hashed_dir(tmp_path, ca: str) -> str:
    """A directory as SSL_CERT_DIR wants it: each certificate named after its subject hash."""
    subject = subprocess.run(["openssl", "x509", "-hash", "-noout", "-in", ca], check=True, capture_output=True, text=True)
    shutil.copy(ca, tmp_path / f"{subject.stdout.strip()}.0")
    return str(tmp_path)


def test_without_the_bundle_httpx_verifies_as_it_always_did(monkeypatch):
    monkeypatch.delenv("FORGEBENCH_CA_BUNDLE", raising=False)
    assert ssl_context() is True  # httpx's own default


@pytest.mark.parametrize("bundle", [False, True], ids=["no-bundle", "bundle"])
def test_ssl_cert_dir_is_honoured(deployment, monkeypatch, tmp_path, bundle):
    monkeypatch.delenv("FORGEBENCH_CA_BUNDLE", raising=False)
    monkeypatch.delenv("SSL_CERT_FILE", raising=False)
    monkeypatch.setenv("SSL_CERT_DIR", _hashed_dir(tmp_path, deployment[1]))
    if bundle:
        monkeypatch.setenv("FORGEBENCH_CA_BUNDLE", certifi.where())
    assert _call(deployment[0]) == {"data": []}
