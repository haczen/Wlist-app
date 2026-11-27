"""Stand-in for the WList site, so the app's file browser can be exercised without real data.

Serves a fixed folder tree (a bucket folder with sub-directories, a bucket that cannot mint
presigned links, a bucket whose presigned links point at a closed port, and a pooled folder)
from files made by make-fixtures.py, on the routes the app uses:

  GET /api/folders
  GET /api/files/<storage>/<key>?action=list | download[&inline=1] | signed-url&disposition=...
  GET /api/pool?folderId=<id>
  GET /api/pool/<fileId>?inline=1 | download=1

Range requests are honoured on every file route. Each request is appended to
<fixtures>/../requests.jsonl so a test can assert on the routes the app really took.

Usage: python tests/mock-wlist-server.py <fixtures-dir> [port]
"""
import json
import os
import re
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, quote, unquote, urlparse

FIXTURE_DIR = sys.argv[1]
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 8787
LOG = os.path.join(os.path.dirname(FIXTURE_DIR.rstrip("/\\")), "requests.jsonl")

JPEG, PNG, MP4, PDF = "image/jpeg", "image/png", "video/mp4", "application/pdf"
TEXT, OCTET, MP3 = "text/plain", "application/octet-stream", "audio/mpeg"

# storage id -> {storage-relative key: (fixture file, content type)}
STORAGES = {
    1: {  # mints presigned links that work
        "相册/封面 图 (1).jpg": ("photo-exif.jpg", JPEG),
        "相册/截图.png": ("screenshot.png", PNG),
        "相册/度假 视频.mp4": ("video-a.mp4", MP4),
        "相册/长 视频.mp4": ("video-b.mp4", MP4),
        "相册/歌.mp3": ("song.mp3", MP3),
        "相册/手册.pdf": ("manual.pdf", PDF),
        "相册/说明.md": ("notes-utf8.md", "text/markdown"),
        "相册/旧编码.txt": ("notes-gbk.txt", TEXT),
        "相册/很长的文本.txt": ("long.txt", TEXT),
        "相册/备注.weird": ("plain.weird", OCTET),
        "相册/数据.bin": ("binary.bin", OCTET),
        "相册/表格.csv": ("table.csv", "text/csv"),
        "相册/大文件.bin": ("big.bin", OCTET),
        "相册/2024 春节/合影.jpg": ("small.jpg", JPEG),
        "相册/2024 春节/日志.txt": ("notes-utf8.md", TEXT),
        "相册/空目录/": None,
        "相册/逆向/内部 文件.txt": ("notes-gbk.txt", TEXT),
    },
    2: {  # cannot mint presigned links at all
        "文档/合同.pdf": ("manual.pdf", PDF),
        "文档/名单.xlsx": ("table.csv", OCTET),
        "文档/视频 无直链.mp4": ("video-a.mp4", MP4),
        "文档/音频 无直链.mp3": ("song.mp3", MP3),
    },
    7: {  # presigned links point at a closed port, so every direct attempt has to fall back
        "直链不可用/测试.txt": ("notes-utf8.md", TEXT),
        "直链不可用/回退 视频.mp4": ("video-a.mp4", MP4),
        "直链不可用/回退 音频.mp3": ("song.mp3", MP3),
    },
    8: {  # same dead links, used to watch a download fall back before anything writes the bucket off
        "直链不可用B/B 测试.txt": ("notes-utf8.md", TEXT),
        "直链不可用B/B 视频.mp4": ("video-a.mp4", MP4),
    },
}
STORAGE_NAMES = {1: "bucket-a", 2: "bucket-b", 3: "bucket-c", 7: "bucket-dead", 8: "bucket-dead-2"}
SIGNED_TARGET = {1: "http://10.0.2.2:%d/direct" % PORT, 7: "http://127.0.0.1:9/direct", 8: "http://127.0.0.1:9/direct"}
# Served far slower than the link (about 16 s for the 48 MB file), so a download can be cancelled midway.
SLOW_BYTES_PER_SECOND = {"big.bin": 3 * 1024 * 1024}

# Mirrors the nodes /api/folders really returns, including one folder nested below another.
TREE = [
    {"id": 1, "name": "相册", "parentId": None, "storageId": 1, "storagePath": "相册", "isPublic": True,
     "mode": "normal", "guestUpload": False, "createdAt": "2026-11-01 09:00:00", "children": [
        {"id": 2, "name": "逆向", "parentId": 1, "storageId": 1, "storagePath": "相册/逆向", "isPublic": True,
         "mode": "normal", "guestUpload": False, "createdAt": "2026-11-01 09:05:00", "children": []},
     ]},
    {"id": 3, "name": "文档", "parentId": None, "storageId": 2, "storagePath": "文档", "isPublic": True,
     "mode": "normal", "guestUpload": False, "createdAt": "2026-11-02 09:00:00", "children": []},
    {"id": 6, "name": "直链不可用", "parentId": None, "storageId": 7, "storagePath": "直链不可用", "isPublic": True,
     "mode": "normal", "guestUpload": False, "createdAt": "2026-11-03 09:00:00", "children": []},
    {"id": 8, "name": "直链不可用B", "parentId": None, "storageId": 8, "storagePath": "直链不可用B", "isPublic": True,
     "mode": "normal", "guestUpload": False, "createdAt": "2026-11-04 09:00:00", "children": []},
    {"id": 4, "name": "传输盘", "parentId": None, "storageId": 3, "storagePath": "传输盘", "isPublic": True,
     "mode": "pool", "guestUpload": True, "poolMembers": [], "createdAt": "2026-11-10 01:35:07", "children": []},
]

POOL = {
    "11111111-aaaa-4bbb-8ccc-000000000001": {
        "name": "演示 视频.mp4", "file": "video-b.mp4", "type": MP4, "chunks": 2, "createdAt": "2026-11-24 21:00:00",
        "buckets": [{"name": "R2", "count": 1}, {"name": "B2", "count": 1}]},
    "22222222-aaaa-4bbb-8ccc-000000000002": {
        "name": "聚合 说明.txt", "file": "notes-utf8.md", "type": TEXT, "chunks": 1, "createdAt": "2026-11-24 20:30:00",
        "buckets": [{"name": "R2", "count": 1}]},
    "33333333-aaaa-4bbb-8ccc-000000000003": {
        "name": "聚合 图片.jpg", "file": "small.jpg", "type": JPEG, "chunks": 3, "createdAt": "2026-11-23 12:00:00",
        "buckets": [{"name": "R2", "count": 1}, {"name": "B2", "count": 1}, {"name": "Telegram", "count": 1}]},
}


def fixture(name):
    return os.path.join(FIXTURE_DIR, name)


def listing(storage, path):
    prefix = "" if not path else path.rstrip("/") + "/"
    directories, files = {}, {}
    for key in STORAGES.get(storage, {}):
        if prefix and not key.startswith(prefix):
            continue
        rest = key[len(prefix):]
        if not rest:
            continue
        if "/" in rest:
            directories[prefix + rest.split("/")[0] + "/"] = True
        else:
            files[rest] = key
    objects = [{"key": key, "name": key.rstrip("/").split("/")[-1], "size": 0, "lastModified": "",
                "isDirectory": True} for key in sorted(directories)]
    for name, key in sorted(files.items()):
        objects.append({"key": key, "name": name, "size": os.path.getsize(fixture(STORAGES[storage][key][0])),
                        "lastModified": "2026-11-20T08:30:00.000Z", "isDirectory": False, "etag": "d41d8cd9"})
    # As the site's S3 client does: directories are both CommonPrefixes and zero-size directory objects.
    return {"storage": {"id": storage, "name": STORAGE_NAMES.get(storage, "?")}, "path": path,
            "objects": objects, "prefixes": sorted(directories), "isTruncated": False}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def record(self, status, **extra):
        entry = {"t": round(time.time(), 3), "method": self.command, "path": unquote(self.path),
                 "range": self.headers.get("Range"), "status": status}
        entry.update(extra)
        with open(LOG, "a", encoding="utf-8") as handle:
            handle.write(json.dumps(entry, ensure_ascii=False) + "\n")
        print("%s %s -> %s %s" % (self.command, entry["path"], status, extra.get("bytes", "")), flush=True)

    def reply_json(self, body, status=200):
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        self.record(status, bytes=len(data))

    def send_file(self, real_path, content_type, disposition=None, throttle=0):
        size = os.path.getsize(real_path)
        start, end, status = 0, size - 1, 200
        match = re.match(r"^bytes=(\d*)-(\d*)$", self.headers.get("Range") or "")
        if match:
            if match.group(1) == "":
                start, end = max(0, size - int(match.group(2))), size - 1
            else:
                start = int(match.group(1))
                end = min(int(match.group(2)), size - 1) if match.group(2) else size - 1
            status = 206
        length = max(0, end - start + 1)
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if status == 206:
            self.send_header("Content-Range", "bytes %d-%d/%d" % (start, end, size))
        if disposition:
            self.send_header("Content-Disposition", disposition)
        self.end_headers()
        sent = 0
        try:
            with open(real_path, "rb") as handle:
                handle.seek(start)
                while sent < length:
                    data = handle.read(min(256 * 1024, length - sent))
                    if not data:
                        break
                    self.wfile.write(data)
                    sent += len(data)
                    if throttle:
                        time.sleep(len(data) / throttle)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass
        self.record(status, bytes=sent, file=os.path.basename(real_path))

    def do_HEAD(self):
        self.do_GET(head=True)

    def do_GET(self, head=False):
        url = urlparse(self.path)
        path = unquote(url.path)
        query = parse_qs(url.query)

        if path == "/api/folders":
            return self.reply_json({"folders": TREE})
        if path == "/api/me":
            return self.reply_json({"user": None}, 401)

        pool_item = re.match(r"^/api/pool/([^/]+)$", path)
        if pool_item:
            item = POOL.get(pool_item.group(1))
            if not item:
                return self.reply_json({"error": "文件不存在"}, 404)
            inline = query.get("inline") == ["1"]
            if not inline and query.get("download") != ["1"]:
                return self.reply_json({"file": {"id": pool_item.group(1), "name": item["name"],
                                                 "size": os.path.getsize(fixture(item["file"]))}})
            mode = "inline" if inline else "attachment"
            return self.send_file(fixture(item["file"]), item["type"],
                                  "%s; filename*=UTF-8''%s" % (mode, quote(item["name"])))
        if path == "/api/pool":
            files = []
            for file_id, item in POOL.items():
                files.append({"id": file_id, "name": item["name"], "size": os.path.getsize(fixture(item["file"])),
                              "chunks": item["chunks"], "createdAt": item["createdAt"], "buckets": item["buckets"],
                              "mine": False})
            return self.reply_json({"files": files})

        direct = re.match(r"^/direct/(\d+)/(.+)$", path)
        if direct:
            entry = STORAGES.get(int(direct.group(1)), {}).get(direct.group(2))
            if not entry:
                return self.reply_json({"error": "NoSuchKey"}, 404)
            return self.send_file(fixture(entry[0]), entry[1], throttle=SLOW_BYTES_PER_SECOND.get(entry[0], 0))

        files_route = re.match(r"^/api/files/(\d+)/?(.*)$", path)
        if files_route:
            storage, key = int(files_route.group(1)), files_route.group(2)
            action = (query.get("action") or [""])[0]
            if action == "list":
                return self.reply_json(listing(storage, key))
            entry = STORAGES.get(storage, {}).get(key)
            if not entry:
                return self.reply_json({"error": "没有浏览权限"}, 404)
            if action == "signed-url":
                if storage not in SIGNED_TARGET:
                    return self.reply_json({"error": "getSignedUrl is not a function"}, 500)
                return self.reply_json({"url": "%s/%d/%s?X-Amz-Signature=mock" % (SIGNED_TARGET[storage], storage, quote(key))})
            if action == "download":
                inline = query.get("inline") == ["1"]
                return self.send_file(fixture(entry[0]), entry[1], "%s; filename*=UTF-8''%s" % (
                    "inline" if inline else "attachment", quote(key.split("/")[-1])),
                    throttle=SLOW_BYTES_PER_SECOND.get(entry[0], 0))
            return self.reply_json({"error": "Unknown action"}, 400)

        return self.reply_json({"error": "Not found"}, 404)


if __name__ == "__main__":
    if len(sys.argv) < 2 or not os.path.isdir(FIXTURE_DIR):
        sys.exit(__doc__)
    if os.path.exists(LOG):
        os.remove(LOG)
    print("mock WList on http://0.0.0.0:%d (device alias 10.0.2.2:%d), log %s" % (PORT, PORT, LOG), flush=True)
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
