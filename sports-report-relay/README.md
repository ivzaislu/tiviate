# Private sports diagnostics mail relay

Optional for TVs without a mail app. The separate existing developer report relay is not used.
This service accepts only a user-initiated diagnostics text report, with a bearer token, up to 4 MiB.
It sends to one server-configured email address via SMTP over TLS. The application cannot choose
the recipient by changing the HTTP request. Nothing is sent periodically. SMTP acceptance does not
guarantee inbox delivery.

## Installation on your own VPS

Requires Python 3. Use an HTTPS reverse proxy for remote access or explicit LAN mode for a trusted private network. Run as an unprivileged user. Use a private environment
file readable only by the service user/root (0600), not Git or the APK. Example variable names:

    REPORT_TOKEN=<random 32+ character token, e.g. openssl rand -hex 32>
    SMTP_HOST=smtp.gmail.com
    SMTP_PORT=465
    SMTP_USER=<your sender account>
    SMTP_PASSWORD=<SMTP credential or Google app password>
    SMTP_TO=<your fixed report recipient>
    REPORT_PORT=8765
    REPORT_BIND=127.0.0.1

Use a dedicated SMTP credential. For Gmail, an app password requires an eligible account with
2-step verification; do not use your ordinary Google password. If that is not available, use
another SMTP provider with TLS on its supported port.

Load the environment through your service manager (for example a systemd EnvironmentFile) and
run python3 sports-report-relay/server.py. Bind stays on 127.0.0.1:8765; do not expose this port.
Configure your existing HTTPS virtual host with an exact location, for example Nginx:

    location = /sports-report {
        client_max_body_size 4m;
        proxy_read_timeout 45s;
        proxy_pass http://127.0.0.1:8765/sports-report;
    }

Use a valid certificate; do not disable certificate checks or log Authorization headers.
Keep service and reverse proxy updated. One accepted-format attempt per minute; no automatic retries.
The service does not store reports on disk. A successful response means SMTP accepted the message,
not that the recipient has read it.

In Tiviate: Settings -> Sports -> Sports matching diagnostics. Enter the HTTPS endpoint and the
same token. The relay uses SMTP_TO, not the email field in the app. With no relay, set Report email
and use the system share sheet/mail app. Save sports report also works independently, including on
devices without an email client. Reports are saved before any attempt to send. They include EPG
titles: review the file if you do not want those titles sent. No IPTV URLs, account fields, channel
names or general logs are intentionally included.

This is a deployment example; no server or mailbox is provisioned by building the Android app.

## Trusted LAN / Docker (no reverse proxy)

Set REPORT_BIND to the VM's specific private IPv4 address (RFC1918), not 0.0.0.0. With Docker host networking, the service then listens on that address. Restart/recreate the container after changing its environment. In Tiviate enter http://<private-ip>:8765/sports-report and the same bearer token. HTTP is not encrypted: use only on a trusted LAN, restrict port 8765 to the local network or TV in the firewall, and never forward the port from the internet. SMTP to the mail provider continues using TLS. Public relay addresses still require HTTPS. The default remains loopback.
