"""Load the unpacked extension in an empty Chromium profile. Only synthetic localhost data."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import time
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
from playwright.sync_api import sync_playwright

EXT = Path(__file__).resolve().parents[2] / "browser-extension"


class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.send_response(200)
        if self.path.startswith("/api/"):
            self.send_header("Content-Type","application/json")
            self.end_headers()
            self.wfile.write(b'{"unlocked":true,"vaultName":"Synthetic","entryCount":0,"rules":[]}')
            return
        self.send_header("Content-Type", "text/html")
        self.end_headers()
        if self.path == "/done":
            self.wfile.write(b"<h1>Signed in</h1>")
            return
        target = {"/fast": "/done", "/cross": f"http://localhost:{self.server.server_port}/done"}.get(self.path)
        script = f"location.replace('{target}');" if target else ""
        self.wfile.write(f"""<form onsubmit="{script}return false">
          <input name="username" autocomplete="username">
          <input type="password" autocomplete="current-password">
          <button type="submit">Sign in</button></form>""".encode())

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert self.headers.get("X-VaultKeep-Bridge-Token") == "synthetic"
        result = {"candidates":[]}
        if self.path == "/api/check-duplicate":
            assert data["password"] == "synthetic-example"
            time.sleep(1.3)  # the destination document has already loaded
            result = {"status":"new","vaultName":"Synthetic","saveTicket":"example"}
        if self.path == "/api/save":
            assert data["saveTicket"] == "example" and data["password"] == "synthetic-example"
            self.server.saved.append(data["url"])
            result = {"saved": True}
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(result).encode())


with ThreadingHTTPServer(("127.0.0.1", 0), Fixture) as server, TemporaryDirectory() as profile, sync_playwright() as pw:
    Thread(target=server.serve_forever, daemon=True).start()
    ctx = pw.chromium.launch_persistent_context(profile, headless=True, channel="chromium",
        args=[f"--disable-extensions-except={EXT}", f"--load-extension={EXT}", "--disable-background-networking"])
    try:
        worker = ctx.service_workers[0] if ctx.service_workers else ctx.wait_for_event("serviceworker", timeout=15000)
        worker.evaluate("""port => chrome.storage.local.set({bridgePort:port,bridgeToken:'synthetic'})""", server.server_port)
        server.saved = []
        page = ctx.pages[0]
        base = f"http://127.0.0.1:{server.server_port}"
        banner = page.locator("#vaultkeep-save-banner-host")
        def login(path):
            page.goto(base + path)
            page.locator("[name=username]").fill("example")
            page.locator("[type=password]").fill("synthetic-example")
            page.get_by_role("button", name="Sign in").click()
            page.wait_for_url("**/done",timeout=10000)
        login("/cross")
        page.wait_for_timeout(2400)
        assert not banner.count()
        assert worker.evaluate("""async () => {
          const [tab] = await chrome.tabs.query({active:true, currentWindow:true});
          return (await chrome.action.getBadgeText({tabId:tab.id})) === "1";
        }"""), "Cross-origin redirect must leave a badge"
        assert not server.saved
        # Load the real popup in a second, inactive tab while the destination is active.
        popup=ctx.new_page()
        page.bring_to_front()
        popup.goto(worker.url.rsplit("/",1)[0]+"/popup.html")
        popup.locator("#btn-save-pending").wait_for(state="visible",timeout=9000)
        assert base in popup.locator("#pending-info").inner_text()
        assert "synthetic-example" not in popup.locator("#pending-info").inner_text()
        assert "原网站" in popup.locator("#btn-save-pending").inner_text()
        popup.locator("#btn-save-pending").click()
        popup.locator("#pending-panel").wait_for(state="hidden",timeout=6000)
        assert server.saved == [base+"/cross"], server.saved
        popup.close()
        print("PASS cross-origin redirect: popup-only confirmation and original login URL",flush=True)
        login("/fast")
        banner.wait_for(state="attached", timeout=10000)
        assert page.url==base+"/done" and banner.count()==1
        print("PASS rapid same-origin redirect with late check",flush=True)
        assert worker.evaluate("""async () => {
          const data = await chrome.storage.session.get(null);
          const keys = Object.keys(data);
          const alarm = await chrome.alarms.get(keys[0]);
          return keys.length===1 && data[keys[0]].saveTicket==="example" &&
            Math.abs(alarm.scheduledTime-data[keys[0]].capturedAt-90000)<1000;
        }""")
        print("PASS Chromium MV3 capture, preview and 90 second alarm", flush=True)
        page.wait_for_timeout(94000)
        assert worker.evaluate("async () => Object.keys(await chrome.storage.session.get(null)).length===0")
        print("PASS active expiry without any intervening read")
    finally:
        ctx.close()
        server.shutdown()
