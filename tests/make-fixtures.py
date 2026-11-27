"""Builds the files that mock-wlist-server.py serves.

Usage: python tests/make-fixtures.py <output-dir>

Needs Pillow and ffmpeg on PATH. Everything lands in the given directory, which is
meant to be a scratch folder outside the repository: the files only exist so the
app's file browser has something to list, preview and download.
"""
import os
import subprocess
import sys

from PIL import Image, ImageDraw, ImageFont


def gradient(size, top, bottom):
    image = Image.new("RGB", size, top)
    draw = ImageDraw.Draw(image)
    height = size[1]
    for y in range(height):
        blend = y / max(1, height - 1)
        color = tuple(round(top[i] * (1 - blend) + bottom[i] * blend) for i in range(3))
        draw.line([(0, y), (size[0], y)], fill=color)
    return image


def labelled(size, title, lines, background=(255, 255, 255)):
    """A caption card. Labels are ASCII: this Pillow build crashes inside TrueType layout."""
    image = Image.new("RGB", size, background)
    draw = ImageDraw.Draw(image)
    draw.rectangle([0, 0, size[0], 56], fill=(8, 126, 139))
    face = ImageFont.load_default()
    width = max([len(title)] + [len(line) for line in lines]) * 7 + 4
    text = Image.new("RGB", (width, 15 * (len(lines) + 1)), background)
    text_draw = ImageDraw.Draw(text)
    text_draw.text((0, 0), title, fill=(8, 126, 139), font=face)
    for index, line in enumerate(lines):
        text_draw.text((0, 15 * (index + 1)), line, fill=(22, 78, 99), font=face)
    text = text.resize((text.width * 4, text.height * 4), Image.NEAREST)
    image.paste(text, (24, 90))
    return image


def ffmpeg(*args):
    subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", *args], check=True)


def main():
    out = sys.argv[1]
    os.makedirs(out, exist_ok=True)
    path = lambda name: os.path.join(out, name)

    # A landscape photo stored the way phones do: pixels sideways, the truth in EXIF orientation 6.
    photo = gradient((1600, 1000), (46, 134, 171), (239, 187, 96))
    draw = ImageDraw.Draw(photo)
    draw.ellipse([1150, 120, 1350, 320], fill=(255, 240, 200))
    draw.polygon([(0, 1000), (300, 640), (560, 1000)], fill=(52, 84, 96))
    draw.polygon([(420, 1000), (760, 560), (1120, 1000)], fill=(36, 62, 76))
    exif = photo.getexif()
    exif[0x0112] = 6
    photo.save(path("photo-exif.jpg"), "JPEG", quality=86, exif=exif)

    # Far larger than a phone screen, so the preview has to downsample.
    labelled((2400, 1600), "screenshot 2400x1600", ["This image is deliberately oversized."], (244, 248, 250)) \
        .save(path("screenshot.png"))

    small = labelled((640, 420), "small.jpg", ["no EXIF, small"])
    small.save(path("small.jpg"), "JPEG", quality=88)

    pages = [
        labelled((1240, 1754), "WList manual", ["Three pages in total.", "Page one of three."]),
        labelled((1240, 1754), "WList manual", ["Page two of three."]),
        labelled((1240, 1754), "WList manual", ["Page three of three.", "The end."]),
    ]
    pages[0].save(path("manual.pdf"), "PDF", save_all=True, append_images=pages[1:])

    with open(path("notes-utf8.md"), "w", encoding="utf-8", newline="\n") as handle:
        handle.write("# 相册说明\n\n这是一段 **中文** 文本，用来确认 UTF-8 预览正常。\n\n"
                     "Mixed English and 数字 1234567890。\n\t- 缩进的列表项\n")
    with open(path("notes-gbk.txt"), "w", encoding="gbk", newline="\n") as handle:
        handle.write("这个文件用的是 GBK 编码。\n如果你能看到这句话，说明回退解码生效了。\n")
    with open(path("long.txt"), "w", encoding="utf-8", newline="\n") as handle:
        for index in range(9000):
            handle.write("第 %05d 行：这是一段用来撑大文本预览的填充内容，文件远超应用内显示上限。\n" % index)
    with open(path("plain.weird"), "w", encoding="utf-8", newline="\n") as handle:
        handle.write("unknown extension, plain text inside\n")
    with open(path("binary.bin"), "wb") as handle:
        handle.write(b"\x00\x01\x02\x03WLIST" * 40 + b"\xff\xfe" * 30)
    with open(path("table.csv"), "wb") as handle:
        handle.write(b"PK\x03\x04\x14\x00\x06\x00\x08\x00\x00\x00!\x00")
        handle.write(bytes(400))
    with open(path("big.bin"), "wb") as handle:
        # 48 MB of non-compressible data, served slowly by the mock so a download can be cancelled midway.
        block = os.urandom(1024 * 1024)
        for _ in range(48):
            handle.write(block)

    ffmpeg("-f", "lavfi", "-i", "testsrc=size=640x360:rate=24",
           "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100",
           "-t", "12", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "96k",
           path("video-a.mp4"))
    ffmpeg("-f", "lavfi", "-i", "smptebars=size=960x540:rate=24",
           "-f", "lavfi", "-i", "sine=frequency=330:sample_rate=44100",
           "-t", "40", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "96k",
           path("video-b.mp4"))
    ffmpeg("-f", "lavfi", "-i", "sine=frequency=523:sample_rate=44100",
           "-t", "45", "-c:a", "libmp3lame", "-b:a", "128k", path("song.mp3"))

    for name in sorted(os.listdir(out)):
        print("%10d  %s" % (os.path.getsize(path(name)), name))


if __name__ == "__main__":
    main()
