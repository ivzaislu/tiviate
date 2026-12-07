#!/usr/bin/env python3
"""Private single-recipient sports diagnostics mail relay: loopback or explicit trusted LAN IP."""
import hmac
import ipaddress
import os
import smtplib
import ssl
import time
from email.message import EmailMessage
from http.server import BaseHTTPRequestHandler, HTTPServer

MAX_BYTES = 4 * 1024 * 1024
TOKEN = os.environ["REPORT_TOKEN"]
SMTP_HOST = os.environ.get("SMTP_HOST", "smtp.gmail.com")
SMTP_PORT = int(os.environ.get("SMTP_PORT", "465"))
SMTP_USER = os.environ["SMTP_USER"]
SMTP_PASSWORD = os.environ["SMTP_PASSWORD"]
SMTP_TO = os.environ["SMTP_TO"]
if not 32 <= len(TOKEN) <= 256 or not TOKEN.isascii():
    raise ValueError("REPORT_TOKEN must contain 32-256 ASCII characters")
if any(c in SMTP_TO for c in "\r\n,;") or "@" not in SMTP_TO:
    raise ValueError("Configure exactly one recipient")
last_attempt = float("-inf")
LAN_NETWORKS = tuple(ipaddress.ip_network(n) for n in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))


def private_ipv4(host):
    try:
        addr = ipaddress.IPv4Address(host)
        return any(addr in net for net in LAN_NETWORKS)
    except ValueError:
        return False


def bind_address():
    host = os.environ.get("REPORT_BIND", "127.0.0.1")
    if host != "127.0.0.1" and not private_ipv4(host):
        raise ValueError("REPORT_BIND must be loopback or a specific RFC1918 IPv4 address")
    return host


class Handler(BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(15)

    def log_message(self, fmt, *args):
        # Never log headers, bodies, credentials or arbitrary URL paths.
        pass

    def reply(self, status, message):
        body = (message + "\n").encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def do_POST(self):
        global last_attempt
        if self.server.server_address[0] != "127.0.0.1" and not private_ipv4(self.client_address[0]):
            return self.reply(403, "LAN clients only")
        if self.path != "/sports-report":
            return self.reply(404, "Not found")
        auth = self.headers.get("Authorization", "")
        if not hmac.compare_digest(auth.encode("utf-8"), ("Bearer " + TOKEN).encode("utf-8")):
            return self.reply(401, "Unauthorized")
        if self.headers.get("Transfer-Encoding") or self.headers.get_content_type() != "text/plain":
            return self.reply(415, "Expected text/plain with Content-Length")
        try:
            size = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return self.reply(400, "Invalid length")
        if not 1 <= size <= MAX_BYTES:
            return self.reply(413, "Report too large or empty")
        now = time.monotonic()
        if now - last_attempt < 60:
            return self.reply(429, "Try again later")
        try:
            body = self.rfile.read(size)
            if len(body) != size:
                return self.reply(400, "Incomplete report")
            text = body.decode("utf-8")
        except (UnicodeError, OSError):
            return self.reply(400, "Invalid report")
        if not text.startswith("Tiviate sports matching diagnostics v1\n"):
            return self.reply(400, "Unexpected report format")
        last_attempt = time.monotonic()
        msg = EmailMessage()
        msg["From"] = SMTP_USER
        msg["To"] = SMTP_TO
        msg["Subject"] = "Tiviate sports matching report"
        msg.set_content("User-requested sports matching diagnostics attached.")
        msg.add_attachment(text, subtype="plain", filename="tiviate-sports-report.txt")
        try:
            with smtplib.SMTP_SSL(SMTP_HOST, SMTP_PORT, timeout=15, context=ssl.create_default_context()) as smtp:
                smtp.login(SMTP_USER, SMTP_PASSWORD)
                refused = smtp.send_message(msg, from_addr=SMTP_USER, to_addrs=[SMTP_TO])
                if refused:
                    return self.reply(502, "Mail rejected")
        except (OSError, smtplib.SMTPException):
            return self.reply(502, "Mail delivery failed")
        return self.reply(200, "Accepted by SMTP")


if __name__ == "__main__":
    # Never bind wildcard/public addresses. Explicit LAN mode is cleartext, for trusted networks only.
    HTTPServer((bind_address(), int(os.environ.get("REPORT_PORT", "8765"))), Handler).serve_forever()
