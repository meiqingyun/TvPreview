# -*- coding: utf-8 -*-
"""
Office 文档在线预览转换模块（通用版）

转换优先级：
1. PDF 文件：直接 PyMuPDF 渲染（无需任何 Office 软件）
2. PPT/PPTX/PPS：PowerPoint COM -> WPS 演示 COM（逐页导出 PNG）
3. DOC/DOCX/RTF：Word COM -> WPS 文字 COM（导出 PDF 后渲染）
4. XLS/XLSX：Excel COM -> WPS 表格 COM（导出 PDF 后渲染）
5. 其他（odt/ods/odp/epub）：LibreOffice 命令行 -> PDF -> PNG

转换结果按 文件路径+大小+修改时间 缓存到 cache/doc/<key>/ 目录，二次访问秒开。
"""
import hashlib
import shutil
import subprocess
import threading
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
CACHE_ROOT = BASE_DIR / "cache" / "doc"
PAGE_WIDTH = 1280   # 导出图片的目标宽度（像素），高度按页面比例自适应

# 需要用 Office 转图片的扩展名集合
OFFICE_EXTS = {
    '.ppt', '.pptx', '.pps', '.ppsx',
    '.doc', '.docx', '.rtf',
    '.xls', '.xlsx',
    '.pdf',
    '.odt', '.ods', '.odp',
    '.epub',
}

# 各类文档对应的 COM 组件（前者为 Microsoft Office，后者为 WPS Office）
PPT_PROGIDS = ['PowerPoint.Application', 'KWPP.Application']
WORD_PROGIDS = ['Word.Application', 'KWPS.Application']
EXCEL_PROGIDS = ['Excel.Application', 'KET.Application']

_locks = {}          # cache_key -> Lock，保证同一文件并发只转换一次
_locks_guard = threading.Lock()


def cache_key(doc_path: str) -> str:
    """根据文件路径、大小、修改时间生成 16 位缓存标识（文件改动后自动重新转换）"""
    st = Path(doc_path).stat()
    raw = f"{doc_path}|{st.st_size}|{st.st_mtime_ns}"
    return hashlib.md5(raw.encode("utf-8")).hexdigest()[:16]


def _lock_for(key: str) -> threading.Lock:
    """获取（或创建）某个缓存键对应的互斥锁"""
    with _locks_guard:
        if key not in _locks:
            _locks[key] = threading.Lock()
        return _locks[key]


def _sorted_slides(out_dir: Path) -> list:
    """列出缓存目录中已生成的页面图片（按页码排序）"""
    return sorted(out_dir.glob("slide_*.png"))


def export_document(doc_path: str) -> tuple:
    """把 Office 文档/PDF 转换为逐页 PNG 图片。

    返回 (cache_key, [图片绝对路径列表])。若缓存已存在则直接返回，
    否则按扩展名选择最合适的转换方式（COM 优先，LibreOffice 兜底）。
    """
    key = cache_key(doc_path)
    out_dir = CACHE_ROOT / key
    done_marker = out_dir / ".done"
    lock = _lock_for(key)

    with lock:
        if done_marker.exists():
            return key, _sorted_slides(out_dir)

        out_dir.mkdir(parents=True, exist_ok=True)
        ext = Path(doc_path).suffix.lower()
        errors = []
        try:
            if ext == '.pdf':
                # PDF 无需 Office，直接渲染
                _render_pdf(doc_path, out_dir)
            elif ext in ('.ppt', '.pptx', '.pps', '.ppsx'):
                errors.append(_try_progids(doc_path, out_dir, PPT_PROGIDS, _export_ppt_via_com))
                if not _sorted_slides(out_dir):
                    raise RuntimeError(errors[-1])
            elif ext in ('.doc', '.docx', '.rtf'):
                errors.append(_try_progids(doc_path, out_dir, WORD_PROGIDS, _export_pdf_via_com))
                if not _sorted_slides(out_dir):
                    raise RuntimeError(errors[-1])
            elif ext in ('.xls', '.xlsx'):
                # 本机 Excel COM 导出的 PDF 会把行高压缩导致文字重叠，
                # 因此优先用 LibreOffice，COM 仅作兜底
                try:
                    _export_via_soffice(doc_path, out_dir)
                except Exception as e:
                    errors.append(f"LibreOffice: {e}")
                    errors.append(_try_progids(doc_path, out_dir, EXCEL_PROGIDS, _export_pdf_via_com))
                    if not _sorted_slides(out_dir):
                        raise RuntimeError(errors[-1])
            else:
                _export_via_soffice(doc_path, out_dir)
        except Exception:
            shutil.rmtree(out_dir, ignore_errors=True)
            raise

        slides = _sorted_slides(out_dir)
        if not slides:
            shutil.rmtree(out_dir, ignore_errors=True)
            detail = "；".join([e for e in errors if e])
            raise RuntimeError(detail or "转换完成但未生成任何页面图片")
        done_marker.write_text("ok", encoding="utf-8")
        return key, slides


def _try_progids(doc_path: str, out_dir: Path, progids: list, exporter) -> str:
    """依次尝试一组 COM 组件，返回最后一次的错误信息（成功时返回空串）"""
    last_err = ""
    for progid in progids:
        try:
            exporter(doc_path, out_dir, progid)
            return ""
        except Exception as e:
            last_err = f"{progid}: {e}"
    return last_err


def _render_pdf(pdf_path: str, out_dir: Path, max_height: int = 1600):
    """把 PDF 逐页渲染为 PNG：先裁掉四周空白，再按内容区域高分辨率渲染。

    这样 Word/Excel 导出的大片页边会被去掉，内容在电视上铺满屏幕且清晰。
    """
    try:
        import pymupdf as fitz
    except ImportError:
        import fitz
    doc = fitz.open(pdf_path)
    try:
        for i, page in enumerate(doc, start=1):
            clip = _page_content_rect(page, fitz)
            zoom = min(PAGE_WIDTH / clip.width, max_height / clip.height)
            pix = page.get_pixmap(matrix=fitz.Matrix(zoom, zoom), clip=clip)
            pix.save(str(out_dir / f"slide_{i:03d}.png"))
    finally:
        doc.close()


def _page_content_rect(page, fitz, pad_ratio: float = 0.02):
    """找出 PDF 页面中实际内容的边界（去掉四周空白），返回用于渲染的裁剪矩形"""
    rect = page.rect
    try:
        # 先低分辨率渲染一版，用像素差异找内容包围盒
        pix = page.get_pixmap(matrix=fitz.Matrix(0.4, 0.4))
        from PIL import Image, ImageChops
        im = Image.frombytes("RGB", (pix.width, pix.height), pix.samples)
        bg = Image.new("RGB", im.size, im.getpixel((0, 0)))
        diff = ImageChops.difference(im, bg).convert("L")
        bbox = diff.point(lambda v: 255 if v > 12 else 0).getbbox()
        if not bbox:
            return rect
        factor = 1 / 0.4
        left, top, right, bottom = [v * factor for v in bbox]
        pad = max(20.0, (right - left) * pad_ratio)
        clip = fitz.Rect(max(rect.x0, left - pad), max(rect.y0, top - pad),
                         min(rect.x1, right + pad), min(rect.y1, bottom + pad))
        if clip.width < 20 or clip.height < 20:
            return rect
        return clip
    except Exception:
        return rect


def _export_ppt_via_com(ppt_path: str, out_dir: Path, progid: str):
    """通过 PowerPoint/WPS 演示 COM 把每一页幻灯片导出为 PNG"""
    import pythoncom
    import win32com.client

    pythoncom.CoInitialize()  # 本方法运行在线程池中，必须初始化 COM
    app = None
    pres = None
    try:
        app = win32com.client.DispatchEx(progid)
        try:
            # 参数：只读打开、不新建副本、不显示窗口
            pres = app.Presentations.Open(ppt_path, True, False, False)
        except Exception:
            # 部分版本要求应用可见才能打开文档，先设为可见再重试
            try:
                app.Visible = True
            except Exception:
                pass
            pres = app.Presentations.Open(ppt_path, True, False, True)

        page_setup = pres.PageSetup
        scale = PAGE_WIDTH / float(page_setup.SlideWidth)
        height = int(page_setup.SlideHeight * scale)
        count = int(pres.Slides.Count)
        for i in range(1, count + 1):
            target = str(out_dir / f"slide_{i:03d}.png")
            pres.Slides(i).Export(target, "PNG", PAGE_WIDTH, height)
    finally:
        try:
            if pres is not None:
                pres.Close()
        except Exception:
            pass
        try:
            if app is not None:
                app.Quit()
        except Exception:
            pass
        pythoncom.CoUninitialize()


def _export_pdf_via_com(doc_path: str, out_dir: Path, progid: str):
    """通过 Word/Excel（或 WPS 对应组件）COM 导出 PDF，再渲染为逐页 PNG"""
    import pythoncom
    import win32com.client

    pythoncom.CoInitialize()
    app = None
    doc_obj = None
    tmp_pdf_dir = out_dir / "_pdf"
    tmp_pdf_dir.mkdir(parents=True, exist_ok=True)
    pdf_path = str(tmp_pdf_dir / "out.pdf")
    try:
        app = win32com.client.DispatchEx(progid)
        try:
            app.Visible = False
        except Exception:
            pass
        try:
            app.DisplayAlerts = 0
        except Exception:
            pass

        if "Word" in progid or "KWPS" in progid:
            doc_obj = app.Documents.Open(doc_path, False, True, False)
            # 17 = wdExportFormatPDF
            try:
                doc_obj.SaveAs2(pdf_path, FileFormat=17)
            except Exception:
                doc_obj.ExportAsFixedFormat(pdf_path, 17)
        else:
            doc_obj = app.Workbooks.Open(doc_path, UpdateLinks=0, ReadOnly=True)
            # 0 = xlTypePDF；不调整 PageSetup，避免 Excel 把行高压缩导致文字重叠
            doc_obj.ExportAsFixedFormat(0, pdf_path)
    finally:
        try:
            if doc_obj is not None:
                doc_obj.Close(False)
        except Exception:
            pass
        try:
            if app is not None:
                app.Quit()
        except Exception:
            pass
        pythoncom.CoUninitialize()

    if not Path(pdf_path).is_file():
        raise RuntimeError("导出 PDF 失败")
    _render_pdf(pdf_path, out_dir)


def _find_soffice() -> str:
    """查找本机 LibreOffice 的 soffice.exe 路径"""
    path = shutil.which("soffice")
    if path:
        return path
    for base in (r"C:\Program Files\LibreOffice\program\soffice.exe",
                 r"C:\Program Files (x86)\LibreOffice\program\soffice.exe"):
        if Path(base).is_file():
            return base
    raise FileNotFoundError("未找到 LibreOffice")


def _export_via_soffice(doc_path: str, out_dir: Path):
    """LibreOffice 转成 PDF 后，用 PyMuPDF 逐页渲染为 PNG"""
    soffice = _find_soffice()
    tmp_pdf_dir = out_dir / "_lo"
    tmp_pdf_dir.mkdir(parents=True, exist_ok=True)
    subprocess.run([soffice, "--headless", "--convert-to", "pdf",
                    "--outdir", str(tmp_pdf_dir), doc_path],
                   check=True, timeout=240,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    pdfs = list(tmp_pdf_dir.glob("*.pdf"))
    if not pdfs:
        raise RuntimeError("PDF 转换失败")
    _render_pdf(str(pdfs[0]), out_dir)
