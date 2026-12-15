#!/usr/bin/env python3
"""MinecraftDB read-only demo server.

Serves demo/index.html and proxies a small whitelist of GET endpoints to the
MinecraftDB REST API, adding the API key server-side so it never reaches the
browser. Python standard library only.

Usage: python demo/server.py [--port 8080] [--host 127.0.0.1]
"""

import argparse
import json
import os
import re
import socket
import sys
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

DEFAULT_UPSTREAM = "http://127.0.0.1:8765/api/v1"
DEFAULT_KEY_FILE = Path.home() / ".ssh" / "minecraftdb-api-key.txt"
UPSTREAM_TIMEOUT = 15
INDEX_FILE = Path(__file__).resolve().parent / "index.html"

_NAME = r"[A-Za-z0-9_-]{1,24}"
ALLOWED_PATH = re.compile(
    r"^(?:health|tables|stats|check"
    r"|tables/" + _NAME + r"/(?:records|search|stats|export)"
    r"|tables/" + _NAME + r"/records/" + _NAME + r")$"
)
# Query strings may only contain URL-safe characters (no raw spaces/control chars).
SAFE_QUERY = re.compile(r"^[A-Za-z0-9%&=._~+\-*!'()]*$")

SECURITY_HEADERS = {
    "Content-Security-Policy": (
        "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; "
        "script-src 'self' 'unsafe-inline'"
    ),
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Referrer-Policy": "no-referrer",
    "Cache-Control": "no-store",
}


def load_api_key():
    key = os.environ.get("MCDB_API_KEY", "").strip()
    if key:
        return key
    key_file = os.environ.get("MCDB_API_KEY_FILE", "").strip()
    path = Path(key_file).expanduser() if key_file else DEFAULT_KEY_FILE
    try:
        key = path.read_text(encoding="utf-8").strip()
    except OSError:
        key = ""
    if key:
        return key
    sys.stderr.write(
        "ERROR: No MinecraftDB API key found.\n"
        "  Set MCDB_API_KEY, or MCDB_API_KEY_FILE pointing to a file with the key,\n"
        "  or place the key in %s\n" % DEFAULT_KEY_FILE
    )
    sys.exit(1)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class DemoHandler(BaseHTTPRequestHandler):
    server_version = "MinecraftDB-Demo/1.0"
    sys_version = ""
    upstream = DEFAULT_UPSTREAM
    api_key = ""
    allowed_hosts = {"127.0.0.1", "localhost"}
    opener = urllib.request.build_opener(NoRedirect())

    # -- helpers -----------------------------------------------------------
    def _send(self, status, body, content_type):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        for name, value in SECURITY_HEADERS.items():
            self.send_header(name, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json_error(self, status, code, message):
        body = json.dumps({"error": {"code": code, "message": message}}).encode("utf-8")
        self._send(status, body, "application/json; charset=utf-8")

    def log_message(self, fmt, *args):
        # Never log headers; request line only (it contains no secret).
        sys.stderr.write("%s - %s\n" % (self.address_string(), fmt % args))

    # -- routing -----------------------------------------------------------
    def do_GET(self):
        host = self.headers.get("Host", "").split(":", 1)[0].lower()
        if host not in self.allowed_hosts:
            return self._json_error(403, "invalid_host", "Use the local demo address.")
        raw = self.path
        path, _, query = raw.partition("?")
        if path in ("/", "/index.html"):
            return self._serve_index()
        if path.startswith("/api/"):
            return self._proxy(path[len("/api/"):], query)
        return self._json_error(404, "not_found", "Not found.")

    def do_HEAD(self):
        self.do_GET()

    def _method_not_allowed(self):
        self._json_error(405, "method_not_allowed", "This demo is read-only (GET only).")

    do_POST = do_PUT = do_DELETE = do_PATCH = do_OPTIONS = _method_not_allowed

    def _serve_index(self):
        try:
            body = INDEX_FILE.read_bytes()
        except OSError:
            return self._json_error(500, "index_missing", "index.html not found.")
        self._send(200, body, "text/html; charset=utf-8")

    def _proxy(self, sub_path, query):
        if not ALLOWED_PATH.match(sub_path) or not SAFE_QUERY.match(query):
            return self._json_error(404, "not_found", "Endpoint not available in demo.")
        url = self.upstream + "/" + sub_path + ("?" + query if query else "")
        req = urllib.request.Request(
            url,
            method="GET",
            headers={
                "Authorization": "Bearer " + self.api_key,
                "Accept": "application/json",
                "User-Agent": self.server_version,
            },
        )
        try:
            with self.opener.open(req, timeout=UPSTREAM_TIMEOUT) as resp:
                status = resp.status
                body = resp.read()
                ctype = resp.headers.get("Content-Type", "application/json")
        except urllib.error.HTTPError as err:
            status = err.code
            try:
                body = err.read()
            except Exception:
                body = b""
            ctype = err.headers.get("Content-Type", "application/json") if err.headers else "application/json"
        except (urllib.error.URLError, socket.timeout, TimeoutError, ConnectionError, OSError) as err:
            reason = getattr(err, "reason", err)
            return self._json_error(
                502, "upstream_unavailable",
                "MinecraftDB API is not reachable (%s)." % type(reason).__name__,
            )
        self._send(status, body, ctype)


def main():
    parser = argparse.ArgumentParser(description="MinecraftDB read-only demo server")
    parser.add_argument("--port", type=int, default=8080)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--allow-host", action="append", default=[],
                        help="extra Host header to accept, e.g. when behind a reverse proxy")
    args = parser.parse_args()

    DemoHandler.api_key = load_api_key()
    DemoHandler.upstream = os.environ.get("MCDB_URL", DEFAULT_UPSTREAM).strip().rstrip("/")

    if args.host not in ("127.0.0.1", "localhost", "::1"):
        sys.stderr.write(
            "WARNING: binding to %s exposes the demo (and your data, via the API key)\n"
            "         to other machines. Use 127.0.0.1 unless you know what you are doing.\n"
            % args.host
        )

    DemoHandler.allowed_hosts.add(args.host.lower())
    for extra in args.allow_host:
        DemoHandler.allowed_hosts.add(extra.strip().lower())
    httpd = ThreadingHTTPServer((args.host, args.port), DemoHandler)
    httpd.daemon_threads = True
    print("MinecraftDB demo on http://%s:%d/  (upstream: %s)"
          % (args.host, args.port, DemoHandler.upstream), flush=True)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()
