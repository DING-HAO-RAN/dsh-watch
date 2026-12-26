import base64
import ctypes
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import queue
import threading

OFFICE = {".doc", ".docx", ".rtf", ".xls", ".xlsx", ".ppt", ".pptx"}
PICTURES = {".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp", ".tiff", ".tif"}
ROOT = Path(__file__).resolve().parent
BATCH = 30


def drives():
    mask = ctypes.windll.kernel32.GetLogicalDrives()
    return [Path(chr(65+i) + ":\\") for i in range(26) if mask & (1 << i)]


def local(path):
    if not path.is_absolute() or path.drive.lower() not in [p.drive.lower() for p in drives()]:
        raise ValueError("请从电脑盘符选择文件")
    if ":" in str(path)[2:] or path.is_reserved():
        raise ValueError("不支持此路径")
    return path


def listing(req):
    name = req.get("path", "")
    query = req.get("query", "").strip().casefold()
    offset = max(0, int(req.get("page", 0))) * BATCH
    paths = local(Path(name)).iterdir() if name else drives()
    entries = []
    for p in paths:
        if query and query not in p.name.casefold():
            continue
        try:
            entries.append((bool(name) and not p.is_dir(), p.name.casefold(), str(p)))
        except OSError:
            continue
    entries.sort()
    return dict(entries=[dict(path=p, folder=not file) for file, _, p in entries[offset:offset+BATCH]],
                total=len(entries), more=len(entries) > offset+BATCH)


def image_data(image):
    from PIL import Image
    image.thumbnail((1024, 1280), Image.Resampling.LANCZOS)
    if "A" in image.getbands():
        paper = Image.new("RGB", image.size, "white")
        paper.paste(image, mask=image.getchannel("A"))
        image = paper
    for quality in (85, 68, 50, 35, 30, 25):
        if quality <= 35:
            image.thumbnail((int(image.width*.75), int(image.height*.75)), Image.Resampling.LANCZOS)
        data = io.BytesIO()
        image.convert("RGB").save(data, "JPEG", quality=quality, optimize=True)
        if data.tell() < 120000:
            break
    return base64.b64encode(data.getvalue()).decode("ascii")


def read_text(path):
    if path.stat().st_size > 16 * 1024 * 1024:
        raise ValueError("文本超过 16 MB")
    data = path.read_bytes()
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        return data.decode("utf-16")
    if b"\0" in data:
        raise ValueError("暂不支持此文件格式")
    try:
        return data.decode("utf-8-sig")
    except UnicodeError:
        return data.decode("gb18030")


class Reader:
    def __init__(self, temp):
        self.temp = Path(temp)
        self.converted = None

    def office(self, path):
        stamp = (path, path.stat().st_mtime_ns, path.stat().st_size)
        pdf = self.temp / "preview.pdf"
        if self.converted != stamp or not pdf.exists():
            self.converted = None
            pdf.unlink(missing_ok=True)
            source = self.temp / ("source" + path.suffix.lower())
            shutil.copyfile(path, source)
            try:
                subprocess.run(["pwsh.exe", "-NoProfile", "-NonInteractive", "-File",
                                str(ROOT / "export.ps1"), str(source), str(pdf)],
                               check=True, timeout=65, stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, creationflags=subprocess.CREATE_NO_WINDOW)
            except subprocess.SubprocessError:
                raise ValueError("Office 无法导出，请检查电脑上的 Office 或文件密码")
            finally:
                source.unlink(missing_ok=True)
            self.converted = stamp
        return pdf

    def request(self, req):
        if req["action"] == "list":
            return listing(req)
        if req["action"] != "read":
            raise ValueError("只支持浏览和阅读")
        path = local(Path(req["path"]))
        if not path.is_file():
            raise ValueError("文件不存在或无法读取")
        index = max(0, int(req.get("page", 0)))
        ext = path.suffix.lower()
        if ext in OFFICE:
            path = self.office(path)
        if path.suffix.lower() == ".pdf":
            import pypdfium2 as pdfium
            with pdfium.PdfDocument(path) as pdf:
                index = min(index, len(pdf)-1)
                page = pdf[index]
                result = dict(page=index, pages=len(pdf), dual=True)
                if req.get("text"):
                    text = page.get_textpage().get_text_bounded().strip()
                    result["text"] = text or "本页没有文字层，请切换原版查看。"
                else:
                    width, height = page.get_size()
                    bitmap = page.render(scale=min(1024/width, 1280/height))
                    result["image"] = image_data(bitmap.to_pil())
                return result
        if ext in PICTURES:
            from PIL import Image, ImageOps
            with Image.open(path) as im:
                return dict(image=image_data(ImageOps.exif_transpose(im)), page=0, pages=1)
        text = read_text(path)
        pages = max(1, (len(text)+2399)//2400)
        index = min(index, pages-1)
        return dict(text=text[index*2400:(index+1)*2400], page=index, pages=pages)


def emit(value):
    data = base64.urlsafe_b64encode(json.dumps(value, ensure_ascii=False).encode()).decode().rstrip("=")
    for n in range(0, len(data), 180):
        print("~D%05d:%s!" % (n//180, data[n:n+180]))
    print("~END!", flush=True)


def serve():
    lines = queue.Queue()
    def receive():
        for line in sys.stdin:
            lines.put(line.strip())
            if line.strip() == "quit":
                return
        lines.put("")
    threading.Thread(target=receive, daemon=True).start()
    with tempfile.TemporaryDirectory(dir=ROOT, prefix="preview-") as temp:
        reader = Reader(temp)
        print("~READY!", flush=True)
        while True:
            try:
                line = lines.get(timeout=300)
            except queue.Empty:
                break
            if not line or line == "quit":
                break
            try:
                req = json.loads(base64.urlsafe_b64decode(line + "==="))
                emit(reader.request(req))
            except PermissionError:
                emit(dict(error="电脑账户无权读取此位置"))
            except UnicodeError:
                emit(dict(error="无法识别文本编码"))
            except ValueError as exc:
                emit(dict(error=str(exc)))
            except Exception:
                emit(dict(error="无法预览，请检查文件格式、密码和电脑端组件"))


if __name__ == "__main__":
    serve()
    print("~BYE!", flush=True)
