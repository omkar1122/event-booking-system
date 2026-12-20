#!/usr/bin/env python3
"""
Lightweight local TCP RFC-5321 SMTP capture server for stress testing & local email verification.
Accepts real SMTP connections, replies 250 OK, counts received MIME messages, and exposes a summary
file on exit / SIGTERM.
"""
import argparse
import signal
import socketserver
import sys
import threading

count_lock = threading.Lock()
received_count = 0
last_subject = ""


class SmtpHandler(socketserver.StreamRequestHandler):
    def handle(self):
        global received_count, last_subject
        self.wfile.write(b"220 localhost LocalSMTPSink ready\r\n")
        self.wfile.flush()
        in_data = False
        subject = ""
        while True:
            raw = self.rfile.readline()
            if not raw:
                break
            line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
            if in_data:
                if line == ".":
                    in_data = False
                    with count_lock:
                        received_count += 1
                        if subject:
                            last_subject = subject
                    subject = ""
                    self.wfile.write(b"250 2.0.0 OK queued\r\n")
                    self.wfile.flush()
                elif line.lower().startswith("subject:"):
                    subject = line[8:].strip()
                continue

            upper = line.upper()
            if upper.startswith(("EHLO", "HELO")):
                self.wfile.write(b"250-localhost\r\n250 SIZE 10485760\r\n")
            elif upper.startswith(("MAIL FROM:", "RCPT TO:", "RSET", "NOOP")):
                self.wfile.write(b"250 2.0.0 OK\r\n")
            elif upper == "DATA":
                in_data = True
                self.wfile.write(b"354 End data with <CR><LF>.<CR><LF>\r\n")
            elif upper == "QUIT":
                self.wfile.write(b"221 2.0.0 Bye\r\n")
                self.wfile.flush()
                break
            else:
                self.wfile.write(b"250 2.0.0 OK\r\n")
            self.wfile.flush()


class ThreadedTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=2525)
    parser.add_argument("--host", default="127.0.0.1")
    args = parser.parse_args()

    server = ThreadedTCPServer((args.host, args.port), SmtpHandler)

    def stop(*_):
        print(f"SMTP_SINK_TOTAL={received_count} LAST_SUBJECT={last_subject}", flush=True)
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)

    print(f"SMTP_SINK_LISTENING={args.host}:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
