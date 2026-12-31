#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
把 PaddleOCR 批处理产物（out/<书名>/full.md + pages/ + imgs/）重排成一份 PDF。

流程：full.md 按 `<!-- page N -->` 拆页 → Markdown 转 HTML（MathJax 渲染 $公式$）→
      无头 Chrome/Edge 打印 A4 PDF。输出 <out>/<标题>_重排.pdf。

用法：
  python tools/make_reprint_pdf.py out/临床医技学
  python tools/make_reprint_pdf.py out/临床医技学 --title "临床医技学（第2版）"
  python tools/make_reprint_pdf.py out/临床医技学 --pages 1-30 -o /tmp/demo.pdf   # 只排部分页看效果
  python tools/make_reprint_pdf.py out/临床医技学 --page-breaks                   # 每个原书页另起一页
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

try:
    import markdown as md_lib
except Exception:  # pragma: no cover
    md_lib = None

TOOLS_DIR = Path(__file__).resolve().parent
VENDOR_MATHJAX = TOOLS_DIR / "vendor" / "tex-svg.js"

MATH_RE = re.compile(r"\$\$[\s\S]*?\$\$|(?<!\\)\$[^$\n]{1,400}?\$")
TOKEN = "@@QZMATH{}@@"

BROWSER_CANDIDATES = [
    r"C:\Program Files\Google\Chrome\Application\chrome.exe",
    r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
    r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
    r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
    "/usr/bin/google-chrome",
    "/usr/bin/chromium",
    "/usr/bin/chromium-browser",
    "/usr/bin/microsoft-edge",
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
]

CSS = r"""
@page { size: A4; margin: 18mm 16mm 17mm 16mm; }
* { box-sizing: border-box; }
html, body { margin: 0; padding: 0; }
body {
  font-family: "Microsoft YaHei", "PingFang SC", "Noto Sans CJK SC", "Source Han Sans SC", sans-serif;
  font-size: 10.5pt; line-height: 1.78; color: #1b1b1b;
  -webkit-print-color-adjust: exact; print-color-adjust: exact;
}
.cover { height: 245mm; display: flex; flex-direction: column; justify-content: center; align-items: center;
         text-align: center; page-break-after: always; break-after: page; }
.cover .kicker { font-size: 10pt; letter-spacing: 3px; color: #6b7280; margin-bottom: 14mm; }
.cover h1 { font-size: 27pt; font-weight: 700; letter-spacing: 1px; margin: 0 0 9mm; line-height: 1.35; border: none; }
.cover .rule { width: 38mm; height: 2px; background: #1f2937; margin: 0 0 9mm; }
.cover .meta { font-size: 9.5pt; color: #6b7280; line-height: 2; }
.cover .foot { margin-top: 16mm; font-size: 8.5pt; color: #9ca3af; }

section.page { break-inside: auto; }
.srcpage { font-size: 7.5pt; color: #9aa0a6; text-align: right; margin: 10px 0 4px; padding-top: 3px;
           border-top: 1px solid #eceef1; letter-spacing: .5px; }
section.page:first-of-type .srcpage { margin-top: 0; }
body.page-breaks section.page { page-break-before: always; break-before: page; }
body.page-breaks section.page:first-of-type { page-break-before: auto; break-before: auto; }

h1, h2, h3, h4, h5, h6 { font-family: "Microsoft YaHei", "PingFang SC", sans-serif; color: #111827;
                          line-height: 1.4; break-after: avoid; page-break-after: avoid; }
h1 { font-size: 17pt; margin: 20px 0 8px; padding-bottom: 4px; border-bottom: 1.5px solid #d1d5db; }
h2 { font-size: 13.5pt; margin: 15px 0 6px; padding-left: 7px; border-left: 4px solid #2563eb; }
h3 { font-size: 11.5pt; margin: 12px 0 5px; }
h4 { font-size: 10.8pt; margin: 10px 0 4px; }
h5, h6 { font-size: 10.5pt; margin: 8px 0 3px; }
p { margin: 4px 0; orphans: 2; widows: 2; }
strong { color: #111827; }
ul, ol { margin: 4px 0 4px 0; padding-left: 22px; }
li { margin: 2px 0; }
blockquote { margin: 6px 0; padding: 4px 10px; border-left: 3px solid #cbd5e1; color: #475569; background: #f8fafc; }

img { max-width: 100%; height: auto; vertical-align: middle; }
section.page div[style*="text-align: center"] { margin: 8px 0; break-inside: avoid; page-break-inside: avoid; }
section.page div[style*="text-align: center"]:has(img) { margin: 10px 0 4px; }
/* 图片 + 图注尽量不拆开：图注 div 紧跟图 div */
section.page div[style*="text-align: center"] + div[style*="text-align: center"] { margin-top: -2px; margin-bottom: 10px;
  font-size: 9pt; color: #4b5563; }

table { border-collapse: collapse; width: 100%; margin: 8px 0; font-size: 9.5pt; break-inside: auto; }
th, td { border: 1px solid #cbd5e1; padding: 3px 7px; vertical-align: top; text-align: left; }
th { background: #f1f5f9; font-weight: 600; }
tr { break-inside: avoid; }

pre, code { font-family: Consolas, "Cascadia Mono", monospace; font-size: 9pt; }
pre { background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 4px; padding: 8px 10px; white-space: pre-wrap; }
code { background: #f3f4f6; padding: 0 3px; border-radius: 3px; }

mjx-container { overflow-wrap: normal; }
mjx-container[display="true"] { margin: 8px 0 !important; }
"""

HTML_TPL = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{page_title}</title>
<style>{css}</style>
<script>
window.MathJax = {{
  tex: {{
    inlineMath: [['$', '$'], ['\\\\(', '\\\\)']],
    displayMath: [['$$', '$$'], ['\\\\[', '\\\\]']],
    processEscapes: true,
    tags: 'none'
  }},
  svg: {{ scale: 0.98, fontCache: 'local' }},
  options: {{
    skipHtmlTags: ['script', 'noscript', 'style', 'textarea', 'pre', 'code'],
    enableMenu: false
  }}
}};
</script>
<script src="vendor/tex-svg.js" id="MathJax-script"></script>
</head>
<body class="{body_class}">
{content}
</body>
</html>
"""

COVER_TPL = """<div class="cover">
  <div class="kicker">OCR REPRINT · 重排版</div>
  <h1>{title}</h1>
  <div class="rule"></div>
  <div class="meta">{meta_lines}</div>
  <div class="foot">由 PaddleOCR-VL 识别后重新编排 · {date}</div>
</div>"""


def find_browser(explicit=None):
    if explicit:
        p = Path(explicit)
        if p.exists():
            return p
        raise SystemExit(f"找不到浏览器：{explicit}")
    env = os.environ.get("CHROME_PATH")
    if env and Path(env).exists():
        return Path(env)
    for c in BROWSER_CANDIDATES:
        if Path(c).exists():
            return Path(c)
    raise SystemExit("找不到 Chrome / Edge，可用 --browser 指定路径或设置 CHROME_PATH 环境变量")


def parse_pages(expr, total):
    if not expr:
        return list(range(1, total + 1))
    out = []
    for part in expr.split(","):
        part = part.strip()
        if not part:
            continue
        if "-" in part:
            a, b = part.split("-", 1)
            out.extend(range(int(a), int(b) + 1))
        else:
            out.append(int(part))
    return [p for p in out if 1 <= p <= total]


def protect_math(text):
    store = []

    def repl(m):
        store.append(m.group(0))
        return TOKEN.format(len(store) - 1)

    return MATH_RE.sub(repl, text), store


def restore_math(html, store):
    for i, raw in enumerate(store):
        html = html.replace(TOKEN.format(i), raw)
    return html


def split_full_md(text):
    """按 `<!-- page N -->` 拆成 [(page_no, body_md), ...]"""
    parts = re.split(r"^<!--\s*page\s+(\d+)\s*-->\s*$", text, flags=re.M)
    pages = []
    if len(parts) == 1:
        # 没有页码锚点：整本当一页
        return [(1, text.strip())]
    # parts: [pre, num, body, num, body, ...]
    for i in range(1, len(parts) - 1, 2):
        num = int(parts[i])
        body = parts[i + 1].strip()
        body = re.sub(r"\n+\s*-{3,}\s*$", "", body).strip()  # 去掉页间 --- 分隔符
        pages.append((num, body))
    return pages


def build_html(md_text, title, meta_info, css=CSS, page_breaks=False):
    if md_lib is None:
        raise SystemExit("缺少 markdown 库：pip install markdown")
    all_pages = split_full_md(md_text)
    total = meta_info.get("total_pages") or len(all_pages)
    selected = meta_info.get("selected_pages_filter")
    conv = md_lib.Markdown(extensions=["tables", "sane_lists"])
    sections = []
    for pg, body in all_pages:
        if selected is not None and pg not in selected:
            continue
        conv.reset()
        protected, store = protect_math(body)
        html = conv.convert(protected)
        html = restore_math(html, store)
        if not html.strip():
            html = '<p style="color:#9ca3af;font-size:9pt;">（此页为空白页）</p>'
        sections.append(f'<section class="page" id="p{pg}"><div class="srcpage">原书 p.{pg} / {total}</div>\n{html}\n</section>')

    meta_lines = []
    if meta_info.get("source_name"):
        meta_lines.append(f"原文件：{meta_info['source_name']}（{meta_info['total_pages']} 页）")
    else:
        meta_lines.append(f"共 {meta_info.get('total_pages', total)} 页")
    if meta_info.get("model"):
        meta_lines.append(f"识别模型：{meta_info['model']}")
    cover = COVER_TPL.format(
        title=title,
        meta_lines="<br>".join(meta_lines),
        date=time.strftime("%Y-%m-%d"),
    )
    content = cover + "\n" + "\n".join(sections)
    return HTML_TPL.format(
        page_title=f"{title} · OCR 重排版",
        css=css,
        body_class="page-breaks" if page_breaks else "",
        content=content,
    ), len(sections)


def print_to_pdf(html_path, pdf_path, browser, wait_ms=180000):
    profile = tempfile.mkdtemp(prefix="ocrpdf_profile_")
    cmd = [
        str(browser),
        "--headless=new",
        "--disable-gpu",
        "--no-first-run",
        "--no-default-browser-check",
        "--disable-extensions",
        "--disable-background-networking",
        "--no-pdf-header-footer",
        "--run-all-compositor-stages-before-draw",
        f"--virtual-time-budget={wait_ms}",
        f"--user-data-dir={profile}",
        f"--print-to-pdf={pdf_path}",
        html_path.resolve().as_uri(),
    ]
    if os.environ.get("OCRPDF_VERBOSE"):
        print("  ", " ".join(cmd[:6]), "...", html_path.name)
    # 云容器/服务器常以 root 运行：Chrome 不加 --no-sandbox 会直接启动失败
    if hasattr(os, "geteuid") and os.geteuid() == 0:
        cmd[1:1] = ["--no-sandbox", "--disable-dev-shm-usage"]
    try:
        r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=max(120, wait_ms / 1000 + 300))
    finally:
        shutil.rmtree(profile, ignore_errors=True)
    if not pdf_path.exists() or pdf_path.stat().st_size == 0:
        err = (r.stderr or b"").decode("utf-8", "replace")[-800:]
        out = (r.stdout or b"").decode("utf-8", "replace")[-400:]
        raise SystemExit(f"浏览器打印 PDF 失败（退出码 {r.returncode}）：\n{err}\n{out}")


def pdf_report(pdf_path):
    try:
        import pymupdf
        doc = pymupdf.open(str(pdf_path))
        n = doc.page_count
        size_mb = pdf_path.stat().st_size / 1024 / 1024
        imgs = 0
        for i in range(min(n, 30)):
            imgs += len(doc[i].get_images(full=True))
        return f"PDF {n} 页，{size_mb:.1f} MB"
    except Exception:
        return f"PDF {pdf_path.stat().st_size / 1024 / 1024:.1f} MB"


def main():
    ap = argparse.ArgumentParser(description="把 OCR 批处理输出重排为 PDF")
    ap.add_argument("out_dir", help="paddle_batch_ocr.py 的输出目录（含 full.md、imgs/）")
    ap.add_argument("--title", help="封面标题（默认取 meta.json 的输入文件名）")
    ap.add_argument("-o", "--output", help="输出 PDF 路径（默认 <out>/<标题>_重排.pdf）")
    ap.add_argument("--pages", help="只排部分原书页：如 1-30 或 1,3,5-9（调试用）")
    ap.add_argument("--page-breaks", action="store_true", help="每个原书页另起一页（默认连续流式排版）")
    ap.add_argument("--keep-html", action="store_true", help="保留中间产物 reprint.html 和 vendor/")
    ap.add_argument("--wait", type=int, default=180000, help="等待 MathJax 渲染的虚拟时间预算 ms（默认 180000）")
    ap.add_argument("--browser", help="Chrome/Edge 可执行文件路径")
    args = ap.parse_args()

    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

    out_dir = Path(args.out_dir).resolve()
    full_md = out_dir / "full.md"
    if not full_md.exists():
        raise SystemExit(f"找不到 {full_md}（先跑 paddle_batch_ocr.py）")

    meta = {}
    meta_file = out_dir / "meta.json"
    if meta_file.exists():
        try:
            meta = json.loads(meta_file.read_text(encoding="utf-8"))
        except Exception:
            meta = {}
    src = meta.get("input") or ""
    source_name = Path(src).name if src else ""
    title = args.title or (Path(src).stem if src else out_dir.name)
    meta_info = {
        "source_name": source_name,
        "total_pages": meta.get("total_pages"),
        "model": meta.get("model"),
    }

    md_text = full_md.read_text(encoding="utf-8")
    all_pages = split_full_md(md_text)
    if args.pages:
        sel = set(parse_pages(args.pages, meta.get("total_pages") or len(all_pages)))
        meta_info["selected_pages_filter"] = sel
    # 只把实际存在的页码传给封面统计
    if meta_info["total_pages"] is None:
        meta_info["total_pages"] = len(all_pages)

    html, n_sec = build_html(md_text, title, meta_info, page_breaks=args.page_breaks)
    if args.keep_html:
        html_path = out_dir / "reprint.html"
    else:
        html_path = out_dir / "_reprint_tmp.html"
    html_path.write_text(html, encoding="utf-8")

    # 本地 MathJax（不联网）
    vendor_dst = out_dir / "vendor"
    vendor_dst.mkdir(exist_ok=True)
    if not VENDOR_MATHJAX.exists():
        raise SystemExit(f"缺少 {VENDOR_MATHJAX}（需要 MathJax tex-svg.js，见 README）")
    shutil.copyfile(VENDOR_MATHJAX, vendor_dst / "tex-svg.js")

    pdf_path = Path(args.output).resolve() if args.output else out_dir / f"{title}_重排.pdf"
    pdf_path.parent.mkdir(parents=True, exist_ok=True)
    browser = find_browser(args.browser)
    t0 = time.time()
    print(f"排版：{n_sec} 个原书页 → {html_path.name}（{html_path.stat().st_size / 1024:.0f} KB）")
    print(f"打印：{browser.name} → {pdf_path}")
    try:
        print_to_pdf(html_path, pdf_path, browser, args.wait)
    finally:
        if not args.keep_html:
            try:
                html_path.unlink()
            except Exception:
                pass
            shutil.rmtree(vendor_dst, ignore_errors=True)
    print(f"完成：{pdf_report(pdf_path)}，用时 {time.time() - t0:.1f}s → {pdf_path}")


if __name__ == "__main__":
    main()
