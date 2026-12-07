import http.client
import os
import threading
import unittest
from unittest.mock import patch, MagicMock

with patch.dict(os.environ, {
    "REPORT_TOKEN": "a" * 64,
    "SMTP_USER": "sender@example.test",
    "SMTP_PASSWORD": "fake-secret",
    "SMTP_TO": "recipient@example.test",
}):
    import server


class RelayTest(unittest.TestCase):
    def setUp(self):
        server.last_attempt = float("-inf")
        self.httpd = server.HTTPServer(("127.0.0.1", 0), server.Handler)
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.httpd.shutdown()
        self.thread.join(timeout=3)
        self.httpd.server_close()

    def post(self, token, body):
        conn = http.client.HTTPConnection("127.0.0.1", self.httpd.server_port, timeout=5)
        try:
            conn.request("POST", "/sports-report", body=body.encode(), headers={
                "Content-Type": "text/plain", "Authorization": "Bearer " + token,
            })
            response = conn.getresponse()
            response.read()
            return response.status
        finally:
            conn.close()

    def test_bind_restricts_lan_mode(self):
        for host in ("127.0.0.1", "192.168.0.118", "10.0.0.2", "172.31.0.2"):
            with patch.dict(os.environ, {"REPORT_BIND": host}):
                self.assertEqual(host, server.bind_address())
        for host in ("0.0.0.0", "8.8.8.8", "172.32.0.2", "localhost", "::"):
            with patch.dict(os.environ, {"REPORT_BIND": host}):
                with self.assertRaises(ValueError):
                    server.bind_address()

    def test_authentication_fixed_recipient_attachment_and_rate_limit(self):
        text = "Tiviate sports matching diagnostics v1\nNO_TEAM | Example\n"
        with patch.object(server.smtplib, "SMTP_SSL") as smtp_factory:
            smtp = smtp_factory.return_value.__enter__.return_value
            smtp.send_message.return_value = {}
            self.assertEqual(401, self.post("wrong", text))
            smtp_factory.assert_not_called()
            self.assertEqual(400, self.post(server.TOKEN, "arbitrary mail"))
            self.assertEqual(200, self.post(server.TOKEN, text))
            message = smtp.send_message.call_args.args[0]
            self.assertEqual(server.SMTP_TO, message["To"])
            self.assertEqual([server.SMTP_TO], smtp.send_message.call_args.kwargs["to_addrs"])
            attachment = next(message.iter_attachments())
            self.assertEqual("tiviate-sports-report.txt", attachment.get_filename())
            self.assertEqual(text, attachment.get_content())
            self.assertEqual(429, self.post(server.TOKEN, text))
            self.assertEqual(1, smtp.send_message.call_count)
