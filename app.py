# -*- coding: utf-8 -*-
"""
手机扫码查看/播放 PC 文件的服务端
- 文件浏览（盘符 + 常用目录），按类型过滤：视频/图片/音频/PPT
- 视频/音频支持 Range 断点流式传输（手机端可快进、拖动进度条）
- PPT 在线转换为图片后翻页浏览（详见 ppt_export.py）
- 局域网扫码访问；--tunnel 参数可通过 pinggy 隧道实现外网访问
"""
import argparse
import hashlib
import hmac
import io
import mimetypes
import os
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
import webbrowser
from pathlib import Path
from urllib.parse import quote

import qrcode
from fastapi import FastAPI, HTTPException, Request, UploadFile, File, Form
from fastapi.responses import (FileResponse, HTMLResponse, JSONResponse,
                               Response, StreamingResponse)

BASE_DIR = Path(__file__).resolve().parent
STATIC_DIR = BASE_DIR / "static"
CACHE_DIR = BASE_DIR / "cache"

# ---------- 文件类型定义 ----------
VIDEO_EXT = {'.mp4', '.m4v', '.mkv', '.avi', '.mov', '.wmv', '.flv', '.webm',
             '.ts', '.rmvb', '.rm', '.3gp', '.mpg', '.mpeg', '.vob'}
AUDIO_EXT = {'.mp3', '.wav', '.flac', '.aac', '.ogg', '.m4a', '.wma', '.opus'}
IMAGE_EXT = {'.jpg', '.jpeg', '.png', '.gif', '.bmp', '.webp', '.svg'}
# 需要用 Office 转图片的扩展名（PPT/Word/Excel/PDF/RTF/OpenOffice/EPUB）
OFFICE_EXT = {'.ppt', '.pptx', '.pps', '.ppsx',
              '.doc', '.docx', '.rtf',
              '.xls', '.xlsx',
              '.pdf',
              '.odt', '.ods', '.odp',
              '.epub'}
# 纯文本文件（后端读取后按行分页显示）
TEXT_EXT = {'.txt', '.md', '.csv', '.ini', '.conf', '.log', '.json',
            '.xml', '.yml', '.yaml', '.toml', '.cfg', '.h', '.c',
            '.cpp', '.py', '.js', '.ts', '.java', '.kt', '.go', '.rs',
            '.html', '.css', '.sql', '.sh', '.bat'}

# 常用目录（在根目录页展示）
QUICK_FOLDERS = [("桌面", "Desktop"), ("下载", "Downloads"), ("图片", "Pictures"),
                 ("视频", "Videos"), ("音乐", "Music"), ("文档", "Documents")]

app = FastAPI(title="手机文件播放器", docs_url=None, redoc_url=None)

# ---------- 访问凭证 ----------
TOKEN_FILE = BASE_DIR / ".token"          # 登录成功后下发的访问令牌
PASSWORD_FILE = BASE_DIR / ".password"    # 访问密码的 SHA-256 摘要（无此文件=未启用密码）
PASSWORD_SALT = "pf-salt-2026-v1"


def load_token() -> str:
    """加载或生成本次部署的访问令牌（持久化到 .token 文件，保证令牌重启后不变）"""
    if TOKEN_FILE.exists():
        t = TOKEN_FILE.read_text(encoding="utf-8").strip()
        if t:
            return t
    t = secrets.token_hex(8)
    TOKEN_FILE.write_text(t, encoding="utf-8")
    return t


def hash_password(pw: str) -> str:
    """计算密码的加盐 SHA-256 摘要"""
    return hashlib.sha256((PASSWORD_SALT + pw).encode("utf-8")).hexdigest()


def set_password(pw: str):
    """写入/更新访问密码（只保存摘要，不保存明文）"""
    PASSWORD_FILE.write_text(hash_password(pw), encoding="utf-8")


TOKEN = load_token()
PASSWORD_HASH = PASSWORD_FILE.read_text(encoding="utf-8").strip() if PASSWORD_FILE.exists() else ""
STATE = {"port": 8000, "lan_ip": "127.0.0.1", "public_url": None}
_stop_event = threading.Event()

# ---------- HEVC 自动转码 ----------
TRANSCODE_CACHE = CACHE_DIR / "video_transcode"
TRANSCODE_LOCK = threading.Lock()


def ensure_h264(fp: Path) -> Path:
    """如果视频是 HEVC/H.265 编码，自动用 ffmpeg 转为 H.264 并返回缓存路径；否则返回原文件。

    小米电视 WebView 83 等设备不支持 HEVC 硬解也不带软解 fallback，微信/手机导出的 MP4 常为 HEVC，
    遇到这种视频就先转码一次，存到 cache/video_transcode/，后续命中缓存秒开。

    编码器优先级：Intel QSV 硬编 → NVIDIA NVENC → MediaFoundation → libx264 软编兜底。
    Windows 上 h264_qsv 在 Intel UHD Graphics 上比 libx264 快一倍，所以放第一位。
    """
    if fp.suffix.lower() not in VIDEO_EXT:
        return fp
    # 1) 用 ffprobe 快速检测视频编码
    try:
        proc = subprocess.run(
            ["ffprobe", "-v", "error", "-select_streams", "v:0",
             "-show_entries", "stream=codec_name",
             "-of", "default=nokey=1:noprint_wrappers=1", str(fp)],
            capture_output=True, text=True, timeout=10,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        codec = proc.stdout.strip().lower()
    except Exception:
        return fp  # ffprobe 失败就不做转码
    if codec not in ("hevc", "h265", "mpeg_hevc"):
        return fp

    # 2) HEVC → 查缓存 key（文件路径+大小+修改时间，文件变动自动重转）
    TRANSCODE_CACHE.mkdir(parents=True, exist_ok=True)
    key = hashlib.md5(
        f"{fp}|{fp.stat().st_size}|{fp.stat().st_mtime_ns}".encode("utf-8")
    ).hexdigest()
    out = TRANSCODE_CACHE / f"{key}.mp4"
    if out.exists() and out.stat().st_size > 0:
        return out

    # 3) 并发锁 + 文件锁：避免同一视频被多个请求同时转码
    with TRANSCODE_LOCK:
        # 双检：拿到 Python 锁之后再看一眼缓存，可能别的请求刚转完
        if out.exists() and out.stat().st_size > 0:
            return out
        tmp = TRANSCODE_CACHE / f"transcode_{key}.tmp.mp4"
        lock = TRANSCODE_CACHE / f".{key}.lock"
        try:
            # 文件锁防止多进程实例重复转码
            while lock.exists():
                time.sleep(0.3)
            lock.touch()
            # 按优先级尝试多种编码器：硬编优先，成功就换缓存；都失败回退到原文件
            # ffmpeg 参数顺序必须是 ffmpeg -y -i <input> <编码器及参数> -c:a ... <output>
            ffmpeg_in = ["-y", "-i", str(fp)]
            ffmpeg_out_tail = [
                "-c:a", "aac", "-b:a", "128k",
                "-movflags", "+faststart",
                str(tmp),
            ]
            encoders = [
                # Intel Quick Sync —— 比 libx264 快 45~55%
                ["-c:v", "h264_qsv", "-preset", "veryfast", "-global_quality", "23"],
                # NVIDIA NVENC（远程桌面 / 云主机可能打不开）
                ["-c:v", "h264_nvenc", "-preset", "p4", "-cq", "23", "-b:v", "2M"],
                # Windows MediaFoundation（有时质量压太狠）
                ["-c:v", "h264_mf", "-preset", "medium", "-crf", "23"],
                # libx264 软编兜底
                ["-c:v", "libx264", "-preset", "veryfast", "-crf", "23"],
            ]
            ok = False
            for enc in encoders:
                try:
                    subprocess.run(
                        ["ffmpeg"] + ffmpeg_in + enc + ffmpeg_out_tail,
                        check=True, timeout=600,
                        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                        capture_output=True,
                    )
                    if tmp.exists() and tmp.stat().st_size > 0:
                        ok = True
                        break
                except Exception:
                    # 当前编码器失败（打不开、参数不支持、输出 0 字节等），继续试下一个
                    if tmp.exists():
                        try: tmp.unlink()
                        except OSError: pass
            if ok:
                tmp.replace(out)
            else:
                return fp  # 全部失败，回退到原文件让前端自己报错
        except Exception:
            if tmp.exists():
                try: tmp.unlink()
                except OSError: pass
            return fp
        finally:
            try: lock.unlink()
            except OSError: pass
    return out


def check_token(token: str):
    """校验访问令牌，防止局域网/外网陌生人访问"""
    if not token or not hmac.compare_digest(token, TOKEN):
        raise HTTPException(status_code=401, detail="无效的访问令牌，请重新扫码进入")


def human_size(n: int) -> str:
    """把字节数转换为易读的容量文本"""
    for unit in ("B", "KB", "MB", "GB", "TB"):
        if n < 1024:
            return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
        n /= 1024
    return f"{n:.1f} PB"


def detect_type(ext: str) -> str:
    """根据扩展名判断文件类型类别

    返回值：video / audio / image / doc（Office 文档）/ text（纯文本）/ other
    """
    ext = ext.lower()
    if ext in VIDEO_EXT:
        return "video"
    if ext in AUDIO_EXT:
        return "audio"
    if ext in IMAGE_EXT:
        return "image"
    if ext in OFFICE_EXT:
        return "doc"
    if ext in TEXT_EXT:
        return "text"
    return "other"


def get_lan_ip() -> str:
    """获取本机局域网 IP（用于生成扫码地址）"""
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        try:
            return socket.gethostbyname(socket.gethostname())
        except Exception:
            return "127.0.0.1"


def find_free_port(start: int) -> int:
    """从 start 开始寻找一个可用的本地端口"""
    for p in range(start, start + 100):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
            try:
                s.bind(("0.0.0.0", p))
                return p
            except OSError:
                continue
    return start


# ---------- 页面与静态资源 ----------
@app.get("/", response_class=HTMLResponse)
def page_index(token: str = ""):
    """返回前端单页应用（无 token 时也返回页面，由前端提示需要扫码）"""
    return FileResponse(STATIC_DIR / "index.html",
                        headers={"Cache-Control": "no-store, must-revalidate"})


@app.get("/tv", response_class=HTMLResponse)
def page_tv(token: str = ""):
    """TV 遥控器版页面（大字号、方向键焦点导航）"""
    return FileResponse(STATIC_DIR / "tv.html",
                        headers={"Cache-Control": "no-store, must-revalidate"})


@app.get("/game", response_class=HTMLResponse)
def page_game():
    """儿童英语学习小游戏（卡通风格）"""
    return FileResponse(STATIC_DIR / "game.html",
                        headers={"Cache-Control": "no-store, must-revalidate"})


# ---------- 目录浏览 ----------
@app.get("/api/ping")
def api_ping():
    """探活接口：无需访问令牌，供 TV 端在多候选地址中探测本服务是否可达"""
    return {"ok": True, "app": "online-viewer"}


@app.get("/api/list")
def api_list(path: str = "", type: str = "all", token: str = ""):
    """列出目录内容。path 为空时返回盘符 + 常用目录；type 为类型过滤器"""
    check_token(token)
    result = {"path": path, "parent": None, "dirs": [], "files": []}

    if not path:
        # 根视图：所有可用盘符 + 常用用户目录
        for d in "ABCDEFGHIJKLMNOPQRSTUVWXYZ":
            p = Path(f"{d}:\\")
            if p.exists():
                result["dirs"].append({"name": f"{d} 盘", "path": str(p), "is_dir": True})
        home = Path.home()
        for disp, sub in QUICK_FOLDERS:
            p = home / sub
            if p.exists():
                result["dirs"].append({"name": disp, "path": str(p), "is_dir": True})
        return result

    p = Path(path)
    if not p.exists():
        raise HTTPException(status_code=404, detail="目录不存在")
    if p.is_file():
        raise HTTPException(status_code=400, detail="不是目录")
    if p.parent != p:
        result["parent"] = str(p.parent)

    skip_names = {"$RECYCLE.BIN", "System Volume Information", "hiberfil.sys",
                  "pagefile.sys", "swapfile.sys", "Config.Msi", "Recovery"}
    try:
        entries = list(os.scandir(p))
    except PermissionError:
        raise HTTPException(status_code=403, detail="没有权限读取该目录")

    dirs, files = [], []
    for e in entries:
        name = e.name
        if name.startswith(".") or name in skip_names:
            continue
        try:
            if e.is_dir():
                dirs.append({"name": name, "path": e.path, "is_dir": True})
            elif e.is_file():
                ext = Path(name).suffix
                ftype = detect_type(ext)
                if type != "all" and ftype != type:
                    continue
                st = e.stat()
                files.append({
                    "name": name, "path": e.path, "is_dir": False,
                    "type": ftype, "ext": ext.lstrip("."),
                    "size": st.st_size, "size_text": human_size(st.st_size),
                    "mtime": int(st.st_mtime),
                })
        except (PermissionError, OSError):
            continue

    dirs.sort(key=lambda x: x["name"].lower())
    files.sort(key=lambda x: x["name"].lower())
    result["dirs"], result["files"] = dirs, files
    return result


# ---------- 文件名搜索 ----------
SEARCH_MAX_RESULTS = 300
SEARCH_TIME_BUDGET = 8.0  # 单次搜索最长耗时（秒），超时先返回已找到的结果
SEARCH_SKIP_DIRS = {"$RECYCLE.BIN", "System Volume Information", "Windows",
                    "Program Files", "Program Files (x86)", "ProgramData",
                    "Config.Msi", "Recovery", "$WinREAgent", "node_modules",
                    ".git", "AppData", "Temp"}


@app.get("/api/search")
def api_search(q: str, type: str = "all", root: str = "", token: str = ""):
    """按文件名关键字递归搜索（不区分大小写）。

    root 为空时搜索所有磁盘；type 用于按视频/图片/音频/PPT 过滤结果。
    返回结果带上完整路径，前端点击即可直接预览。
    """
    check_token(token)
    kw = q.strip().lower()
    if not kw:
        return {"q": q, "results": [], "truncated": False}

    # 确定搜索起点：指定目录优先，否则遍历所有存在的盘符
    if root:
        rp = Path(root)
        roots = [rp] if rp.is_dir() else []
    else:
        roots = [Path(f"{d}:\\") for d in "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
                 if Path(f"{d}:\\").exists()]

    results = []
    truncated = False
    start = time.time()

    for base in roots:
        if truncated:
            break
        for dirpath, dirnames, filenames in os.walk(base, topdown=True, onerror=lambda e: None):
            # 跳过系统/隐藏/缓存目录，避免搜索过慢
            dirnames[:] = [d for d in dirnames
                           if not d.startswith(".") and d not in SEARCH_SKIP_DIRS]
            for name in filenames:
                if name.startswith(".") or name.startswith("~$"):
                    continue
                if kw not in name.lower():
                    continue
                ext = Path(name).suffix
                ftype = detect_type(ext)
                if type != "all" and ftype != type:
                    continue
                fp = Path(dirpath) / name
                try:
                    st = fp.stat()
                except OSError:
                    continue
                results.append({
                    "name": name, "path": str(fp), "is_dir": False,
                    "type": ftype, "ext": ext.lstrip("."),
                    "size": st.st_size, "size_text": human_size(st.st_size),
                    "mtime": int(st.st_mtime),
                })
                if len(results) >= SEARCH_MAX_RESULTS:
                    truncated = True
                    break
            if truncated or time.time() - start > SEARCH_TIME_BUDGET:
                truncated = True
                break

    results.sort(key=lambda x: x["name"].lower())
    return {"q": q, "results": results, "truncated": truncated}


# ---------- 文件上传 ----------
MAX_UPLOAD_SIZE_PER_FILE = 2 * 1024 * 1024 * 1024   # 单文件上限 2GB（浏览器能扛住即可）


@app.post("/api/upload")
async def api_upload(
    files: list[UploadFile] = File(...),
    token: str = Form(""),
    path: str = Form(""),
    file_paths: list[str] = Form([]),      # 每个文件的相对路径（支持子目录）
):
    """把一个或多个文件保存到 path 目录下。

    file_paths 与 files 一一对应：空表示直接存到 path；带目录则会先创建中间子目录，
    支持浏览器上传"整个文件夹"时保留目录结构。
    """
    check_token(token)
    if not path:
        raise HTTPException(status_code=400, detail="请指定上传目标目录")
    dest = Path(path)
    if not dest.exists() or not dest.is_dir():
        raise HTTPException(status_code=400, detail="目标目录不存在")

    saved, skipped = [], []
    for i, f in enumerate(files):
        # 保留原文件名；file_paths[i] 包含子目录结构（浏览器 webkitdirectory 特性）
        rel = file_paths[i] if i < len(file_paths) and file_paths[i] else f.filename or ""
        rel = rel.replace("\\", "/").lstrip("/")
        if not rel:
            skipped.append({"name": "(空文件名)", "reason": "空文件名"})
            continue
        out = dest / rel
        out.parent.mkdir(parents=True, exist_ok=True)
        try:
            size = 0
            with open(out, "wb") as wf:
                while True:
                    chunk = await f.read(1024 * 1024)   # 每次读 1MB
                    if not chunk:
                        break
                    size += len(chunk)
                    if size > MAX_UPLOAD_SIZE_PER_FILE:
                        raise HTTPException(
                            status_code=413,
                            detail=f"文件 {rel} 超过单文件上限 2GB，已中止本次上传"
                        )
                    wf.write(chunk)
            saved.append({"name": out.name, "path": str(out), "size": size})
        except HTTPException:
            raise
        except Exception as e:
            skipped.append({"name": rel, "reason": str(e)})
        finally:
            await f.close()

    return {"saved": saved, "skipped": skipped, "target": str(dest)}


@app.post("/api/mkdir")
async def api_mkdir(token: str = Form(""), path: str = Form(""), name: str = Form("")):
    """在 path 目录下新建一个名为 name 的子文件夹。"""
    check_token(token)
    if not path:
        raise HTTPException(status_code=400, detail="请指定父目录")
    if not name or not name.strip():
        raise HTTPException(status_code=400, detail="请输入文件夹名称")
    parent = Path(path)
    if not parent.exists() or not parent.is_dir():
        raise HTTPException(status_code=400, detail="父目录不存在")
    # 清理文件名中的非法字符（Windows 不允许的字符）
    safe_name = re.sub(r'[\\/:*?"<>|]', "_", name.strip()).strip(". ")
    if not safe_name:
        raise HTTPException(status_code=400, detail="文件夹名称不合法")
    target = parent / safe_name
    if target.exists():
        raise HTTPException(status_code=409, detail=f"文件夹 {safe_name} 已存在")
    try:
        target.mkdir(parents=False, exist_ok=False)
    except OSError as e:
        raise HTTPException(status_code=500, detail=f"创建失败：{e}")
    return {"ok": True, "path": str(target), "name": safe_name}


# ========== 样品处理（Excel + calc.py） ==========
import json as _json
import shutil
SAMPLE_CACHE = Path("cache/sample")
SAMPLE_CACHE.mkdir(parents=True, exist_ok=True)
SAMPLE_INDEX = SAMPLE_CACHE / "_index.json"
CALC_SCRIPT = Path(r"D:\执行脚本-正式版本\calc.py")
SYSTEM_PYTHON = Path(r"C:\Users\Administrator\python-sdk\python3.13.2\python.exe")

# 内存中的任务表：{job_id: { proc, status, input_name, start_ts, error, output_path, job_dir, log }}
sample_tasks: dict[str, dict] = {}
_sample_lock = threading.Lock()


def _load_index() -> dict:
    """读 JSON 索引（后端重启恢复历史任务信息）。"""
    try:
        if SAMPLE_INDEX.exists():
            return _json.loads(SAMPLE_INDEX.read_text(encoding="utf-8"))
    except Exception:
        pass
    return {}


def _save_index() -> None:
    """把内存任务表（去掉 proc/log 大字段）写入 JSON。"""
    data = {}
    for jid, t in sample_tasks.items():
        data[jid] = {k: v for k, v in t.items() if k not in ("proc", "log")}
    try:
        SAMPLE_INDEX.write_text(_json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    except Exception:
        pass


def _resume_tasks() -> None:
    """启动时从 index 恢复已完成/失败的任务；processing 的标记为 unknown。"""
    global sample_tasks
    idx = _load_index()
    for jid, t in idx.items():
        # 用占位 proc（None），status 若是 processing 但没进程，后端重启后实际已丢失
        t.setdefault("log", "")
        if t.get("status") == "processing":
            t["status"] = "unknown"  # 后端重启后丢失了上下文，标记异常
        sample_tasks[jid] = t


# 程序启动时恢复
_resume_tasks()


def _detect_python() -> str:
    """找到有 pandas 的系统 Python，优先用硬编码路径，fallback 到 PATH 查找。"""
    if SYSTEM_PYTHON.exists():
        return str(SYSTEM_PYTHON)
    for name in ("python", "py"):
        try:
            p = subprocess.run([name, "-c", "import pandas; print(1)"],
                               capture_output=True, text=True, timeout=8)
            if p.returncode == 0 and p.stdout.strip() == "1":
                return name
        except Exception:
            pass
    return "python"


@app.post("/api/sample/submit")
async def api_sample_submit(
    token: str = Form(""),
    file: UploadFile = File(None),
):
    """上传 Excel → 后台调用 calc.py 处理，返回 job_id。"""
    check_token(token)
    if file is None or not file.filename:
        raise HTTPException(status_code=400, detail="请上传 Excel 文件")
    ext = Path(file.filename).suffix.lower()
    if ext not in (".xlsx", ".xls"):
        raise HTTPException(status_code=400, detail="仅支持 .xlsx / .xls 文件")
    if not CALC_SCRIPT.exists():
        raise HTTPException(status_code=500, detail=f"calc.py 不存在：{CALC_SCRIPT}")

    job_id = hashlib.md5(f"{time.time_ns()}{os.urandom(8)}".encode()).hexdigest()[:16]
    job_dir = SAMPLE_CACHE / job_id
    job_dir.mkdir(parents=True, exist_ok=True)
    input_path = job_dir / "2026-task.xlsx"
    output_path = job_dir / "2026-taskoutput.xlsx"

    try:
        with open(input_path, "wb") as f:
            shutil.copyfileobj(file.file, f)
    except Exception as e:
        shutil.rmtree(job_dir, ignore_errors=True)
        raise HTTPException(status_code=500, detail=f"保存文件失败：{e}")
    finally:
        await file.close()

    py_bin = _detect_python()
    try:
        proc = subprocess.Popen(
            [py_bin, str(CALC_SCRIPT)],
            cwd=str(job_dir),
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            text=True, bufsize=1,
        )
    except FileNotFoundError:
        shutil.rmtree(job_dir, ignore_errors=True)
        raise HTTPException(status_code=500, detail=f"找不到 Python 解释器：{py_bin}")

    with _sample_lock:
        sample_tasks[job_id] = {
            "proc": proc,
            "status": "processing",
            "input_name": file.filename,
            "start_ts": time.time(),
            "end_ts": None,
            "error": "",
            "output_path": str(output_path),
            "input_path": str(input_path),
            "job_dir": str(job_dir),
            "log": "",
        }
        _save_index()
        threading.Thread(target=_sample_collect, args=(job_id,), daemon=True).start()

    return {"job_id": job_id}


def _sample_collect(job_id: str):
    """后台线程：读 calc.py 的 stdout，等进程结束后更新状态。"""
    task = sample_tasks.get(job_id)
    if not task:
        return
    proc = task["proc"]
    try:
        for line in proc.stdout:
            with _sample_lock:
                t = sample_tasks.get(job_id)
                if not t:
                    break
                t["log"] += line
                if len(t["log"]) > 20000:
                    t["log"] = t["log"][-20000:]
        proc.wait()
        with _sample_lock:
            t = sample_tasks.get(job_id)
            if not t:
                return
            out = Path(t["output_path"])
            if t.get("status") == "canceled":
                _save_index(); return
            t["end_ts"] = time.time()
            if proc.returncode == 0 and out.exists():
                t["status"] = "done"
            else:
                t["status"] = "failed"
                t["error"] = f"calc.py 返回码 {proc.returncode}，输出文件不存在" if not out.exists() \
                    else f"calc.py 返回码 {proc.returncode}"
            _save_index()
    except Exception as e:
        with _sample_lock:
            t = sample_tasks.get(job_id)
            if t and t.get("status") != "canceled":
                t["status"] = "failed"
                t["error"] = str(e)
                t["end_ts"] = time.time()
                _save_index()


@app.get("/api/sample/status/{job_id}")
async def api_sample_status(job_id: str, token: str = ""):
    """查询样品处理任务状态。"""
    check_token(token)
    with _sample_lock:
        t = sample_tasks.get(job_id)
        if not t:
            raise HTTPException(status_code=404, detail="任务不存在或已过期")
        proc = t.get("proc")
        if t["status"] == "processing" and proc and proc.poll() is not None:
            out = Path(t["output_path"])
            if proc.returncode == 0 and out.exists():
                t["status"] = "done"
            else:
                t["status"] = "failed"
                t["error"] = f"进程已结束（返回码 {proc.returncode}）"
            t["end_ts"] = time.time()
            _save_index()
        elapsed = int(time.time() - t["start_ts"])
        out_exists = Path(t["output_path"]).exists()
        out_size = Path(t["output_path"]).stat().st_size if out_exists else 0
        in_exists = Path(t["input_path"]).exists() if t.get("input_path") else False
        in_size = Path(t["input_path"]).stat().st_size if in_exists else 0
        return {
            "job_id": job_id,
            "status": t["status"],
            "elapsed": elapsed,
            "input_name": t["input_name"],
            "error": t["error"],
            "log_tail": (t.get("log") or "")[-500:],
            "output_exists": out_exists,
            "output_size": out_size,
            "input_exists": in_exists,
            "input_size": in_size,
        }


@app.get("/api/sample/list")
async def api_sample_list(token: str = ""):
    """历史处理列表：按开始时间倒序。"""
    check_token(token)
    # 先把内存里的 processing 任务用轮询逻辑收尾
    with _sample_lock:
        items = []
        for jid, t in sample_tasks.items():
            proc = t.get("proc")
            if t["status"] == "processing" and proc and proc.poll() is not None:
                out = Path(t["output_path"])
                if proc.returncode == 0 and out.exists():
                    t["status"] = "done"
                else:
                    t["status"] = "failed"
                    t["error"] = f"进程已结束（返回码 {proc.returncode}）"
                t["end_ts"] = time.time()
            out_exists = Path(t["output_path"]).exists() if t.get("output_path") else False
            in_exists = Path(t["input_path"]).exists() if t.get("input_path") else False
            items.append({
                "job_id": jid,
                "status": t["status"],
                "input_name": t["input_name"],
                "start_ts": t["start_ts"],
                "end_ts": t.get("end_ts"),
                "input_size": Path(t["input_path"]).stat().st_size if in_exists else 0,
                "output_size": Path(t["output_path"]).stat().st_size if out_exists else 0,
                "input_exists": in_exists,
                "output_exists": out_exists,
            })
        _save_index()
    # 按 start_ts 倒序
    items.sort(key=lambda x: x["start_ts"], reverse=True)
    return {"items": items}


@app.post("/api/sample/cancel/{job_id}")
async def api_sample_cancel(job_id: str, token: str = ""):
    """取消正在处理的样品任务。"""
    check_token(token)
    with _sample_lock:
        t = sample_tasks.get(job_id)
        if not t:
            raise HTTPException(status_code=404, detail="任务不存在")
        if t["status"] != "processing":
            return {"ok": True, "status": t["status"]}
        try:
            proc = t.get("proc")
            if proc:
                proc.terminate()
                try: proc.wait(timeout=3)
                except subprocess.TimeoutExpired: proc.kill()
        except Exception:
            pass
        t["status"] = "canceled"
        t["end_ts"] = time.time()
        _save_index()
        return {"ok": True, "status": "canceled"}


@app.get("/api/sample/download/{job_id}")
async def api_sample_download(job_id: str, token: str = "", kind: str = "output"):
    """下载处理结果；kind=input 下载原始 Excel，kind=output 下载结果。"""
    check_token(token)
    with _sample_lock:
        t = sample_tasks.get(job_id)
    if not t:
        raise HTTPException(status_code=404, detail="任务不存在")
    if kind == "input":
        fp = Path(t.get("input_path", ""))
        if not fp.exists():
            raise HTTPException(status_code=404, detail="原始文件不存在（可能已过期清理）")
        return FileResponse(
            path=str(fp), filename=t["input_name"],
            media_type="application/octet-stream",
        )
    # 默认 output
    if t["status"] != "done":
        raise HTTPException(status_code=400, detail=f"任务状态为 {t['status']}，无法下载结果")
    out = Path(t["output_path"])
    if not out.exists():
        raise HTTPException(status_code=404, detail="输出文件不存在（可能已过期清理）")
    original_stem = Path(t["input_name"]).stem
    download_name = f"{original_stem}_处理结果.xlsx"
    return FileResponse(
        path=str(out), filename=download_name,
        media_type="application/octet-stream",
    )


@app.post("/api/sample/delete")
async def api_sample_delete(body: dict, token: str = ""):
    """删除一个或多个样品任务，同时清理磁盘文件。
    body: {"job_ids": ["id1", "id2", ...]}  或  {"job_id": "single"}
    """
    check_token(token)
    ids = body.get("job_ids") or ([body["job_id"]] if body.get("job_id") else [])
    deleted = []
    with _sample_lock:
        for jid in ids:
            t = sample_tasks.pop(jid, None)
            if not t:
                continue
            # 清理 job 目录
            job_dir = t.get("job_dir") or str(SAMPLE_CACHE / jid)
            shutil.rmtree(job_dir, ignore_errors=True)
            # 如果进程还活着（processing 中），先 kill
            proc = t.get("proc")
            if proc:
                try: proc.kill()
                except Exception: pass
            deleted.append(jid)
        _save_index()
    return {"ok": True, "deleted": deleted}



CHUNK_SIZE = 256 * 1024


def iter_file(fp: Path, start: int, end: int):
    """按字节范围流式读取文件的生成器"""
    with open(fp, "rb") as f:
        f.seek(start)
        remaining = end - start + 1
        while remaining > 0:
            chunk = f.read(min(CHUNK_SIZE, remaining))
            if not chunk:
                break
            remaining -= len(chunk)
            yield chunk


@app.get("/api/file")
def api_file(request: Request, path: str, token: str = "", download: int = 0):
    """提供文件内容，支持 HTTP Range 请求（视频拖动进度条的关键）。

    HEVC/H.265 视频在部分 Android TV WebView 上无法硬解，这里在文件存在后先过一遍
    ensure_h264：检测到 HEVC 就转码为 H.264 + AAC 存到 cache/video_transcode，
    对前端透明，后续的 Range/MIME 都按转码后的缓存文件来处理。
    """
    check_token(token)
    fp = Path(path)
    if not fp.is_file():
        raise HTTPException(status_code=404, detail="文件不存在")
    fp = ensure_h264(fp)  # HEVC 自动转码（命中缓存直接返回原路径）
    size = fp.stat().st_size
    ctype = mimetypes.guess_type(str(fp))[0] or "application/octet-stream"
    # 修正常见扩展名的 MIME
    ext = fp.suffix.lower()
    ctype_fix = {".mkv": "video/x-matroska", ".flv": "video/x-flv",
                 ".m4a": "audio/mp4", ".aac": "audio/aac", ".amr": "audio/amr"}
    ctype = ctype_fix.get(ext, ctype)

    range_header = request.headers.get("range")
    base_headers = {"Accept-Ranges": "bytes"}
    if download:
        # 以附件形式下载（用于浏览器无法内联播放的格式）
        filename = quote(fp.name)
        base_headers["Content-Disposition"] = f"attachment; filename*=UTF-8''{filename}"

    if range_header:
        m = re.match(r"bytes=(\d*)-(\d*)", range_header.strip())
        if m:
            start = int(m.group(1)) if m.group(1) else 0
            end = int(m.group(2)) if m.group(2) else size - 1
            end = min(end, size - 1)
            if start > end or start >= size:
                return Response(status_code=416,
                                headers={"Content-Range": f"bytes */{size}"})
            headers = {"Content-Range": f"bytes {start}-{end}/{size}", **base_headers}
            return StreamingResponse(iter_file(fp, start, end), status_code=206,
                                     media_type=ctype, headers=headers)
    return StreamingResponse(iter_file(fp, 0, size - 1), media_type=ctype,
                             headers=base_headers)


# ---------- 缩略图 ----------
THUMB_SIZE = 180
THUMB_CACHE = CACHE_DIR / "thumbs"


def thumb_key(file_path: str) -> str:
    """根据文件路径+大小+修改时间生成缓存文件名"""
    import hashlib
    st = Path(file_path).stat()
    raw = f"{file_path}|{st.st_size}|{st.st_mtime_ns}"
    return hashlib.md5(raw.encode("utf-8")).hexdigest() + "_t" + str(THUMB_SIZE)


def ensure_pillow():
    """延迟导入 Pillow，避免服务启动时的硬依赖"""
    try:
        from PIL import Image  # type: ignore
        return Image
    except ImportError:
        import subprocess
        subprocess.run([sys.executable, "-m", "pip", "install", "pillow", "--quiet"],
                       check=True, timeout=120)
        from PIL import Image  # type: ignore
        return Image


def ensure_opencv():
    """延迟导入 OpenCV，没有就自动安装（用于视频抽首帧）"""
    try:
        import cv2  # type: ignore
        return cv2
    except ImportError:
        import subprocess
        subprocess.run([sys.executable, "-m", "pip", "install",
                        "opencv-python-headless", "--quiet"],
                       check=True, timeout=180)
        import cv2  # type: ignore
        return cv2


@app.get("/api/thumb")
def api_thumb(path: str, token: str = ""):
    """返回图片/视频的缩略图（带缓存，大小由 THUMB_SIZE 控制）"""
    check_token(token)
    fp = Path(path)
    if not fp.is_file():
        raise HTTPException(status_code=404, detail="文件不存在")

    ext = fp.suffix.lower()
    ftype = detect_type(ext)
    key = thumb_key(str(fp))
    THUMB_CACHE.mkdir(parents=True, exist_ok=True)
    out = THUMB_CACHE / f"{key}.jpg"

    if out.is_file():
        return FileResponse(out, media_type="image/jpeg",
                            headers={"Cache-Control": "public, max-age=86400"})

    Image = ensure_pillow()
    if ftype == "image":
        try:
            with Image.open(fp) as im:
                im.thumbnail((THUMB_SIZE, THUMB_SIZE))
                # 转 RGB 避免 PNG alpha 通道保存为 JPG 报错
                if im.mode in ("RGBA", "P"):
                    bg = Image.new("RGB", im.size, (20, 24, 33))
                    if im.mode == "P":
                        im = im.convert("RGBA")
                    bg.paste(im, mask=im.split()[-1] if im.mode == "RGBA" else None)
                    bg.save(out, "JPEG", quality=82)
                else:
                    im.convert("RGB").save(out, "JPEG", quality=82)
        except Exception as e:
            raise HTTPException(status_code=500, detail=f"图片缩略图生成失败：{e}")
    elif ftype == "video":
        cv2 = ensure_opencv()
        cap = cv2.VideoCapture(str(fp))
        try:
            if cap.isOpened():
                # 跳到 5% 位置抽帧（比首帧更有信息量）
                total = int(cap.get(cv2.CAP_PROP_FRAME_COUNT))
                fps = cap.get(cv2.CAP_PROP_FPS)
                if total > 0 and fps > 0:
                    cap.set(cv2.CAP_PROP_POS_MSEC, max(200, (total / fps) * 500))
                ok, frame = cap.read()
                if ok and frame is not None:
                    frame = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
                    im = Image.fromarray(frame)
                    im.thumbnail((THUMB_SIZE, THUMB_SIZE))
                    im.save(out, "JPEG", quality=82)
                else:
                    raise HTTPException(status_code=500, detail="视频解码失败")
            else:
                raise HTTPException(status_code=500, detail="视频无法打开")
        finally:
            cap.release()
    else:
        raise HTTPException(status_code=400, detail="仅图片和视频支持缩略图")

    return FileResponse(out, media_type="image/jpeg",
                        headers={"Cache-Control": "public, max-age=86400"})


# ---------- Office 文档在线浏览（PPT/Word/Excel/PDF/RTF 等）----------
@app.get("/api/doc/slides")
def api_doc_slides(path: str, token: str = ""):
    """把 Office 文档/PDF 转换为图片并返回每页的访问地址（首次转换可能耗时数十秒）"""
    check_token(token)
    fp = Path(path)
    if fp.suffix.lower() not in OFFICE_EXT:
        raise HTTPException(status_code=400, detail="不是可转换的文档文件")
    if not fp.is_file():
        raise HTTPException(status_code=404, detail="文件不存在")
    import ppt_export
    try:
        key, slides = ppt_export.export_document(str(fp))
    except Exception as e:
        return JSONResponse(status_code=500, content={"detail":
            f"文档转换失败：{e}。请确认本机已安装 Microsoft Office、WPS 或 LibreOffice 其中之一。"})
    urls = [f"/api/doc/slide/{key}/{i}" for i in range(len(slides))]
    return {"total": len(urls), "slides": urls}


@app.get("/api/doc/slide/{key}/{idx}")
def api_doc_slide(key: str, idx: int, token: str = ""):
    """返回转换后的某一页文档图片（idx 从 0 开始，对应文件 slide_{idx+1}.png）"""
    check_token(token)
    if not re.fullmatch(r"[0-9a-f]{16}", key):
        raise HTTPException(status_code=400, detail="非法缓存标识")
    if idx < 0:
        raise HTTPException(status_code=400, detail="页码不合法")
    img = CACHE_DIR / "doc" / key / f"slide_{idx + 1:03d}.png"
    if not img.is_file():
        raise HTTPException(status_code=404, detail="该页不存在")
    return FileResponse(img, media_type="image/png")


# ---------- 纯文本文件浏览（按行分页）----------
TEXT_PAGE_LINES = 80   # 每页显示的行数


@app.get("/api/text")
def api_text(path: str, page: int = 0, token: str = ""):
    """读取纯文本文件并按行分页返回内容。

    - page: 页码（0 起始）
    - 返回: {total, page, lines: [...]} 其中 lines 为该页的行数组（每行一个元素）
    """
    check_token(token)
    fp = Path(path)
    ext = fp.suffix.lower()
    if ext not in TEXT_EXT:
        raise HTTPException(status_code=400, detail="不是可查看的文本文件")
    if not fp.is_file():
        raise HTTPException(status_code=404, detail="文件不存在")
    # 大小上限 20MB，避免极长文件读入内存太慢
    if fp.stat().st_size > 20 * 1024 * 1024:
        raise HTTPException(status_code=413, detail="文件过大（>20MB），暂不支持直接预览")
    # 尝试 UTF-8，失败再回退 GBK（Windows 中文系统常见编码）
    try:
        content = fp.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        try:
            content = fp.read_text(encoding="gbk")
        except Exception:
            content = fp.read_text(encoding="utf-8", errors="replace")
    # 统一换行符，按 \n 分行
    lines = content.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    total = (len(lines) + TEXT_PAGE_LINES - 1) // TEXT_PAGE_LINES
    if total == 0:
        total = 1
    if page < 0 or page >= total:
        raise HTTPException(status_code=400, detail=f"页码越界，共 {total} 页")
    start = page * TEXT_PAGE_LINES
    end = start + TEXT_PAGE_LINES
    return {"total": total, "page": page, "lines": lines[start:end]}


# ---------- 登录与二维码/服务状态 ----------
@app.post("/api/login")
def api_login(payload: dict):
    """校验访问密码，正确则下发访问令牌（新设备首次打开页面时调用）"""
    pw = str(payload.get("password", ""))
    if not PASSWORD_HASH:
        return {"token": TOKEN}  # 未启用密码，直接放行
    if pw and hmac.compare_digest(hash_password(pw), PASSWORD_HASH):
        return {"token": TOKEN}
    time.sleep(0.5)  # 密码错误时轻微延迟，抑制暴力尝试
    raise HTTPException(status_code=401, detail="密码错误，请重试")


@app.get("/api/status")
def api_status(token: str = ""):
    """返回局域网地址与外网隧道地址（新设备打开后需输入访问密码）"""
    check_token(token)
    lan = f"http://{STATE['lan_ip']}:{STATE['port']}/"
    pub = STATE.get("public_url")
    return {"lan_url": lan, "public_url": pub, "tunnel_on": pub is not None,
            "password_on": bool(PASSWORD_HASH)}


@app.get("/api/qr")
def api_qr(u: str = "", token: str = ""):
    """把任意 URL 生成为二维码 PNG 图片"""
    check_token(token)
    if not u:
        raise HTTPException(status_code=400, detail="缺少 URL 参数")
    img = qrcode.make(u)
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    return Response(buf.getvalue(), media_type="image/png")


# ---------- 外网访问（cloudflared 优先，pinggy 兜底） ----------
PINGGY_URL_RE = re.compile(r"https://[A-Za-z0-9\-]+(?:\.[A-Za-z0-9\-]+)*\.pinggy\.(?:io|link)")
CF_URL_RE = re.compile(r"https://[a-z0-9\-]+\.trycloudflare\.com")


def find_cloudflared() -> str:
    """查找 cloudflared.exe 路径（项目目录优先，其次 PATH）"""
    local = BASE_DIR / "cloudflared.exe"
    if local.is_file():
        return str(local)
    from shutil import which
    p = which("cloudflared")
    return p or ""


def _run_tunnel(cmd: list, url_re, timeout: int, name: str):
    """通用隧道执行器：启动进程、解析公网地址、超时/断线自动重连。

    返回 True 表示本次连接成功建立过隧道，False 表示工具不存在或未启用。
    """
    try:
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, encoding="utf-8", errors="ignore")
    except FileNotFoundError:
        return False

    STATE["public_url"] = None
    got_url = threading.Event()

    def _read():
        """逐行读取隧道输出，解析公网地址并刷新二维码"""
        for line in proc.stdout:
            print(f"[{name}]", line.rstrip())
            m = url_re.search(line)
            if m:
                url = m.group(0).rstrip(".")
                STATE["public_url"] = f"{url}/"  # 新设备打开后需输入访问密码
                got_url.set()
                print_qr("外网访问（手机任意网络可打开）", STATE["public_url"])

    threading.Thread(target=_read, daemon=True).start()

    if not got_url.wait(timeout):
        if proc.poll() is None:
            proc.kill()
        print(f"[{name}] 连接超时（{timeout} 秒未获得公网地址），将切换/重试。")
        return None  # None 表示尝试了但未成功，需要 fallback 或重试
    proc.wait()
    return True


def tunnel_worker():
    """后台线程：维持外网隧道（优先 cloudflared，失败则 pinggy），断线自动重连"""
    port = STATE["port"]
    cf = find_cloudflared()

    while not _stop_event.is_set():
        # 优先 cloudflared（Cloudflare 基础设施，国内访问更稳定）
        if cf:
            print(f"[外网] 使用 cloudflared 建立隧道（{cf}）...")
            cmd = [cf, "tunnel", "--url", f"http://localhost:{port}",
                   "--no-autoupdate", "--protocol", "http2"]
            result = _run_tunnel(cmd, CF_URL_RE, 45, "cloudflared")
            if result is True and not _stop_event.is_set():
                print("[外网] cloudflared 隧道已断开，3 秒后重连（地址会变化）...")
                _stop_event.wait(3)
                continue
            if result is None and not _stop_event.is_set():
                print("[外网] cloudflared 失败，2 秒后尝试 pinggy 作为备选...")
                _stop_event.wait(2)

        # 备选 pinggy（免注册 ssh 隧道）
        print("[外网] 使用 pinggy 建立隧道...")
        cmd = ["ssh", "-o", "StrictHostKeyChecking=no", "-o", "ServerAliveInterval=30",
               "-o", "ConnectTimeout=15", "-p", "443",
               "-R0:localhost:%d" % port, "free.pinggy.io"]
        result = _run_tunnel(cmd, PINGGY_URL_RE, 45, "pinggy")
        if result is False:
            print("[外网] 未找到 ssh 命令，无法使用 pinggy。可在 Windows 设置 -> "
                  "应用 -> 可选功能 中安装 OpenSSH 客户端。")
            return
        if result is True and not _stop_event.is_set():
            print("[外网] pinggy 隧道已断开，3 秒后重连（地址会变化）...")
            _stop_event.wait(3)
            continue
        if result is None and not _stop_event.is_set():
            print("[外网] pinggy 也未成功，10 秒后重新尝试 cloudflared...")
            _stop_event.wait(10)


def print_qr(title: str, url: str):
    """在控制台打印访问地址和 ASCII 二维码，并保存二维码图片到项目目录"""
    print("\n" + "=" * 56)
    print(f"  {title}")
    print(f"  {url}")
    print("=" * 56)
    qr = qrcode.QRCode(border=1)
    qr.add_data(url)
    qr.make()
    try:
        qr.print_ascii(invert=True)
    except Exception:
        # 控制台编码（如 GBK）不支持二维码块字符时直接跳过 ASCII 输出，
        # 避免打印二维码失败导致整个服务启动中断
        pass
    try:
        fname = "二维码_外网.png" if "外网" in title else "二维码_局域网.png"
        qrcode.make(url).save(BASE_DIR / fname)
        if hasattr(os, "startfile"):
            os.startfile(BASE_DIR / fname)  # 自动弹出二维码图片，方便手机扫描
    except Exception:
        pass


def print_banner_when_ready(server):
    """等待 Web 服务就绪后在控制台打印扫码信息（二维码图片会自动弹出）"""
    import time
    for _ in range(100):
        if getattr(server, "started", False):
            break
        time.sleep(0.1)
    lan_url = f"http://{STATE['lan_ip']}:{STATE['port']}/"
    print("\n手机请扫描下方二维码（或浏览器输入地址）访问本电脑文件")
    print_qr("局域网访问（手机需与电脑连同一 WiFi）", lan_url)
    if PASSWORD_HASH:
        print("提示：已启用访问密码，新设备打开页面后需输入密码。修改密码：python app.py --password=新密码")
    else:
        print("提示：尚未设置访问密码（任何人拿到链接即可访问）。设置：python app.py --password=密码")
    print("提示：首次启动如 Windows 弹出防火墙提示，请勾选允许「专用网络」。")
    print("提示：视频格式建议 MP4(H.264)，浏览器兼容性最好；MKV/AVI 等可能无法播放。")


def main():
    """程序入口：解析参数、按需启动外网隧道线程并阻塞运行 Web 服务"""
    # 后台运行时 stdout 为块缓冲，改为行缓冲保证二维码/日志实时可见；
    # errors="replace" 防止控制台编码不支持某些字符时抛异常导致启动失败
    try:
        sys.stdout.reconfigure(line_buffering=True, errors="replace")
        sys.stderr.reconfigure(line_buffering=True, errors="replace")
    except Exception:
        pass
    parser = argparse.ArgumentParser(description="手机扫码查看/播放 PC 文件")
    parser.add_argument("--port", type=int, default=8000, help="服务端口，默认 8000")
    parser.add_argument("--tunnel", action="store_true", help="开启外网访问（cloudflared 优先，pinggy 兜底）")
    parser.add_argument("--password", default=None, metavar="密码", help="设置/修改访问密码并退出")
    args = parser.parse_args()

    if args.password is not None:
        set_password(args.password.strip())
        print(f"访问密码已设置/更新（保存为摘要，不存明文），可正常启动服务。")
        return

    port = find_free_port(args.port)
    STATE["port"] = port
    STATE["lan_ip"] = get_lan_ip()

    import uvicorn
    config = uvicorn.Config(app, host="0.0.0.0", port=port, log_level="warning")
    server = uvicorn.Server(config)

    if args.tunnel:
        print("\n正在建立外网隧道（pinggy 免费通道，无需注册）...")
        threading.Thread(target=tunnel_worker, daemon=True).start()

    threading.Thread(target=print_banner_when_ready, args=(server,), daemon=True).start()
    server.run()  # 主线程阻塞运行，Ctrl+C 可退出
    _stop_event.set()


if __name__ == "__main__":
    main()


