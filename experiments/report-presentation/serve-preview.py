"""Serve the fixed presentation and its captured API responses on loopback."""

import argparse
from hashlib import sha256
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
from urllib.parse import parse_qs, quote, urlsplit

ROOT = Path(__file__).resolve().parent
DASHBOARD = ROOT / "presentation-dashboard"
REPORT = "/api/reports/facility/2026-11-11"
PAGE = "/presentation-dashboard/"


def responses():
    files = {
        PAGE: (DASHBOARD / "index.html", "text/html; charset=utf-8"),
        PAGE + "board.css": (DASHBOARD / "board.css", "text/css; charset=utf-8"),
        PAGE + "board.js": (DASHBOARD / "board.js", "text/javascript; charset=utf-8"),
    }
    photos = {path.stem: path for path in (DASHBOARD / "photos").glob("*.jpg")}
    files.update({PAGE + f"photos/{student}.jpg": (path, "image/jpeg") for student, path in photos.items()})
    revisions = {}
    for revision in ("1", "2"):
        path = ROOT / "fixtures" / f"revision-{revision}.json"
        revisions[revision] = (path, "application/json; charset=utf-8")
        report = json.loads(path.read_text(encoding="utf-8"))["report"]
        students = {(row["reportId"], row["revision"]): row["facts"]["studentId"] for row in report["reports"]}
        for item in report["evidenceAvailability"]:
            if item["status"] != "available":
                continue
            report_id, report_revision = item["reportId"], item["reportRevision"]
            student = students[(report_id, report_revision)]
            image = photos[student]
            if sha256(image.read_bytes()).hexdigest() != item["contentHash"]:
                raise ValueError(f"Selected photo hash mismatch for {student}")
            suffix = "/".join(quote(str(part), safe="") for part in
                              (student, report_id, "revisions", report_revision, "evidence", item["evidenceId"]))
            files[f"{REPORT}/students/{suffix}"] = (image, "image/jpeg")
    return files, revisions


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=39735)
    args = parser.parse_args()
    files, revisions = responses()

    class Preview(BaseHTTPRequestHandler):
        def do_GET(self):
            url = urlsplit(self.path)
            if url.path in ("/", PAGE.rstrip("/")) and not url.query:
                self.send_response(HTTPStatus.FOUND)
                self.send_header("Location", PAGE)
                self.end_headers()
                return
            if url.path == REPORT:
                query = parse_qs(url.query, keep_blank_values=True)
                requested = query.get("facilityRevision", [])
                entry = revisions.get(requested[0]) if len(query) == 1 and len(requested) == 1 else None
            else:
                entry = files.get(url.path) if not url.query else None
            if entry is None:
                self.send_error(HTTPStatus.NOT_FOUND)
                return
            path, content_type = entry
            body = path.read_bytes()
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

    with ThreadingHTTPServer(("127.0.0.1", args.port), Preview) as server:
        print(f"Fixture preview: http://127.0.0.1:{server.server_port}{PAGE}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
