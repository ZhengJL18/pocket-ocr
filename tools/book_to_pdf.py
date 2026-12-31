#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
一键工作流：PDF/图片 → PaddleOCR 官方在线批量识别 → 重排 PDF。

等价于依次执行：
  python tools/paddle_batch_ocr.py <输入> -o out/<书名> --workers 4
  python tools/make_reprint_pdf.py out/<书名> --title <标题>

用法：
  python tools/book_to_pdf.py 课本.pdf
  python tools/book_to_pdf.py 课本.pdf --title "临床医技学（第2版）" --workers 6
  python tools/book_to_pdf.py 课本.pdf --pages 1-120        # 分批，次日重跑自动续
  python tools/book_to_pdf.py 课本.pdf --no-pdf              # 只识别不重排

令牌来源同 paddle_batch_ocr.py：~/.paddleocr/token.txt 或环境变量 PADDLEOCR_ACCESS_TOKEN。
中途失败/中断后重跑同一命令即可续跑（已完成块不重新提交，不重复消耗额度）。
"""
import argparse
import subprocess
import sys
from pathlib import Path

TOOLS = Path(__file__).resolve().parent


def run(cmd):
    print("$", " ".join(str(c) for c in cmd), flush=True)
    return subprocess.run([str(c) for c in cmd]).returncode


def main():
    ap = argparse.ArgumentParser(description="PDF/图片 → 批量 OCR → 重排 PDF（一键）")
    ap.add_argument("input", help="PDF / 图片目录 / 单张图片")
    ap.add_argument("-o", "--out", help="输出目录（默认 out/<输入文件名>）")
    ap.add_argument("--title", help="封面标题（默认取输入文件名）")
    ap.add_argument("--model", default="PaddleOCR-VL-1.8", help="模型（默认 PaddleOCR-VL-1.8，输出 markdown）")
    ap.add_argument("--workers", type=int, default=4, help="并发任务数（默认 4）")
    ap.add_argument("--pages", help="只处理部分页：如 1-120 或 1,3,5-9（配额不够时分批，次日重跑续）")
    ap.add_argument("--timeout", type=float, default=1800.0, help="单块最长等待秒（默认 1800）")
    ap.add_argument("--token-file", help="令牌文件路径（默认 ~/.paddleocr/token.txt 或环境变量）")
    ap.add_argument("--no-pdf", action="store_true", help="只跑 OCR，不重排 PDF")
    ap.add_argument("--pdf-output", "-p", help="重排 PDF 路径（默认 <out>/<标题>_重排.pdf）")
    ap.add_argument("--page-breaks", action="store_true", help="重排时每个原书页另起一页")
    args = ap.parse_args()

    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

    inp = Path(args.input)
    if not inp.exists():
        raise SystemExit(f"找不到输入：{inp}")
    out_dir = Path(args.out) if args.out else Path("out") / inp.stem
    out_dir.mkdir(parents=True, exist_ok=True)
    title = args.title or inp.stem

    ocr_cmd = [sys.executable, TOOLS / "paddle_batch_ocr.py", str(inp), "-o", str(out_dir),
               "--model", args.model, "--workers", str(args.workers), "--timeout", str(args.timeout)]
    if args.pages:
        ocr_cmd += ["--pages", args.pages]
    if args.token_file:
        ocr_cmd += ["--token-file", args.token_file]
    rc = run(ocr_cmd)

    if args.no_pdf:
        sys.exit(rc)
    if not (out_dir / "full.md").exists():
        print("OCR 未产出 full.md，无法重排 PDF")
        sys.exit(rc or 1)

    pdf = Path(args.pdf_output) if args.pdf_output else out_dir / f"{title}_重排.pdf"
    pdf_cmd = [sys.executable, TOOLS / "make_reprint_pdf.py", str(out_dir), "--title", title, "-o", str(pdf)]
    if args.page_breaks:
        pdf_cmd.append("--page-breaks")
    rc2 = run(pdf_cmd)
    if rc2 != 0:
        sys.exit(rc2)
    if rc != 0:
        print("提示：OCR 有未完成/失败的块，上面这份 PDF 只包含已完成页；重跑同一命令可续跑补齐。")
        sys.exit(rc)
    print(f"\n全部完成：{pdf}")


if __name__ == "__main__":
    main()
