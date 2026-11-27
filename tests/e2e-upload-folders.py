"""Drive the upload-folder picker on an emulator, never on a real phone.

Start mock-upload-server.py on port 8788, install the APK, then run:
    python tests/e2e-upload-folders.py [--serial emulator-5554]
This clears only the emulator app's test data (through the browser test helpers).
"""
import hashlib
import importlib.util
import io
import json
import os
import sys
import time
import urllib.request

from PIL import Image

spec = importlib.util.spec_from_file_location("browser_e2e", os.path.join(os.path.dirname(__file__), "e2e-browser.py"))
b = importlib.util.module_from_spec(spec)
spec.loader.exec_module(b)
if not b.SERIAL.startswith("emulator-"):
    sys.exit("Refusing to clear test data on a non-emulator device")
b.SERVER = "http://10.0.2.2:8788"
b.MOCK_LOG = os.path.join(b.MOCK_ROOT, "requests-upload.jsonl")
b.SHOTS = os.path.join(os.path.dirname(b.SHOTS), "e2e-upload-folders")
os.makedirs(b.SHOTS, exist_ok=True)


def require(name, condition):
    b.check(name, bool(condition))
    if not condition:
        raise AssertionError(name)


def tap(label):
    require("tap " + label, b.tap_label(label))
    time.sleep(0.8)  # let any dialog that opens settle before the next assertion


def find_scrolled(label):
    # Browser helpers use portrait coordinates; rotation needs the current rendered dimensions.
    with Image.open(io.BytesIO(b.adb("exec-out", "screencap", "-p"))) as image:
        width, height = image.size
    x = width // 2
    for start, end in ((0.8, 0.3), (0.35, 0.85)):
        for _ in range(8):
            node = b.wait(label=label, timeout=3)
            if node:
                return node
            b.shell("input swipe %d %d %d %d 250" % (x, int(height * start), x, int(height * end)))
    return None


def prefs_target():
    """Reads the persisted upload target id directly, independent of screen orientation."""
    import xml.etree.ElementTree as E
    raw = b.adb("shell", "run-as", b.PACKAGE, "cat", "shared_prefs/wlist_mobile.xml", check=False)
    try:
        root = E.fromstring(raw)
    except Exception:
        return -1
    for node in root:
        if node.get("name") == "upload_folder_id":
            return int(node.get("value", "-1"))
    return -1


def home_target(path, timeout=60):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if find_scrolled("上传目录：" + path):
            return True
        time.sleep(0.5)
    return False


def wait_for_folders():
    """After rotation or restart the Activity re-fetches folders asynchronously; wait for them."""
    return b.wait(label="更换目录", timeout=60) is not None


def picker():
    require("open upload folder picker", b.open_row("更换目录"))
    time.sleep(1.0)
    require("picker starts at roots", b.wait(label="选择上传目录") is not None)


def restart():
    b.shell("am force-stop " + b.PACKAGE)
    b.shell("am start -n " + b.PACKAGE + "/.MainActivity")
    require("restored guest connection", b.wait(contains="已连接 · 公开目录", timeout=60) is not None)


def variant(name):
    with urllib.request.urlopen("http://127.0.0.1:8788/__test/folders/" + name, timeout=10) as response:
        require("set fixture " + name, response.status == 200)


def run():
    started = time.time()
    original_auto = b.shell("settings get system accelerometer_rotation").strip()
    original_rotation = b.shell("settings get system user_rotation").strip()
    variant("full")
    try:
        b.prepare()
        b.connect_as_guest()
        require("default pooled target preserved", home_target("传输盘"))
        picker()
        tree = b.nodes()
        texts = [node["text"] for node in tree]
        require("roots include upload parent and navigation-only parent", "资源存储 · 进入子目录" in texts and "只读父目录 · 进入子目录" in texts)
        require("children not flattened into roots", "逆向" not in texts and "可上传子目录" not in texts and not any(" / " in value for value in texts))
        require("fully read-only branch excluded", "完全只读" not in texts)
        b.shot("01-roots")
        tap("资源存储 · 进入子目录")
        require("parent offers current folder and its immediate children", b.wait(label="使用此目录") is not None and b.visible(label="逆向 · 进入子目录"))
        require("read-only child is not selectable", not b.visible(label="只读子目录"))
        b.shot("02-parent")
        tap("取消")
        require("cancel keeps previous target", home_target("传输盘"))

        picker()
        tap("资源存储 · 进入子目录")
        tap("使用此目录")
        require("parent itself can be selected", home_target("资源存储"))
        picker()
        tap("只读父目录 · 进入子目录")
        require("navigation-only parent cannot be selected", b.wait(label="可上传子目录") is not None and not b.visible(label="使用此目录"))
        b.shot("03-navigation-only")
        tap("可上传子目录")
        require("uploadable child below read-only parent is reachable", home_target("只读父目录 / 可上传子目录"))

        picker()
        tap("资源存储 · 进入子目录")
        tap("逆向 · 进入子目录")
        require("inherited guest permission preserved", b.wait(label="使用此目录") is not None)
        tap("上一级")
        require("up returns to immediate parent", b.wait(label="上传到：资源存储") is not None)
        tap("逆向 · 进入子目录")
        tap("深层")
        target = "资源存储 / 逆向 / 深层"
        require("deep child can be selected", home_target(target))
        b.shot("04-deep-target")
        b.shell("settings put system accelerometer_rotation 0; settings put system user_rotation 1")
        require("target survives rotation in prefs", prefs_target() == 12)
        b.shot("05-landscape")
        b.shell("settings put system user_rotation 0")
        time.sleep(2)
        restart()
        require("target survives process restart", home_target(target))

        require("open browser with chosen upload target", b.open_row("浏览此目录的文件 · 预览 / 保存到手机"))
        require("browser opens", b.wait(label="切换目录", timeout=40) is not None)
        tap("切换目录")
        tap("文档")
        require("browser can visit a different folder", b.wait(label="合同.pdf", timeout=40) is not None)
        b.shell("input keyevent KEYCODE_BACK")
        time.sleep(1.5)
        require("browser return keeps upload target", home_target(target))
        restart()
        require("browser visit does not change persisted upload target", home_target(target))

        payload = "upload-folder-e2e"
        mark = os.path.getsize(b.MOCK_LOG) if os.path.exists(b.MOCK_LOG) else 0
        b.shell("am start -n %s/.MainActivity -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT '%s'" % (b.PACKAGE, payload))
        tap("保存为文本")
        deadline = time.time() + 35
        upload = None
        while time.time() < deadline:
            upload = next((node for node in b.nodes() if node["class"].endswith("Button") and node["text"].startswith("上传 1 个文件")), None)
            if upload:
                break
            b.shell("input swipe 540 1800 540 700 250")
        require("upload button enabled for selected descendant", upload is not None and upload["enabled"])
        b.tap(upload)
        deadline = time.time() + 45
        seen = []
        while time.time() < deadline:
            with open(b.MOCK_LOG, encoding="utf-8") as handle:
                handle.seek(mark)
                seen = [json.loads(line) for line in handle if line.strip()]
            if any(row.get("method") == "PUT" for row in seen):
                break
            time.sleep(0.3)
        puts = [row for row in seen if row.get("method") == "PUT"]
        require("upload sent to exact nested storage path", len(puts) == 1 and puts[0]["key"].startswith("资源存储/逆向/深层/"))
        require("uploaded text bytes are correct", puts[0]["sha256"] == hashlib.sha256(payload.encode()).hexdigest())
        require("upload completes in app", b.wait(contains="已完成", timeout=30) is not None)
        b.shot("06-upload-complete")

        variant("reduced")
        restart()
        require("removed saved target falls back to valid upload directory", home_target("传输盘"))
        variant("readonly")
        restart()
        require("no eligible target disables upload", b.find_scrolled("暂无可用目录") is not None and not b.wait(label="暂无可用目录")["enabled"])
        b.shot("07-no-target")
        crash = b.adb("logcat", "-d", "-b", "crash", check=False).decode("utf-8", "replace")
        require("no application crash", b.PACKAGE not in crash)
    finally:
        variant("full")
        b.shell("settings put system accelerometer_rotation %s; settings put system user_rotation %s" % (original_auto, original_rotation))
    failed = [name for name, ok, _ in b.results if not ok]
    print("\n%d checks, %d failed, %.0f s" % (len(b.results), len(failed), time.time() - started), flush=True)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(run())
