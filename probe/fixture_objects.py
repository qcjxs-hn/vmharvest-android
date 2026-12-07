"""Loopback HTTPS object storage with single-object PUT grants for gateway probes."""
import base64
from datetime import datetime, timedelta, timezone
import hashlib
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import ipaddress
import secrets
import ssl
import socket
import subprocess
import threading
from urllib.parse import urlsplit

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID


class Objects:
    enabled = True

    def __init__(self, tmp):
        self.saved, self.grants = {}, {}
        self.private = set()
        self.deny_second = False
        self.denied = 0
        storage = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_PUT(self):
                key = urlsplit(self.path).path.lstrip("/")
                body = self.rfile.read(int(self.headers["Content-Length"]))
                md5 = base64.b64encode(hashlib.md5(body).digest()).decode()
                if key in storage.private and self.headers.get("x-oss-object-acl") != "private":
                    return self.send_error(403)
                if (self.headers.get("Authorization") or self.headers.get("X-Run-Token") or
                        storage.grants.get(self.path) != md5 or self.headers.get("Content-MD5") != md5):
                    return self.send_error(403)
                if storage.deny_second and key.endswith("_2.png"):
                    storage.denied += 1
                    return self.send_error(503)
                storage.saved[key] = body
                self.send_response(200)
                self.send_header("ETag", hashlib.md5(body).hexdigest())
                self.end_headers()

            def do_GET(self):
                body = storage.saved.get(urlsplit(self.path).path.lstrip("/"))
                if urlsplit(self.path).path.lstrip("/") in storage.private:
                    return self.send_error(403)
                if body is None:
                    return self.send_error(404)
                self.send_response(200)
                self.end_headers()
                self.wfile.write(body)

        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "localhost")])
        now = datetime.now(timezone.utc)
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
                .serial_number(x509.random_serial_number()).not_valid_before(now - timedelta(minutes=1))
                .not_valid_after(now + timedelta(days=1))
                .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address("127.0.0.1")),
                    x509.DNSName("objects.fixture.test")]), False)
                .sign(key, hashes.SHA256()))
        self.cert = tmp / "fixture.crt"
        self.cert.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
        pem = tmp / "fixture.key"
        pem.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
        self.trust = tmp / "fixture.jks"
        subprocess.run(["keytool", "-importcert", "-noprompt", "-alias", "fixture", "-keystore", self.trust,
                        "-storepass", "fixture123", "-file", self.cert], check=True, capture_output=True)
        server = self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(self.cert, pem)
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
        self.endpoint = f"https://127.0.0.1:{server.server_port}"
        self.thread = threading.Thread(target=server.serve_forever, daemon=True)
        self.thread.start()

    def build_image_key(self, game, task, name, created):
        return f"images/{game}/{task}/{name}"

    def presign_put_url(self, key, content_md5, private):
        assert private == ("/9004/" in key and "/diagnostics/" in key)
        if private:
            self.private.add(key)
        path = "/" + key + "?grant=" + secrets.token_hex(10)
        self.grants[path] = content_md5
        return dict(key=key, upload_url=self.endpoint + path, content_md5=content_md5, content_type="image/png",
                    **({"headers": {"x-oss-object-acl": "private"}} if private else {}))

    def head_object(self, key):
        if key not in self.saved:
            return {"status_code": 404}
        data = self.saved[key]
        return dict(status_code=200, size=len(data), etag=hashlib.md5(data).hexdigest(), acl="private" if "/diagnostics/" in key else "default")

    def set_object_private(self, key):
        assert key in self.saved
        self.private.add(key)

    def object_url(self, key):
        return f"https://objects.fixture.test:{self.server.server_port}/" + key

    def fetch(self, url):
        # Use the published host name for TLS/HTTP while resolving the fixture only to loopback.
        parsed = urlsplit(url)
        assert (parsed.scheme, parsed.hostname, parsed.port) == ("https", "objects.fixture.test", self.server.server_port)
        ctx = ssl.create_default_context(cafile=self.cert)
        conn = http.client.HTTPSConnection(parsed.hostname, parsed.port, context=ctx)
        try:
            conn.sock = ctx.wrap_socket(socket.create_connection(("127.0.0.1", parsed.port), 5), server_hostname=parsed.hostname)
            conn.request("GET", parsed.path)
            result = conn.getresponse()
            assert result.status == 200
            return result.read()
        finally:
            conn.close()

    def close(self):
        self.server.shutdown()
        self.thread.join()
        self.server.server_close()
