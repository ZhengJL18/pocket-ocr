#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
PaddleOCR 官方在线 —— 大文件（电子课本等）PC 端并发批处理

流程：PDF 按体积/页数拆块 → 并发提交异步任务 → 轮询 → 下载 JSONL → 重新编排为 Markdown/纯文本。
- 不需要手机参与（令牌只在本机读取，不打印、不写入输出目录）
- 断点续跑：state.json 记录每块的任务号与状态，重跑不会重复消耗额度
- 令牌来源（三选一）：--token-file  >  环境变量 PADDLEOCR_ACCESS_TOKEN  >  ~/.paddleocr/token.txt（一行）

用法：
  python tools/paddle_batch_ocr.py book.pdf -o out/book
  python tools/paddle_batch_ocr.py book.pdf --model PP-OCRv6 --workers 4 --pages 1-120
  python tools/paddle_batch_ocr.py scans_dir/ -o out/scans
  python tools/paddle_batch_ocr.py book.pdf --plan          # 只拆分并打印计划，不联网
  python tools/paddle_batch_ocr.py --selftest               # 离线自测解析与拆分逻辑
"""
import argparse
import base64
import concurrent.futures
import hashlib
import io
import json
import os
import re
import sys
import tempfile
import threading
import time
from pathlib import Path

try:
    import requests
except Exception:  # pragma: no cover
    requests = None

JOB_URL = "https://paddleocr.aistudio-app.com/api/v2/ocr/jobs"
DEFAULT_MODEL = "PaddleOCR-VL-1.8"
IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".webp", ".bmp", ".tif", ".tiff"}
MAX_FREE_PAGES_PER_DAY = 3000

# ---------------------------------------------------------------- 异常


class AuthError(Exception):
    pass


class QuotaError(Exception):
    pass


class TransientError(Exception):
    pass


# ---------------------------------------------------------------- 令牌


def default_token_path():
    return Path.home() / ".paddleocr" / "token.txt"


def load_token(args):
    if getattr(args, "token_file", None):
        p = Path(args.token_file).expanduser()
        if p.exists():
            return _clean_token(p.read_text(encoding="utf-8-sig"))
        raise SystemExit(f"读不到令牌文件：{p}")
    env = os.environ.get("PADDLEOCR_ACCESS_TOKEN", "").strip()
    if env:
        return _clean_token(env)
    p = default_token_path()
    if p.exists():
        return _clean_token(p.read_text(encoding="utf-8-sig"))
    raise SystemExit(
        "未找到 AI Studio 访问令牌。\n"
        "  在 https://aistudio.baidu.com/usercenter/token 复制访问令牌，然后任选其一：\n"
        "  1) 写入文件（一行）：" + str(p) + "\n"
        "  2) 设置环境变量 PADDLEOCR_ACCESS_TOKEN\n"
        "  3) 运行时加 --token-file 路径\n"
    )


def _clean_token(s):
    t = "".join(str(s).split())
    if not t:
        raise SystemExit("令牌为空")
    return t


# ---------------------------------------------------------------- 分页选择


def parse_pages(expr, total):
    """'1-120' / '1,3,5-9' / None → 排序后的 1-based 页码列表"""
    if not expr:
        return list(range(1, total + 1))
    out = set()
    for part in str(expr).split(","):
        part = part.strip()
        if not part:
            continue
        m = re.fullmatch(r"(\d+)\s*-\s*(\d+)", part)
        if m:
            a, b = int(m.group(1)), int(m.group(2))
            if a > b:
                a, b = b, a
            for x in range(a, b + 1):
                if 1 <= x <= total:
                    out.add(x)
        elif part.isdigit():
            x = int(part)
            if 1 <= x <= total:
                out.add(x)
        else:
            raise SystemExit(f"--pages 写法不对：{part}（示例 1-120 或 1,3,5-9）")
    if not out:
        raise SystemExit(f"--pages {expr} 没有落在 1..{total} 范围内")
    return sorted(out)


# ---------------------------------------------------------------- PDF 拆分


def _write_pdf(reader, page_indices):
    from pypdf import PdfWriter
    w = PdfWriter()
    for i in page_indices:
        w.add_page(reader.pages[i])
    bio = io.BytesIO()
    w.write(bio)
    return bio.getvalue()


def split_pdf(pdf_path, max_bytes, max_pages, selected_pages):
    """把 PDF 的选中页拆成若干块；返回 [{'pages': [全局页码...], 'bytes': b'...'}]（按页码升序）"""
    from pypdf import PdfReader
    reader = PdfReader(str(pdf_path))
    total = len(reader.pages)
    idxs = [p - 1 for p in selected_pages]
    avg = max(os.path.getsize(pdf_path) / max(total, 1), 1024)

    queue, cur = [], []
    for i in idxs:
        cur.append(i)
        if len(cur) >= max_pages or len(cur) * avg >= max_bytes:
            queue.append(cur)
            cur = []
    if cur:
        queue.append(cur)

    chunks = []
    while queue:
        pages = queue.pop(0)
        data = _write_pdf(reader, pages)
        if len(data) > max_bytes and len(pages) > 1:
            mid = len(pages) // 2
            queue.insert(0, pages[mid:])
            queue.insert(0, pages[:mid])
            continue
        chunks.append({
            "pages": [i + 1 for i in pages],
            "bytes": data,
            "filename": "part_%04d.pdf" % len(chunks),
            "mime": "application/pdf",
        })
    chunks.sort(key=lambda c: c["pages"][0])
    for k, c in enumerate(chunks, 1):
        c["filename"] = "part_%04d.pdf" % k
    return chunks, total


# ---------------------------------------------------------------- 图片输入


def image_to_jpeg(path):
    from PIL import Image
    im = Image.open(path)
    im = im.convert("RGB")
    w, h = im.size
    m = max(w, h)
    if m > 2000:
        s = 2000.0 / m
        im = im.resize((max(1, int(w * s)), max(1, int(h * s))))
    buf = io.BytesIO()
    im.save(buf, format="JPEG", quality=86)
    return buf.getvalue()


def build_image_chunks(paths, max_bytes, max_pages, selected_pages):
    """图片列表按页拆块：每块 1 张图（也可多图合并，这里保持 1 图 1 任务，并发更均匀）"""
    total = len(paths)
    chunks = []
    for pg in selected_pages:
        p = paths[pg - 1]
        data = image_to_jpeg(p)
        chunks.append({
            "pages": [pg],
            "bytes": data,
            "filename": "p%04d.jpg" % pg,
            "mime": "image/jpeg",
        })
    return chunks, total


def collect_input(path, max_bytes, max_pages, page_expr):
    """返回 (chunks, total_pages, selected_pages, input_hash)"""
    p = Path(path)
    if not p.exists():
        raise SystemExit(f"输入不存在：{p}")
    if p.is_dir():
        files = sorted([x for x in p.iterdir() if x.is_file() and x.suffix.lower() in IMAGE_EXTS],
                       key=lambda x: x.name.lower())
        if not files:
            raise SystemExit(f"目录下没有图片（支持 {sorted(IMAGE_EXTS)}）")
        total = len(files)
        selected = parse_pages(page_expr, total)
        chunks, _ = build_image_chunks(files, max_bytes, max_pages, selected)
        h = hashlib.sha1()
        for f in files:
            h.update(f.name.encode("utf-8"))
            h.update(str(f.stat().st_size).encode())
        return chunks, total, selected, h.hexdigest()
    if p.suffix.lower() == ".pdf":
        from pypdf import PdfReader
        total = len(PdfReader(str(p)).pages)
        selected = parse_pages(page_expr, total)
        chunks, _ = split_pdf(p, max_bytes, max_pages, selected)
        h = hashlib.sha1(p.read_bytes()).hexdigest()
        return chunks, total, selected, h
    if p.suffix.lower() in IMAGE_EXTS:
        total = 1
        selected = parse_pages(page_expr, total)
        chunks, _ = build_image_chunks([p], max_bytes, max_pages, selected)
        return chunks, total, selected, hashlib.sha1(p.read_bytes()).hexdigest()
    raise SystemExit(f"不支持的输入类型：{p.name}（支持 PDF、图片目录、单张图片）")


# ---------------------------------------------------------------- 结果解析（与 App 端同逻辑）


def collect_rec_texts(node, out):
    if isinstance(node, dict):
        rt = node.get("rec_texts")
        if isinstance(rt, list):
            for x in rt:
                s = str(x)
                if s.strip():
                    out.append(s)
        for k, v in node.items():
            if k == "rec_texts":
                continue
            if isinstance(v, str) and v.lstrip().startswith("{"):
                try:
                    collect_rec_texts(json.loads(v), out)
                    continue
                except Exception:
                    pass
            if isinstance(v, (dict, list)):
                collect_rec_texts(v, out)
    elif isinstance(node, list):
        for v in node:
            collect_rec_texts(v, out)


def collect_markdown(node, out, images=None):
    if isinstance(node, dict):
        md = node.get("markdown")
        if isinstance(md, dict):
            t = md.get("text")
            if isinstance(t, str) and t.strip():
                out.append(t)
            if images is not None:
                im = md.get("images")
                if isinstance(im, dict):
                    for k, v in im.items():
                        if isinstance(k, str) and isinstance(v, str) and v.strip():
                            images[k] = v.strip()
        for k, v in node.items():
            if k == "markdown":
                continue
            if isinstance(v, (dict, list)):
                collect_markdown(v, out, images)
    elif isinstance(node, list):
        for v in node:
            collect_markdown(v, out, images)


def page_text_from_result(obj):
    rec = []
    collect_rec_texts(obj, rec)
    if rec:
        return "\n".join(s.strip() for s in rec if s.strip())
    md = []
    collect_markdown(obj, md)
    return "\n\n".join(s.strip("\n").strip() for s in md if s.strip())


def page_images_from_result(obj):
    """PaddleOCR-VL 的 result.layoutParsingResults[].markdown.images：{相对路径: 图片URL或dataURI}"""
    md = []
    imgs = {}
    collect_markdown(obj, md, imgs)
    return imgs


def expand_result_pages(res):
    """
    官方 JSONL 每行可能装多页：实测 PDF 每行 4 页，result.layoutParsingResults 是一个 4 项数组
    （dataInfo.numPages=4，每项一页，各带自己的 markdown/images）。这里拆成每页一个对象。
    PP-OCR 系列同理按 result.ocrResults 的每项拆页。
    """
    if not isinstance(res, dict):
        return [res]
    lpr = res.get("layoutParsingResults")
    if isinstance(lpr, list) and len(lpr) > 1:
        return [{"layoutParsingResults": [it], "dataInfo": res.get("dataInfo")} for it in lpr]
    ocr = res.get("ocrResults")
    if isinstance(ocr, list) and len(ocr) > 1:
        return [{"ocrResults": [it], "dataInfo": res.get("dataInfo")} for it in ocr]
    return [res]


def parse_jsonl(text):
    pages = []
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except Exception:
            continue
        res = obj.get("result", obj) if isinstance(obj, dict) else obj
        pages.extend(expand_result_pages(res))
    return pages


def strip_markdown(s):
    s = re.sub(r"<!--.*?-->", "", s, flags=re.S)
    s = re.sub(r"!\[[^\]]*\]\([^)]*\)", "", s)
    s = re.sub(r"<img\b[^>]*>", "", s, flags=re.I)
    s = re.sub(r"\n{3,}", "\n\n", s)
    return s.strip()


# ---------------------------------------------------------------- 状态持久化


class State:
    def __init__(self, path, payload):
        self.path = Path(path)
        self.data = payload
        self.lock = threading.Lock()

    @classmethod
    def load(cls, path, input_hash, model, total_pages):
        path = Path(path)
        fresh = {"version": 1, "input_sha1": input_hash, "model": model, "total_pages": total_pages, "chunks": {}}
        if path.exists():
            try:
                old = json.loads(path.read_text(encoding="utf-8"))
            except Exception:
                old = None
            if old and old.get("input_sha1") == input_hash and old.get("model") == model:
                old.setdefault("chunks", {})
                old["total_pages"] = total_pages
                return cls(path, old)
            if old:
                bak = path.with_name(f"state.prev.{int(time.time())}.json")
                path.replace(bak)
                print(f"[提示] 旧 state.json 与本次输入/模型不一致，已备份为 {bak.name}，重新开始")
        return cls(path, fresh)

    def save(self):
        tmp = self.path.with_suffix(".json.tmp")
        tmp.write_text(json.dumps(self.data, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, self.path)


# ---------------------------------------------------------------- HTTP


def optional_payload_for(model):
    m = (model or "").upper()
    if "VL" in m or "STRUCTURE" in m:
        return {"useDocOrientationClassify": False, "useDocUnwarping": False, "useChartRecognition": False}
    return {"useDocOrientationClassify": False, "useDocUnwarping": False, "useTextlineOrientation": False}


def _classify_http(resp, what):
    code = resp.status_code
    if code in (401, 403):
        raise AuthError(f"{what}：鉴权失败 HTTP {code}（访问令牌无效或无权限）")
    if code == 429:
        raise QuotaError(f"{what}：今日免费额度已用完或被限流 HTTP 429")
    if code == 413:
        raise RuntimeError(f"{what}：文件过大 HTTP 413")
    if code == 422:
        raise RuntimeError(f"{what}：参数错误 HTTP 422：{resp.text[:200]}")
    if code >= 500:
        raise TransientError(f"{what}：服务端 HTTP {code} {resp.text[:120]}")
    if code != 200:
        raise RuntimeError(f"{what}：HTTP {code} {resp.text[:200]}")


def with_retry(fn, log, tries=6, base=3.0):
    delay = base
    for i in range(tries):
        try:
            return fn()
        except TransientError as e:
            if i == tries - 1:
                raise
            log(f"  临时错误，{delay:.0f}s 后重试（{i + 1}/{tries - 1}）：{e}")
            time.sleep(delay)
            delay = min(delay * 2, 30)


def new_session():
    s = requests.Session()
    s.headers.update({"User-Agent": "PocketOCR-Batch/1.0"})
    return s


def submit_chunk(session, token, model, chunk, log):
    payload = optional_payload_for(model)

    def once():
        try:
            r = session.post(
                JOB_URL,
                headers={"Authorization": f"Bearer {token}"},
                data={"model": model, "optionalPayload": json.dumps(payload)},
                files={"file": (chunk["filename"], chunk["bytes"], chunk["mime"])},
                timeout=(20, 180),
            )
        except (requests.ConnectionError, requests.Timeout) as e:
            raise TransientError(f"提交连接异常：{e.__class__.__name__}")
        _classify_http(r, "提交任务")
        try:
            j = r.json()
        except Exception:
            raise RuntimeError(f"提交任务返回不是 JSON：{r.text[:200]}")
        if j.get("code", 0) != 0:
            raise RuntimeError(f"提交任务失败：{j.get('msg')}（code {j.get('code')}）")
        job_id = ((j.get("data") or {}).get("jobId")) or ""
        if not job_id:
            raise RuntimeError("提交任务成功但未返回 jobId")
        return job_id

    return with_retry(once, log)


def wait_job(session, token, job_id, interval, timeout, log, tag):
    deadline = time.time() + timeout
    last_note = 0

    def query():
        try:
            r = session.get(f"{JOB_URL}/{job_id}", headers={"Authorization": f"Bearer {token}"}, timeout=(20, 60))
        except (requests.ConnectionError, requests.Timeout) as e:
            raise TransientError(f"查询连接异常：{e.__class__.__name__}")
        _classify_http(r, "查询任务")
        try:
            return r.json()
        except Exception:
            raise RuntimeError(f"查询任务返回不是 JSON：{r.text[:200]}")

    while True:
        if time.time() > deadline:
            raise TimeoutError("任务等待超时")
        j = with_retry(query, log)
        if j.get("code", 0) != 0:
            raise RuntimeError(f"查询任务失败：{j.get('msg')}（code {j.get('code')}）")
        data = j.get("data") or {}
        st = data.get("state")
        if st == "done":
            return data
        if st == "failed":
            raise RuntimeError(f"任务失败：{data.get('errorMsg') or '未知原因'}")
        now = time.time()
        if now - last_note >= 10:
            last_note = now
            prog = data.get("extractProgress") or {}
            if prog.get("totalPages"):
                log(f"{tag} {st} {prog.get('extractedPages', 0)}/{prog.get('totalPages')}")
            else:
                log(f"{tag} {st or '等待中'}")
        time.sleep(interval)


def fetch_jsonl(session, url):
    def once():
        try:
            r = session.get(url, timeout=(20, 180))
        except (requests.ConnectionError, requests.Timeout) as e:
            raise TransientError(f"下载结果连接异常：{e.__class__.__name__}")
        if r.status_code >= 500:
            raise TransientError(f"下载结果 HTTP {r.status_code}")
        r.raise_for_status()
        return r.text

    return with_retry(once, lambda *_: None)


def safe_image_name(name):
    name = re.sub(r"[^A-Za-z0-9._-]+", "_", name or "").strip("._")
    return name or "image.jpg"


def download_image(session, url, dest):
    """下载 markdown.images 里的图片到本地（支持 https URL 与 data URI），已存在则跳过。"""
    if dest.exists() and dest.stat().st_size > 0:
        return True
    dest.parent.mkdir(parents=True, exist_ok=True)

    def once():
        if url.startswith("data:"):
            b64 = url.split(";base64,", 1)[1] if ";base64," in url else url.partition(",")[2]
            return base64.b64decode(b64)
        try:
            r = session.get(url, timeout=(20, 120))
        except (requests.ConnectionError, requests.Timeout) as e:
            raise TransientError(f"下载图片连接异常：{e.__class__.__name__}")
        if r.status_code >= 500:
            raise TransientError(f"下载图片 HTTP {r.status_code}")
        r.raise_for_status()
        return r.content

    data = with_retry(once, lambda *_: None)
    if not data:
        return False
    tmp = dest.with_name(dest.name + ".tmp")
    tmp.write_bytes(data)
    os.replace(tmp, dest)
    return True


# ---------------------------------------------------------------- 单块处理


def process_chunk(state, token, model, chunk, out_dir, cfg, log):
    key = str(chunk["index"])
    pages = chunk["pages"]
    pages_dir = out_dir / "pages"
    with state.lock:
        entry = dict(state.data["chunks"].get(key, {}))
    good_files = entry.get("state") == "done" and all(
        (pages_dir / f"p{p:04d}.md").exists() for p in pages
    )
    if good_files:
        log(f"[块{chunk['index']}] 已完成，跳过（第 {pages[0]}-{pages[-1]} 页）")
        return "skipped"

    session = new_session()
    job_id = entry.get("job_id") if entry.get("state") in ("submitted", "done") else None
    if not job_id:
        job_id = submit_chunk(session, token, model, chunk, log)
        with state.lock:
            state.data["chunks"][key] = {
                "page_start": pages[0],
                "page_end": pages[-1],
                "page_count": len(pages),
                "job_id": job_id,
                "state": "submitted",
            }
            state.save()
        log(f"[块{chunk['index']}] 已提交 第 {pages[0]}-{pages[-1]} 页 job={job_id}")
    else:
        log(f"[块{chunk['index']}] 续跑已有任务 job={job_id}")

    t0 = time.time()
    tag = f"[块{chunk['index']}]"
    try:
        data = wait_job(session, token, job_id, cfg["interval"], cfg["timeout"], log, tag)
        json_url = ((data.get("resultUrl") or {}).get("jsonUrl")) or ""
        if not json_url:
            raise RuntimeError("任务完成但没有 resultUrl.jsonUrl")
        page_objs = parse_jsonl(fetch_jsonl(session, json_url))
        if len(page_objs) != len(pages):
            log(f"{tag} [警告] 返回 {len(page_objs)} 页，预期 {len(pages)} 页，按顺序对应，缺的留空")
        imgs_dir = out_dir / "imgs"
        imgs_ok = 0
        imgs_total = 0
        for i, pg in enumerate(pages):
            obj = page_objs[i] if i < len(page_objs) else None
            txt = page_text_from_result(obj) if obj is not None else ""
            imgs = page_images_from_result(obj) if obj is not None else {}
            imgs_total += len(imgs)
            for rel, url in imgs.items():
                new_name = f"p{pg:04d}_{safe_image_name(Path(rel).name)}"
                try:
                    ok = download_image(session, url, imgs_dir / new_name)
                except Exception as e:
                    log(f"{tag} [警告] 第 {pg} 页图片下载失败 {new_name}：{str(e)[:120]}")
                    continue
                if ok:
                    imgs_ok += 1
                    # 逐页文件在 pages/ 下，引用 ../imgs/；汇总 full.md 时再改回 imgs/
                    txt = txt.replace(f'src="{rel}"', f'src="../imgs/{new_name}"')
                    txt = txt.replace(f"src='{rel}'", f"src='../imgs/{new_name}'")
            (pages_dir / f"p{pg:04d}.md").write_text(txt, encoding="utf-8")
        if imgs_total:
            log(f"{tag} 图片本地化 {imgs_ok}/{imgs_total} 张")
    except (AuthError, QuotaError):
        raise
    except Exception as e:
        with state.lock:
            state.data["chunks"].setdefault(key, {})
            state.data["chunks"][key].update({"state": "failed", "error": str(e)[:300]})
            state.data["chunks"][key].pop("job_id", None)
            state.save()
        raise

    with state.lock:
        state.data["chunks"].setdefault(key, {})
        state.data["chunks"][key].update({
            "state": "done",
            "job_id": job_id,
            "pages_done": len(pages),
            "images_done": imgs_ok,
            "elapsed_sec": round(time.time() - t0, 1),
        })
        state.data["chunks"][key].pop("error", None)
        state.save()
    log(f"{tag} 完成 第 {pages[0]}-{pages[-1]} 页，用时 {time.time() - t0:.0f}s")
    return "done"


# ---------------------------------------------------------------- 汇总编排


def assemble(out_dir, selected_pages, meta):
    pages_dir = out_dir / "pages"
    blocks = []
    missing = []
    for pg in selected_pages:
        f = pages_dir / f"p{pg:04d}.md"
        t = f.read_text(encoding="utf-8").strip() if f.exists() else ""
        if t:
            # 逐页 md 引用 ../imgs/，汇总到输出根目录的 full.md 时改回 imgs/
            t = t.replace('src="../imgs/', 'src="imgs/').replace("src='../imgs/", "src='imgs/")
            blocks.append(f"<!-- page {pg} -->\n\n{t}")
        else:
            missing.append(pg)
    (out_dir / "full.md").write_text("\n\n---\n\n".join(blocks) + "\n", encoding="utf-8")
    plain_parts = []
    for b in blocks:
        b = re.sub(r"<!--.*?-->", "", b, flags=re.S)
        plain_parts.append(b.strip())
    (out_dir / "full.txt").write_text(strip_markdown("\n\n---\n\n".join(plain_parts)) + "\n", encoding="utf-8")
    meta["pages_with_text"] = len(blocks)
    meta["missing_pages"] = missing
    meta["out_files"] = ["full.md", "full.txt", "meta.json", "pages/pNNNN.md", "imgs/（若有图）"]
    (out_dir / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")


# ---------------------------------------------------------------- 自测


def run_selftest():
    # 一行两页（模拟官方 PDF 每行多页：layoutParsingResults 数组每项一页）
    vl = json.dumps({"result": {"layoutParsingResults": [
        {"markdown": {"text": "# 第一章 函数\n\n公式 $a^2+b^2=c^2$\n\n<img src=\"imgs/fig1.jpg\" />", "images": {"imgs/fig1.jpg": "https://example.com/fig1.jpg", "imgs/fig2.jpg": "data:image/png;base64,iVBORw0KGgo="}}, "outputImages": {}},
        {"markdown": {"text": "# 第二章 极限\n\n第二页内容", "images": {"imgs/fig3.jpg": "https://example.com/fig3.jpg"}}, "outputImages": {}},
    ], "dataInfo": {"numPages": 2, "width": 100, "height": 200}}})
    pp_dict = json.dumps({"result": {"ocrResults": [{"prunedResult": {"rec_texts": ["华南理工大学", "自动化科学与工程学院"], "rec_scores": [0.99, 0.98]}, "ocrImage": "https://x/y.jpg"}], "dataInfo": {"type": "pdf"}}})
    pp_str = json.dumps({"result": {"ocrResults": [{"prunedResult": json.dumps({"rec_texts": ["第一行", "第二行"]})}]}})
    pages = parse_jsonl(vl + "\n" + pp_dict + "\n" + pp_str + "\n")
    assert len(pages) == 4, len(pages)
    t1 = page_text_from_result(pages[0])
    assert t1.startswith("# 第一章 函数") and "$a^2+b^2=c^2$" in t1, t1
    imgs = page_images_from_result(pages[0])
    assert list(imgs.keys()) == ["imgs/fig1.jpg", "imgs/fig2.jpg"], imgs
    t1b = page_text_from_result(pages[1])
    assert t1b.startswith("# 第二章 极限"), t1b
    assert list(page_images_from_result(pages[1]).keys()) == ["imgs/fig3.jpg"]
    assert page_images_from_result(pages[2]) == {}, "PP-OCR 结果不应有图"
    t2 = page_text_from_result(pages[2])
    assert t2 == "华南理工大学\n自动化科学与工程学院", repr(t2)
    t3 = page_text_from_result(pages[3])
    assert t3 == "第一行\n第二行", repr(t3)
    assert parse_pages("1-3,5", 10) == [1, 2, 3, 5]
    assert parse_pages(None, 3) == [1, 2, 3]
    assert safe_image_name("img_in_image_box_4_618.jpg") == "img_in_image_box_4_618.jpg"
    assert safe_image_name("..\\a b/c?.jpg") == "a_b_c_.jpg", safe_image_name("..\\a b/c?.jpg")

    # 用 PIL 生成 5 页 PDF 验证拆分与结果编排
    try:
        from PIL import Image
        from pypdf import PdfReader
        with tempfile.TemporaryDirectory() as td:
            td = Path(td)
            imgs = []
            for i in range(5):
                im = Image.new("RGB", (400, 600), "white")
                imgs.append(im)
            pdf = td / "t.pdf"
            imgs[0].save(str(pdf), save_all=True, append_images=imgs[1:])
            total = len(PdfReader(str(pdf)).pages)
            assert total == 5, total
            chunks, total = split_pdf(pdf, 1024 * 1024, 2, [1, 2, 3, 4, 5])
            assert [c["pages"] for c in chunks] == [[1, 2], [3, 4], [5]], [c["pages"] for c in chunks]
            chunks2, _ = split_pdf(pdf, 1024 * 1024, 2, [1, 3, 5])
            assert [c["pages"] for c in chunks2] == [[1, 3], [5]], [c["pages"] for c in chunks2]
            # 小体积上限强制再拆
            chunks3, _ = split_pdf(pdf, 900, 10, [1, 2, 3, 4, 5])
            assert sum(len(c["pages"]) for c in chunks3) == 5
            # 汇总编排
            out = td / "out"
            (out / "pages").mkdir(parents=True)
            for pg in (1, 2, 3):
                (out / "pages" / f"p{pg:04d}.md").write_text(f"第{pg}页内容", encoding="utf-8")
            (out / "pages" / "p0002.md").write_text('第2页 <img src="../imgs/p0002_fig.jpg" />', encoding="utf-8")
            assemble(out, [1, 2, 3, 4], {"input": "t.pdf"})
            md = (out / "full.md").read_text(encoding="utf-8")
            assert "<!-- page 3 -->" in md and "第3页内容" in md
            assert 'src="imgs/p0002_fig.jpg"' in md, "full.md 应把 ../imgs/ 改成 imgs/"
            txt = (out / "full.txt").read_text(encoding="utf-8")
            assert "<img" not in txt, txt
            meta = json.loads((out / "meta.json").read_text(encoding="utf-8"))
            assert meta["missing_pages"] == [4] and meta["pages_with_text"] == 3, meta
    except ImportError:
        print("（跳过 PDF 拆分测试：pypdf 未安装）")

    print("selftest OK")


# ---------------------------------------------------------------- 入口


def main():
    ap = argparse.ArgumentParser(description="PaddleOCR 官方在线 大文件并发批处理（PC 端）")
    ap.add_argument("input", nargs="?", help="PDF 文件 / 图片目录 / 单张图片")
    ap.add_argument("-o", "--out", help="输出目录（默认 out/<输入文件名>）")
    ap.add_argument("--model", default=DEFAULT_MODEL, help="模型：PaddleOCR-VL-1.8（默认，输出 markdown）/ PP-OCRv6 / PP-OCRv5 ...")
    ap.add_argument("--workers", type=int, default=4, help="并发任务数（默认 4；遇 503 会自动退避）")
    ap.add_argument("--chunk-mb", type=float, default=40.0, help="单个上传文件体积上限 MB（默认 40，官方本地文件上限 50MB）")
    ap.add_argument("--chunk-pages", type=int, default=200, help="单任务页数上限（默认 200，官方上限 1000）")
    ap.add_argument("--pages", help="只处理部分页：如 1-120 或 1,3,5-9")
    ap.add_argument("--interval", type=float, default=2.0, help="轮询间隔秒（默认 2）")
    ap.add_argument("--timeout", type=float, default=900.0, help="单个任务最长等待秒（默认 900）")
    ap.add_argument("--token-file", help="令牌文件路径（默认环境变量 PADDLEOCR_ACCESS_TOKEN 或 ~/.paddleocr/token.txt）")
    ap.add_argument("--plan", action="store_true", help="只拆分并打印计划，不联网")
    ap.add_argument("--selftest", action="store_true", help="离线自测")
    args = ap.parse_args()

    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

    if args.selftest:
        run_selftest()
        return
    if not args.input:
        ap.error("需要输入文件（或用 --selftest）")

    inp = Path(args.input)
    out_dir = Path(args.out) if args.out else Path("out") / inp.stem
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "pages").mkdir(exist_ok=True)

    max_bytes = int(args.chunk_mb * 1024 * 1024)
    t0 = time.time()
    chunks, total_pages, selected, input_hash = collect_input(inp, max_bytes, args.chunk_pages, args.pages)
    for k, c in enumerate(chunks, 1):
        c["index"] = k
    print(f"输入：{inp}  共 {total_pages} 页，选中 {len(selected)} 页；模型 {args.model}；拆成 {len(chunks)} 块（并发 {args.workers}）")
    print(f"输出目录：{out_dir.resolve()}")
    for c in chunks:
        print(f"  块{c['index']:>3}  第 {c['pages'][0]}-{c['pages'][-1]} 页  {len(c['pages']):>3} 页  {len(c['bytes']) / 1024 / 1024:.1f} MB")
    if len(selected) > MAX_FREE_PAGES_PER_DAY:
        print(f"[提示] 本次 {len(selected)} 页，超过单模型每日免费额度约 {MAX_FREE_PAGES_PER_DAY} 页；超出时任务会在 429 处停下，"
              f"可用 --pages 分批，次日重跑会自动续跑（已完成的块不会重新提交）。")
    if args.plan:
        print("--plan：仅展示拆分计划，不联网。")
        return

    token = load_token(args)
    state = State.load(out_dir / "state.json", input_hash, args.model, total_pages)
    state.data["pages"] = selected
    state.save()

    lock = threading.Lock()

    def log(msg):
        with lock:
            print(time.strftime("[%H:%M:%S] ") + msg, flush=True)

    cfg = {"interval": args.interval, "timeout": args.timeout}
    results = {"done": 0, "skipped": 0, "failed": []}
    fatal = None
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, args.workers)) as ex:
        futs = {ex.submit(process_chunk, state, token, args.model, c, out_dir, cfg, log): c for c in chunks}
        for fut in concurrent.futures.as_completed(futs):
            c = futs[fut]
            try:
                r = fut.result()
                results[r] = results.get(r, 0) + 1
            except (AuthError, QuotaError) as e:
                fatal = e
                log(f"[中断] {e}")
                for f in futs:
                    f.cancel()
            except Exception as e:
                results["failed"].append((c["index"], str(e)[:200]))
                log(f"[失败] 块{c['index']}：{e}")

    # 汇总已经拿到的页（即使有失败块也编排已有结果）
    meta = {
        "input": str(inp),
        "model": args.model,
        "total_pages": total_pages,
        "selected_pages": [selected[0], selected[-1], len(selected)] if selected else [],
        "chunks": len(chunks),
        "chunks_done": results.get("done", 0),
        "chunks_skipped": results.get("skipped", 0),
        "chunks_failed": results["failed"],
        "fatal": str(fatal) if fatal else None,
        "elapsed_sec": round(time.time() - t0, 1),
    }
    assemble(out_dir, selected, meta)
    print(f"\n完成：新完成 {results.get('done', 0)} 块，跳过 {results.get('skipped', 0)} 块，失败 {len(results['failed'])} 块，用时 {time.time() - t0:.0f}s")
    print(f"产出：{out_dir / 'full.md'}（带页码锚点）、{out_dir / 'full.txt'}（纯文本）、pages/pNNNN.md（逐页）")
    if fatal:
        print(f"已中断：{fatal}")
        sys.exit(2)
    if results["failed"]:
        print("有失败块，直接重跑同一命令即可续跑（已完成的不会重复提交，失败块会重新提交）。")
        sys.exit(1)


if __name__ == "__main__":
    main()
