#!/usr/bin/env python3
"""Serve the web panel with sample data, without a TV.

    python3 tools/panel_dev.py [--port 8700]

Binds to loopback only. The page's files come straight from the app's assets, and the API
answers with tools/panel_fixtures, which the Kotlin tests check against what the app builds.
Sign in with 123456. Switch what the API does with /dev/<scenario>:
normal, empty, error, loading, offline, signedout. /dev/requests lists the writes received.
"""

import argparse
import json
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

TOOLS = Path(__file__).resolve().parent
ASSETS = TOOLS.parent / "android/app/src/main/assets/panel"
FIXTURES = TOOLS / "panel_fixtures"
PIN = "123456"
TYPES = {
    ".html": "text/html; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".png": "image/png",
    ".woff2": "font/woff2",
    ".txt": "text/plain; charset=utf-8",
    ".json": "application/json; charset=utf-8",
}
# The same policy as the app, so that breaking it shows up here.
HEADERS = {
    "Content-Security-Policy": "default-src 'self'; img-src 'self' https:; object-src 'none'; "
    "base-uri 'none'; form-action 'self'; frame-ancestors 'none'",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "same-origin",
    "Cache-Control": "no-store",
}
SCENARIOS = ("normal", "empty", "error", "loading", "offline", "signedout")


def load(name):
    return json.loads((FIXTURES / f"{name}.json").read_text())


class World:
    """The sample data, changed a little by actions so their effect can be seen."""

    def __init__(self, scenario="normal"):
        empty = "-empty" if scenario == "empty" else ""
        self.scenario = scenario
        self.state = load("state" + empty)
        self.library = load("library" + empty)
        self.config = load("config")
        self.log = load("log")
        self.requests = []
        if empty:
            self.config["config"].update(torrentioManifestUrls=[], debridServices=[])
            self.config.update(drives=[], path=None, storage=self.state["storage"])

    def season(self, job):
        return next((s for s in self.state["seasons"] if s["id"] == job), None)

    def remove_files(self, keys):
        def keep(files):
            return [f for f in files if keys is not None and f["key"] not in keys]

        for series in self.library["series"]:
            for season in series["seasons"]:
                season["files"] = keep(season["files"])
            series["seasons"] = [s for s in series["seasons"] if s["files"]]
        self.library["series"] = [s for s in self.library["series"] if s["seasons"]]
        self.library["movies"] = keep(self.library["movies"])
        files = [f for s in self.library["series"] for x in s["seasons"] for f in x["files"]]
        files += self.library["movies"]
        self.library["storage"].update(files=len(files), usedBytes=sum(f["bytes"] for f in files))

    def act(self, path, body):
        """Returns (status, document)."""
        message = "Done"
        if path.startswith("/api/seasons/"):
            season = self.season(body.get("job"))
            if season is None:
                return 404, {"error": "that season is not in the queue"}
            action = path.rsplit("/", 1)[1]
            if action == "pause":
                season.update(state="paused", paused=True, reason="by you")
            elif action == "resume":
                season.update(state="queued", paused=False, reason=None)
            elif action == "retry":
                for episode in season["episodes"]:
                    if episode["state"] in ("failed", "deleted"):
                        episode.update(state="queued", reason=None)
                season.update(failed=0, canRetry=False)
            else:
                self.state["seasons"].remove(season)
            message = ""
        elif path == "/api/follows/remove":
            self.state["follows"] = [f for f in self.state["follows"] if f["imdb"] != body.get("imdb")]
        elif path == "/api/files/delete":
            self.remove_files(set(body.get("keys", [])))
            message = f"Removed {len(body.get('keys', []))} file(s) from storage."
        elif path == "/api/files/resume":
            message = "Resuming download"
        elif path == "/api/cache/delete":
            self.remove_files(None)
            message = "Cache deleted"
        elif path == "/api/download/cancel":
            self.state["download"] = None
            message = "Download cancelled"
        elif path == "/api/storage/usb":
            for drive in self.config["drives"]:
                drive["selected"] = drive["path"] == body.get("path")
            self.config["storage"]["mode"] = "usb"
            message = "USB drive selected"
        elif path == "/api/storage/internal":
            self.config["storage"]["mode"] = "internal" if body.get("enabled") else "none"
            for drive in self.config["drives"]:
                drive["selected"] = False
        elif path == "/api/log/clear":
            self.log["text"] = ""
            message = "Log cleared"
        elif path == "/api/config":
            self.config["config"].update(body)
            message = "Settings saved"
        else:
            return 404, {"error": "not found"}
        return 200, {"ok": True, "message": message}


world = World()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def send(self, status, body, kind=TYPES[".json"], headers=None):
        if isinstance(body, dict):
            body = json.dumps(body).encode()
        self.send_response(status)
        for name, value in {**HEADERS, "Content-Type": kind, **(headers or {})}.items():
            self.send_header(name, value)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def login_page(self, status, message="", landing="/settings"):
        page = (ASSETS / "login.html").read_text()
        page = page.replace("{{next}}", landing).replace("{{message}}", message)
        self.send(status, page.encode(), TYPES[".html"])

    def api(self, body=None):
        """True when the scenario has already dealt with the request."""
        if world.scenario == "offline":
            self.close_connection = True
        elif world.scenario == "loading":
            time.sleep(60)
            self.close_connection = True
        elif world.scenario == "error":
            self.send(500, {"error": "The TV could not read the drive."})
        elif world.scenario == "signedout":
            self.send(401, {"error": "login required"})
        else:
            return False
        return True

    def do_GET(self):
        global world
        url = urlsplit(self.path)
        path = url.path
        if path.startswith("/dev/"):
            name = path[5:]
            if name == "requests":
                return self.send(200, {"requests": world.requests})
            if name in SCENARIOS:
                world = World(name)
                return self.send(200, {"scenario": name})
        elif path in ("/", "/settings", "/logs"):
            return self.send(200, (ASSETS / "index.html").read_bytes(), TYPES[".html"])
        elif path == "/login":
            landing = "/logs" if parse_qs(url.query).get("next") == ["/logs"] else "/settings"
            return self.login_page(200, landing=landing)
        elif path.startswith("/panel/"):
            # A name from the folder, never a path built from the request.
            files = {f.name: f for f in ASSETS.iterdir() if f.name not in ("index.html", "login.html")}
            file = files.get(path[len("/panel/") :])
            if file:
                return self.send(200, file.read_bytes(), TYPES[file.suffix])
        elif path == "/logs.txt":
            return self.send(200, world.log["text"].encode(), TYPES[".txt"])
        elif path in ("/api/state", "/api/library", "/api/config", "/api/log"):
            if not self.api():
                self.send(200, getattr(world, path.rsplit("/", 1)[1]))
            return
        self.send(404, {"error": "not found"})

    def write(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        if self.path == "/login":
            if parse_qs(body).get("pin") == [PIN]:
                return self.send(303, b"", TYPES[".txt"], {"Location": "/settings"})
            return self.login_page(401, "Wrong PIN.")
        if self.headers.get("Content-Type") != "application/json":
            return self.send(415, {"error": "send application/json"})
        if self.api():
            return
        data = json.loads(body or "{}")
        world.requests.append([self.command, self.path, data])
        self.send(*world.act(self.path, data))

    do_POST = write
    do_PUT = write


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--port", type=int, default=8700)
    args = parser.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    server.daemon_threads = True
    print(f"http://127.0.0.1:{args.port}/settings", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
