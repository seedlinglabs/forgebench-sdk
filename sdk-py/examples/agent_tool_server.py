"""A small MCP tool server that answers only for the end user your backend signed for.

    pip install "forgebench-sdk[agents]"
    export AGENTS_ADDRESS=https://agents.example.com      # your deployment's address for agents
    export TOOL_ADDRESS=https://orders.example.com/mcp    # this server, exactly as your agents file names it
    export FORGEBENCH_WORKSPACE=...                       # your workspace's id
    export TOOL_ACCEPT=verified                           # or claimed: you have to choose
    python examples/agent_tool_server.py

Try it with ``forgebench tool test``. That command signs with a test key: set ``SUBJECT_KEYS_FILE`` to the file with its
public half, on a test server only. Put your own TLS and login in front of it.
"""

from __future__ import annotations

import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, Optional

from forgebench import SubjectCheck, SubjectRefused, fetch_subject_keys

ORDERS = {"4711": ["A-1001", "A-1002"], "4712": ["B-2001"]}
TOOLS = [{
    "name": "list_orders", "description": "The orders of the customer in this chat.",
    "inputSchema": {"type": "object", "properties": {}},
}]


def answer(message: Dict[str, Any], check: SubjectCheck) -> Optional[Dict[str, Any]]:
    """One JSON-RPC message in, its answer out; None for a notification."""
    if "id" not in message:
        return None
    params = message.get("params") or {}
    if message.get("method") == "initialize":
        result: Dict[str, Any] = {
            "protocolVersion": params.get("protocolVersion", "2025-06-18"), "capabilities": {"tools": {}},
            "serverInfo": {"name": "orders", "version": "1"}}
    elif message.get("method") == "tools/list":
        result = {"tools": TOOLS}
    elif message.get("method") == "tools/call" and params.get("name") == "list_orders":
        try:
            # First of all. The customer comes from here and never from the arguments.
            who = check.check(params.get("_meta"), tool="list_orders")
        except SubjectRefused as refused:
            result = {"isError": True, "content": [{"type": "text", "text": f"refused: {refused}"}]}
        else:
            orders = ORDERS.get(str(who.subject.get("customer")), [])
            result = {"content": [{"type": "text", "text": json.dumps(orders)}]}
    else:
        return {"jsonrpc": "2.0", "id": message["id"], "error": {"code": -32601, "message": "not found"}}
    return {"jsonrpc": "2.0", "id": message["id"], "result": result}


def handler(check: SubjectCheck) -> type:
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:
            try:
                message = json.loads(self.rfile.read(min(int(self.headers.get("Content-Length", 0)), 1_000_000)))
                said = answer(message, check)
            except (ValueError, AttributeError):
                self.send_error(400)
                return
            body = b"" if said is None else json.dumps(said).encode()
            self.send_response(202 if said is None else 200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_: Any) -> None:
            """No request is logged: it holds the signed statement."""

    return Handler


def main() -> None:
    issuer, keys_file = os.environ["AGENTS_ADDRESS"], os.environ.get("SUBJECT_KEYS_FILE")
    if keys_file:
        with open(keys_file, encoding="utf-8") as stream:
            keys: Any = json.load(stream)
    else:
        def keys() -> Dict[str, Any]:
            return fetch_subject_keys(issuer)
    check = SubjectCheck(
        issuer=issuer, audience=os.environ["TOOL_ADDRESS"], workspace=os.environ["FORGEBENCH_WORKSPACE"],
        accept=os.environ["TOOL_ACCEPT"], keys=keys)
    ThreadingHTTPServer(("127.0.0.1", int(os.environ.get("PORT", "8090"))), handler(check)).serve_forever()


if __name__ == "__main__":
    main()
