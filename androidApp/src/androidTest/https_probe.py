"""Run from the repository root with an explicit, disposable emulator serial."""
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import re
import ssl
import subprocess
import sys
import tempfile
import threading

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "tools"))
from harness.evidence import build_lock


class Fixture(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def reply(self, body, mime="application/json"):
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        responses = {
            "/healthz": b"{}",
            "/vault/records?since=0": b'{"records":[],"cursor":7}',
            "/models": b'{"data":[{"id":"local"}]}',
        }
        if self.path not in responses:
            return self.send_error(404)
        self.reply(responses[self.path])

    def do_POST(self):
        if self.path != "/chat/completions":
            return self.send_error(404)
        self.rfile.read(int(self.headers["Content-Length"]))
        self.reply(b'data: {"choices":[{"delta":{"content":"ok"}}]}\n\ndata: [DONE]\n\n', "text/event-stream")


def certificates(directory, name):
    def openssl(*args):
        subprocess.run(["openssl", *args], cwd=directory, check=True, stdout=subprocess.DEVNULL)

    root = name + "-root.pem"
    openssl("req", "-new", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
            "-nodes", "-days", "1", "-subj", "/CN=" + name, "-addext", "basicConstraints=critical,CA:TRUE",
            "-keyout", name + "-root.key", "-out", root)
    openssl("req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
            "-nodes", "-subj", "/CN=fixture", "-keyout", name + ".key", "-out", name + ".csr")
    (directory / "extensions").write_text("subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth\n")
    openssl("x509", "-req", "-in", name + ".csr", "-CA", root, "-CAkey", name + "-root.key",
            "-CAcreateserial", "-days", "1", "-extfile", "extensions", "-out", name + ".pem")


def endpoint(stack, adb, directory, name):
    server = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Fixture))
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(directory / (name + ".pem"), directory / (name + ".key"))
    server.socket = context.wrap_socket(server.socket, server_side=True)
    thread = threading.Thread(target=server.serve_forever)
    thread.start()
    stack.callback(thread.join)
    stack.callback(server.shutdown)
    port = str(server.server_port)
    adb("reverse", "--no-rebind", "tcp:" + port, "tcp:" + port)
    stack.callback(adb, "reverse", "--remove", "tcp:" + port)
    return port


def main(serial):
    if not re.fullmatch(r"emulator-\d+", serial):
        raise SystemExit("Supply an emulator serial")

    def adb(*args):
        return subprocess.check_output(["adb", "-s", serial, *args], text=True, timeout=120).strip()

    package = "app.skerry.tlsprobe"
    if adb("shell", "pm", "list", "packages", package):
        raise SystemExit("Test package already installed")
    with tempfile.TemporaryDirectory() as temp, ExitStack() as stack:
        directory = Path(temp)
        for name in ("trusted", "unknown"):
            certificates(directory, name)
        resources = directory / "res"
        (resources / "raw").mkdir(parents=True)
        (resources / "xml").mkdir()
        (resources / "raw/probe.pem").write_bytes((directory / "trusted-root.pem").read_bytes())
        (resources / "xml/network_security_config.xml").write_text(
            '<network-security-config><debug-overrides><trust-anchors>'
            '<certificates src="@raw/probe"/></trust-anchors></debug-overrides></network-security-config>'
        )
        with build_lock():
            subprocess.run([
                "./gradlew", "--no-daemon", "--max-workers=2", "-Pkotlin.compiler.execution.strategy=in-process",
                "--project-cache-dir", str(directory / "gradle"), "-Pskerry.httpsProbeRes=" + str(resources),
                ":androidApp:assembleDebug", ":androidApp:assembleDebugAndroidTest",
            ], check=True)
        output = directory / "build/outputs/apk"
        for suffix, apk in [("", "debug/androidApp-debug.apk"), (".test", "androidTest/debug/androidApp-debug-androidTest.apk")]:
            adb("install", str(output / apk))
            stack.callback(adb, "uninstall", package + suffix)
        trusted = endpoint(stack, adb, directory, "trusted")
        unknown = endpoint(stack, adb, directory, "unknown")
        report = adb("shell", "am", "instrument", "-w", "-e", "trusted", trusted,
                     "-e", "unknown", unknown, package + ".test/app.skerry.android.HttpsProbe")
        print(report)
        if "probe=PASS" not in report or "INSTRUMENTATION_CODE: -1" not in report:
            raise SystemExit("TLS probe failed")


if __name__ == "__main__":
    main(sys.argv[1])
