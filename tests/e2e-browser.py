"""Drives the installed WList app on an emulator against mock-wlist-server.py.

Walks the file browser the way a finger would (guest login, browse, every preview kind,
downloads, navigation, the pooled folder), screenshots each stop into build/e2e/ and checks
what the app actually requested against the mock's request log.

Setup first: emulator running with the debug APK installed, mock server started with
    python tests/mock-wlist-server.py <fixtures> 8787
Usage:
    python tests/e2e-browser.py [--serial emulator-5554] [--keep-data]
"""
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ADB = os.environ.get("ADB", "adb")
SERIAL = "emulator-5554"
KEEP_DATA = "--keep-data" in sys.argv
if "--serial" in sys.argv:
    SERIAL = sys.argv[sys.argv.index("--serial") + 1]

MOCK_ROOT = os.path.join(os.environ.get("TEMP", "/tmp"), "wlist-mock")
FIXTURES = os.path.join(MOCK_ROOT, "files")
MOCK_LOG = os.path.join(MOCK_ROOT, "requests.jsonl")
SHOTS = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "build", "e2e")
PACKAGE = "com.wlist.mobile"
SERVER = "http://10.0.2.2:8787"

results = []


def adb(*args, check=True, timeout=90):
    process = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, timeout=timeout)
    if check and process.returncode != 0:
        raise RuntimeError("adb %s failed: %s" % (" ".join(args[:3]), process.stderr.decode("utf-8", "replace")))
    return process.stdout


def shell(command):
    return adb("shell", command).decode("utf-8", "replace").replace("\r", "")


def nodes():
    """The current accessibility tree, or an empty list when the screen is too busy to dump."""
    try:
        adb("shell", "rm -f /sdcard/wlist-ui.xml", check=False)
        adb("shell", "uiautomator", "dump", "/sdcard/wlist-ui.xml", check=False, timeout=60)
        raw = adb("exec-out", "cat", "/sdcard/wlist-ui.xml", check=False)
        if not raw.strip():
            return []
        root = ET.fromstring(raw.decode("utf-8", "replace"))
    except (subprocess.TimeoutExpired, ET.ParseError, RuntimeError):
        return []
    found = []
    for node in root.iter("node"):
        numbers = [int(value) for value in re.findall(r"\d+", node.get("bounds", ""))]
        if len(numbers) != 4 or numbers[2] <= numbers[0]:
            continue
        found.append({
            "text": node.get("text", ""),
            "desc": node.get("content-desc", ""),
            "class": node.get("class", ""),
            "enabled": node.get("enabled") == "true",
            "center": ((numbers[0] + numbers[2]) // 2, (numbers[1] + numbers[3]) // 2),
        })
    return found


def matches(node, label=None, contains=None, clazz=None):
    if clazz and not node["class"].endswith(clazz):
        return False
    if label is None and contains is None:
        return True
    for value in (node["text"], node["desc"]):
        if label is not None and value == label:
            return True
        if contains is not None and contains in value:
            return True
    return False


def wait(label=None, contains=None, clazz=None, timeout=25):
    deadline = time.time() + timeout
    while time.time() < deadline:
        for node in nodes():
            if matches(node, label, contains, clazz):
                return node
        time.sleep(0.6)
    return None


def gone(label, timeout=20):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if not any(matches(node, label=label) for node in nodes()):
            return True
        time.sleep(0.6)
    return False


def tap(node):
    adb("shell", "input", "tap", str(node["center"][0]), str(node["center"][1]))


def tap_label(label, timeout=25):
    node = wait(label=label, timeout=timeout)
    if node is None:
        return False
    tap(node)
    return True


def find_scrolled(label):
    """Finds a list row, scrolling the file list until the row is on screen.

    Rows below the fold are absent from the accessibility dump, so they cannot be tapped blind:
    look, then swipe up (six times at most), then swipe back to the top and look again."""
    for start, end in (((540, 1900), (540, 600)), ((540, 700), (540, 2000))):
        for attempt in range(6):
            node = wait(label=label, timeout=3)
            if node is not None:
                return node
            adb("shell", "input", "swipe", str(start[0]), str(start[1]), str(end[0]), str(end[1]), "250")
            time.sleep(0.8)
    return None


def open_row(label):
    node = find_scrolled(label)
    if node is None:
        return False
    tap(node)
    return True


def visible(label=None, contains=None):
    return any(matches(node, label, contains) for node in nodes())


def browser_dialogs():
    """How many windows the browser owns beyond its page: a dialog shows up as a second one.
    Unlike a uiautomator dump this works while a progress bar keeps the screen busy."""
    listing = adb("shell",
                  "dumpsys window windows | grep -E 'Window #[0-9]+ Window\\{' | grep -c 'com.wlist.mobile/com.wlist.mobile.FileBrowserActivity'",
                  check=False).decode("utf-8", "replace")
    return max(0, int(listing.strip() or 0) - 1)


def until(predicate, timeout=20):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if predicate():
            return True
        time.sleep(0.6)
    return False


def shot(name):
    os.makedirs(SHOTS, exist_ok=True)
    target = os.path.join(SHOTS, name + ".png")
    with open(target, "wb") as handle:
        handle.write(adb("exec-out", "screencap", "-p"))


def check(name, ok, detail=""):
    results.append((name, bool(ok), detail))
    print("%s  %s%s" % ("PASS" if ok else "FAIL", name, "  <- " + detail if detail and not ok else ""), flush=True)


def foreground():
    resumed = shell("dumpsys activity activities | grep -E 'ResumedActivity' | head -3")
    return resumed.strip()


def requests(since):
    """Mock requests logged after index {@code since}, as (path, range, status, bytes) tuples."""
    if not os.path.exists(MOCK_LOG):
        return since, []
    with open(MOCK_LOG, encoding="utf-8") as handle:
        lines = handle.read().splitlines()
    parsed = []
    for line in lines[since:]:
        entry = json.loads(line)
        parsed.append((entry["path"], entry.get("range") or "", entry["status"], entry.get("bytes", 0)))
    return len(lines), parsed


def device_sha256(path):
    data = adb("exec-out", "cat '%s'" % path, check=False)
    return hashlib.sha256(data).hexdigest() if data else None


def fixture_sha256(name):
    with open(os.path.join(FIXTURES, name), "rb") as handle:
        return hashlib.sha256(handle.read()).hexdigest()


def close_dialog():
    """Dismisses whatever dialog is up and waits until it has really gone, so the next tap is not swallowed."""
    for label in ("关闭", "取消", "完成"):
        if tap_label(label, timeout=1):
            return gone(label, timeout=10)
    return False


def settle():
    """Waits out a dialog that is still animating away. Taps sent during that window are dropped."""
    deadline = time.time() + 12
    while time.time() < deadline:
        if not any(matches(node, label=label) for label in ("关闭", "取消", "完成", "已保存到手机") for node in nodes()):
            return True
        time.sleep(0.5)
    return False


def prepare():
    if not KEEP_DATA:
        shell("pm clear %s" % PACKAGE)
    shell("rm -rf /sdcard/Download/WList")
    for ime in shell("ime list -s").split():
        shell("ime disable %s" % ime)
    shell("logcat -c")
    shell("am start -n %s/.MainActivity" % PACKAGE)
    time.sleep(2)
    for text in ("Allow", "允许", "While using the app"):
        if tap_label(text, timeout=1):
            break
    check("launcher form shown", wait(contains="连接你的 WList", timeout=40) is not None)


def connect_as_guest():
    field = wait(clazz="EditText")
    if field is None:
        check("guest connect", False, "no address field")
        return False
    tap(field)
    shell("input text '%s'" % SERVER)
    time.sleep(0.5)
    tap_label("公开目录")
    connected = wait(contains="已连接 · 公开目录", timeout=45)
    check("connected to mock as guest", connected is not None, foreground())
    browse = wait(label="浏览", timeout=15)
    check("top-bar 浏览 is enabled", browse is not None and browse["enabled"])
    card = wait(contains="浏览此目录的文件", timeout=10)
    check("card browse button is enabled", card is not None and card["enabled"])
    shot("01-home")


def browse_and_previews():
    # For a guest the upload target can only be the public pooled folder, so that is where the browser lands.
    tap_label("浏览")
    check("browser opened on the upload folder", wait(label="演示 视频.mp4", timeout=40) is not None)
    check("pooled root has no fake sub-folder in its header", visible(label="传输盘"), "")
    check("pooled root summary", visible(contains="聚合盘 · 3 项 · "), "")
    shot("02a-pool-root")

    tap_label("切换目录")
    tap_label("相册")
    check("bucket folder lists its files", wait(label="封面 图 (1).jpg", timeout=40) is not None)
    check("folder summary line", visible(contains="项 · "))
    check("bucket root has no fake sub-folder in its header", visible(label="相册"))
    shot("02-list")

    mark = requests(0)[0]
    open_row("封面 图 (1).jpg")
    check("image dialog opens", wait(label="保存", timeout=30) is not None)
    time.sleep(0.8)
    shot("03-image-exif")
    _, seen = requests(mark)
    check("image preview goes through the inline route",
          any("封面 图 (1).jpg" in path and "inline=1" in path and status == 200 for path, _, status, _ in seen),
          str(seen))
    close_dialog()

    open_row("截图.png")
    check("oversized png dialog opens", wait(label="保存", timeout=30) is not None)
    shot("04-image-png")
    close_dialog()

    for name, needle in (("说明.md", "这是一段 **中文** 文本"), ("旧编码.txt", "GBK 编码"),
                         ("备注.weird", "unknown extension")):
        open_row(name)
        check("text preview shows %s" % name, wait(contains=needle, timeout=30) is not None)
        if name == "说明.md":
            shot("05-text")
        close_dialog()

    open_row("很长的文本.txt")
    check("long text is cut with a notice in its title", wait(contains="仅显示开头部分", timeout=30) is not None)
    close_dialog()

    open_row("数据.bin")
    check("unknown binary offers a save instead of a preview", wait(contains="可以保存到手机后", timeout=30) is not None)
    shot("06-unsupported")
    close_dialog()
    open_row("表格.csv")
    check("binary content behind a text extension is refused", wait(contains="不是纯文本", timeout=30) is not None)
    close_dialog()

    open_row("手册.pdf")
    check("pdf dialog renders its pages", wait(contains="显示前 3 页", timeout=40) is not None)
    time.sleep(0.8)
    shot("07-pdf")
    close_dialog()

    mark = requests(0)[0]
    open_row("度假 视频.mp4")
    time.sleep(6)
    shot("08-video")
    _, seen = requests(mark)
    check("video starts on the presigned link",
          any("/direct/1/相册/度假 视频.mp4" in path and status in (200, 206) for path, _, status, _ in seen), str(seen))
    check("video dialog is up", visible(label="关闭"))
    close_dialog()

    open_row("歌.mp3")
    check("audio reports playing", wait(contains="正在播放", timeout=40) is not None)
    shot("09-audio")
    if tap_label("暂停"):
        check("audio pause is reflected", wait(label="已暂停", timeout=10) is not None)
    close_dialog()


def navigation():
    open_row("2024 春节")
    check("sub-folder lists its files", wait(label="合影.jpg", timeout=30) is not None)
    check("breadcrumb shows the sub-folder", visible(contains="相册 › 2024 春节"))
    shot("10-subfolder")
    tap_label("上一级")
    check("back to the folder root", wait(label="封面 图 (1).jpg", timeout=30) is not None)
    open_row("空目录")
    check("empty folder says so", wait(contains="这个目录是空的", timeout=30) is not None)
    tap_label("上一级")
    wait(label="封面 图 (1).jpg", timeout=30)
    open_row("逆向")
    check("a nested folder is reached by walking into its parent",
          wait(label="内部 文件.txt", timeout=30) is not None and visible(contains="相册 › 逆向"))
    shot("10a-nested-folder")
    tap_label("上一级")
    wait(label="封面 图 (1).jpg", timeout=30)
    tap_label("上一级")
    check("up from the root opens the folder picker", wait(label="选择目录", timeout=15) is not None)
    check("the picker offers only top-level folders",
          visible(label="相册") and not any(" / " in node["text"] for node in nodes()
                                            if node["class"].endswith("TextView") and node["text"]),
          str([node["text"] for node in nodes() if node["text"]]))
    shot("11-folder-picker")
    tap_label("文档")
    check("switching folders reloads the list", wait(label="合同.pdf", timeout=30) is not None)
    check("picker closed", gone("选择目录"))

    # Before anything else on this bucket writes it off: a download has to ask for a presigned
    # link, get the storage's refusal, and fall back to WList's own route.
    seen = download("合同.pdf")
    check("download from a bucket without presigned links finishes", seen is not None)
    if seen is not None:
        check("falls back to the proxied route",
              any("action=signed-url" in path and status == 500 for path, _, status, _ in seen)
              and any("合同.pdf" in path and "action=download" in path and status == 200 for path, _, status, _ in seen), str(seen))
    check("saved pdf is byte-identical", device_sha256("/sdcard/Download/WList/合同.pdf") == fixture_sha256("manual.pdf"))
    tap_label("打开")
    time.sleep(2)
    shot("13-open-with")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(1.5)
    check("back from the viewer returns to the browser", wait(label="切换目录", timeout=15) is not None)

    mark = requests(0)[0]
    open_row("视频 无直链.mp4")
    time.sleep(6)
    shot("11a-video-no-direct")
    _, seen = requests(mark)
    check("video on a bucket without presigned links plays through WList",
          any("视频 无直链.mp4" in path and "inline=1" in path and status in (200, 206) for path, _, status, _ in seen),
          str(seen))
    check("video dialog is up on a bucket without presigned links", browser_dialogs() == 1 and visible(label="关闭"))
    close_dialog()

    mark = requests(0)[0]
    open_row("音频 无直链.mp3")
    played = wait(contains="正在播放", timeout=40) is not None
    _, seen = requests(mark)
    check("audio on a bucket without presigned links plays through WList", played
          and any("音频 无直链.mp3" in path and "inline=1" in path for path, _, _, _ in seen), str(seen))
    close_dialog()


def download(name, button_desc=None):
    settle()
    node = find_scrolled(button_desc or ("下载 " + name))
    if node is None:
        return None
    mark = requests(0)[0]
    tap(node)
    if wait(label="已保存到手机", timeout=60) is None:
        return None
    _, seen = requests(mark)
    return seen


def downloads():
    tap_label("切换目录")
    tap_label("相册")
    wait(label="封面 图 (1).jpg", timeout=30)
    seen = download("截图.png")
    check("download via presigned link finishes", seen is not None)
    if seen is not None:
        check("download asked for a presigned link then fetched it directly",
              any("action=signed-url" in path for path, _, _, _ in seen)
              and any("/direct/1/相册/截图.png" in path and status in (200, 206) for path, _, status, _ in seen), str(seen))
    check("saved png is byte-identical", device_sha256("/sdcard/Download/WList/截图.png") == fixture_sha256("screenshot.png"))
    shot("12-saved")
    tap_label("完成")
    settle()

    tap_label("切换目录")
    tap_label("直链不可用")
    check("dead-link folder lists", wait(label="测试.txt", timeout=30) is not None)

    # Media first, while this bucket's link has not been written off yet: a one-byte probe has to
    # send the player straight to WList's own stream instead of letting it retry for half a minute.
    mark = requests(0)[0]
    started = time.time()
    open_row("回退 视频.mp4")
    def on_own_stream():
        return any("回退 视频.mp4" in path and "inline=1" in path for path, _, _, _ in requests(mark)[1])
    check("dead presigned link is abandoned within seconds", on_own_stream() or until(on_own_stream, timeout=20))
    check("the switch took little time", time.time() - started < 12, "%.1f s" % (time.time() - started))
    time.sleep(4)
    shot("14-video-fallback")
    check("video fallback dialog is up", browser_dialogs() == 1 and visible(label="关闭"))
    close_dialog()

    mark = requests(0)[0]
    open_row("回退 音频.mp3")
    played = wait(contains="正在播放", timeout=40) is not None
    _, seen = requests(mark)
    check("audio plays through the fallback stream", played
          and any("回退 音频.mp3" in path and "inline=1" in path for path, _, _, _ in seen), str(seen))
    close_dialog()

    # Once a bucket's link has failed it is not asked for again: downloads go straight to WList.
    seen = download("测试.txt")
    check("download works after the bucket's presigned link was written off",
          seen is not None and not any("signed-url" in path for path, _, _, _ in seen)
          and any("测试.txt" in path and "action=download" in path for path, _, _, _ in seen), str(seen))
    tap_label("完成")
    settle()

    tap_label("切换目录")
    tap_label("直链不可用B")
    check("second dead-link folder lists", wait(label="B 测试.txt", timeout=30) is not None)
    seen = download("B 测试.txt")
    check("download works when the presigned link is unreachable", seen is not None)
    if seen is not None:
        check("unreachable link falls back without retrying the storage",
              any("action=signed-url" in path for path, _, _, _ in seen)
              and not any("/direct/" in path for path, _, _, _ in seen)
              and any("B 测试.txt" in path and "action=download" in path for path, _, _, _ in seen), str(seen))
    check("saved file from a dead-link bucket is byte-identical",
          device_sha256("/sdcard/Download/WList/B 测试.txt") == fixture_sha256("notes-utf8.md"))
    tap_label("完成")
    settle()
    seen = download("B 视频.mp4")
    check("second download on a dead-link bucket skips the signed step",
          seen is not None and not any("action=signed-url" in path for path, _, _, _ in seen), str(seen))
    tap_label("完成")
    settle()

    tap_label("切换目录")
    tap_label("相册")
    wait(label="封面 图 (1).jpg", timeout=30)
    node = wait(label="下载 大文件.bin")
    mark = requests(0)[0]
    tap(node)
    check("download progress dialog appears", until(lambda: browser_dialogs() >= 1, timeout=15))
    # The mock trickles this file at about 3 MB/s: cancelling now lands roughly a third of the way in.
    time.sleep(4)
    shot("15-download-progress")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    check("cancelling with Back closes the progress dialog", until(lambda: browser_dialogs() == 0, timeout=15))
    time.sleep(1.5)
    _, seen = requests(mark)
    check("cancelled transfer stops early",
          any("大文件.bin" in path and ("/direct/" in path or "action=download" in path)
              and status in (200, 206) and 0 < size < 50331648 for path, _, status, size in seen), str(seen))
    check("cancelled transfer leaves no file behind", "大文件.bin" not in shell("ls /sdcard/Download/WList/"))
    leftovers = shell("run-as %s ls cache/downloads cache/preview 2>&1" % PACKAGE)
    check("no partial files stay in the cache", "part" not in leftovers and ".pdf" not in leftovers, leftovers)


def pooled():
    tap_label("切换目录")
    tap_label("传输盘 · 聚合盘")
    check("pooled folder lists its manifest", wait(label="演示 视频.mp4", timeout=30) is not None)
    check("chunk spread is shown", visible(contains="2 片 · R2 ×1、B2 ×1"))
    check("transfer-disk retention hint is shown", visible(contains="文件保留 7 天"))
    check("pooled summary line", visible(contains="聚合盘 · 3 项 · "))
    shot("16-pool")

    mark = requests(0)[0]
    open_row("演示 视频.mp4")
    time.sleep(7)
    shot("17-pool-video")
    _, seen = requests(mark)
    check("pooled video streams from /api/pool and never asks for a presigned link",
          any("/api/pool/11111111-aaaa-4bbb-8ccc-000000000001" in path and "inline=1" in path
              and status in (200, 206) for path, _, status, _ in seen)
          and not any("action=signed-url" in path for path, _, _, _ in seen), str(seen))
    check("pooled video dialog is up", visible(label="关闭"))
    close_dialog()

    open_row("聚合 说明.txt")
    check("pooled text previews", wait(contains="这是一段 **中文** 文本", timeout=30) is not None)
    close_dialog()
    open_row("聚合 图片.jpg")
    check("pooled image previews", wait(label="保存", timeout=30) is not None)
    close_dialog()

    seen = download("聚合 说明.txt")
    check("pooled download finishes", seen is not None)
    if seen is not None:
        check("pooled download uses /api/pool/<id>?download=1 only",
              any("/api/pool/22222222-aaaa-4bbb-8ccc-000000000002?download=1" == path for path, _, _, _ in seen)
              and not any("signed" in path for path, _, _, _ in seen), str(seen))
    check("saved pooled file is byte-identical",
          device_sha256("/sdcard/Download/WList/聚合 说明.txt") == fixture_sha256("notes-utf8.md"))
    tap_label("完成")
    settle()

    shell("settings put system accelerometer_rotation 0; settings put system user_rotation 1")
    time.sleep(3)
    check("list survives a rotation", wait(label="演示 视频.mp4", timeout=20) is not None)
    shot("18-rotated")
    shell("settings put system user_rotation 0")
    time.sleep(3)


def finish():
    crash = adb("logcat", "-d", "-b", "crash", check=False).decode("utf-8", "replace")
    check("no native or Java crash", "com.wlist.mobile" not in crash, crash[-800:])
    errors = adb("logcat", "-d", "-s", "AndroidRuntime:E", check=False).decode("utf-8", "replace")
    check("no AndroidRuntime error", "com.wlist.mobile" not in errors, errors[-800:])
    check("browser still in the foreground", "FileBrowserActivity" in foreground(), foreground())
    print("\nfiles in Download/WList:\n" + shell("ls -l /sdcard/Download/WList/"))


def main():
    started = time.time()
    prepare()
    connect_as_guest()
    browse_and_previews()
    navigation()
    downloads()
    pooled()
    finish()
    failed = [name for name, ok, _ in results if not ok]
    print("\n%d checks, %d failed, %.0f s" % (len(results), len(failed), time.time() - started))
    for name in failed:
        print("  FAILED:", name)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
