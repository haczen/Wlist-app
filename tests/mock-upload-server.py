"""Upload-folder picker fixture, separate from the existing browser regression.

Usage: python tests/mock-upload-server.py <fixtures-dir> [port=8788]
Only test data is accepted: PUT payloads are hashed and discarded, never stored.
"""
import hashlib
import importlib.util
import os
import re
import sys
from http.server import ThreadingHTTPServer
from urllib.parse import unquote, urlparse

if len(sys.argv) < 2:
    sys.exit(__doc__)
if len(sys.argv) < 3:
    sys.argv.append("8788")
spec = importlib.util.spec_from_file_location("browser_mock", os.path.join(os.path.dirname(__file__), "mock-wlist-server.py"))
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)
base.LOG = os.path.join(os.path.dirname(base.FIXTURE_DIR.rstrip("/\\")), "requests-upload.jsonl")


def folder(id, name, parent, path, upload, children=None, public=True):
    return {"id": id, "name": name, "parentId": parent, "storageId": 1,
            "storagePath": path, "mode": "normal", "isPublic": public,
            "guestUpload": upload, "children": children or []}


UPLOAD_TREE = [
    folder(10, "资源存储", None, "资源存储", True, [
        folder(11, "逆向", 10, "资源存储/逆向", False, [
            folder(12, "深层", 11, "资源存储/逆向/深层", False, public=False)
        ], public=False),
        folder(15, "只读子目录", 10, "资源存储/只读", False),
    ]),
    folder(20, "只读父目录", None, "只读父目录", False, [
        folder(21, "可上传子目录", 20, "只读父目录/可上传子目录", True)
    ]),
    folder(30, "完全只读", None, "完全只读", False),
]
ORIGINAL_TREE = list(base.TREE)
base.TREE = ORIGINAL_TREE + UPLOAD_TREE
VARIANTS = {
    "full": ORIGINAL_TREE + UPLOAD_TREE,
    "reduced": ORIGINAL_TREE + [folder(10, "资源存储", None, "资源存储", True)],
    "readonly": [folder(30, "完全只读", None, "完全只读", False)],
}


class Handler(base.Handler):
    def do_GET(self, head=False):
        path = urlparse(self.path).path
        if path.startswith("/__test/folders/"):
            variant = path.rsplit("/", 1)[-1]
            if variant not in VARIANTS:
                return self.reply_json({"error": "unknown fixture"}, 404)
            base.TREE = VARIANTS[variant]
            return self.reply_json({"fixture": variant})
        return super().do_GET(head)

    def do_PUT(self):
        path = unquote(urlparse(self.path).path)
        match = re.fullmatch(r"/api/files/1/(.+)", path)
        if not match:
            return self.reply_json({"error": "test upload target not allowed"}, 403)
        key = match.group(1)
        allowed = ("资源存储/", "只读父目录/可上传子目录/")
        if not key.startswith(allowed) or "/只读/" in key:
            return self.reply_json({"error": "read-only test target"}, 403)
        size = int(self.headers.get("Content-Length", "0"))
        if size > 1024 * 1024:
            return self.reply_json({"error": "test payload too large"}, 413)
        data = self.rfile.read(size)
        reply = b'{"success": true}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(reply)))
        self.end_headers()
        self.wfile.write(reply)
        self.record(200, key=key, size=len(data), sha256=hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    if not os.path.isdir(base.FIXTURE_DIR):
        sys.exit("Fixture directory does not exist")
    print("upload mock on 127.0.0.1:%d, log %s" % (base.PORT, base.LOG), flush=True)
    ThreadingHTTPServer(("127.0.0.1", base.PORT), Handler).serve_forever()
