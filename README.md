# 掌上 OCR（PocketOCR）

手机版在线 OCR 客户端：拍照 / 相册 / 从其他 App 分享图片进来 → 调用在线 OCR 服务识别文字 → 复制、分享、选中文本。

不内置模型、不依赖 NDK，APK 约 1 MB，用 GitHub Actions 云端构建。

## 识别引擎（App 内「设置」切换）

| 引擎 | 说明 | 需要什么 |
| --- | --- | --- |
| PaddleOCR 官方在线 | 官方托管 API `https://paddleocr.aistudio-app.com/api/v2/ocr/jobs`（v2 异步任务：提交 → 轮询 → 取 JSONL 结果），默认模型 `PP-OCRv6`，可改 `PP-OCRv5`、`PaddleOCR-VL-1.8` 等 | AI Studio 访问令牌（aistudio.baidu.com/usercenter/token），在设置里粘贴 |
| 极速识别（ocr.space） | 默认引擎，开箱即用，中英混合识别（`chs`，Engine 2） | 无需配置，内置演示 Key `helloworld`（有频率限制，仅测试用）；可在设置里填自己申请的免费 Key |
| 百度智能云 OCR | 高精度版 `accurate_basic`，支持中英混合、自动检测方向 | 需在百度智能云控制台创建文字识别应用，填 API Key / Secret Key（免费额度见控制台） |

### PaddleOCR 官方在线服务细节

- 鉴权：`Authorization: Bearer <AI Studio 访问令牌>`（与 AI Studio 文档一致，无独立 API Key 产品）
- 提交：`POST /api/v2/ocr/jobs`，multipart 字段 `model`、`optionalPayload`、`file`；返回 `data.jobId`
- 轮询：`GET /api/v2/ocr/jobs/{jobId}`，`data.state`：`pending → running → done / failed`
- 结果：`data.resultUrl.jsonUrl` 下载 JSONL（每行一页）；OCR 模型取 `result.ocrResults[].prunedResult.rec_texts`，文档解析模型回退取 `markdown.text`
- 免费额度按官方文档：每模型每日 3000 页，超限 HTTP 429；错误码 401/403 令牌无效、413 过大、422 参数错、503 繁忙、504 超时（App 内已翻译成中文提示）

密钥只保存在本机 App 私有存储（SharedPreferences），不写入日志、不上传到第三方；建议使用自己申请的个人 Key。

## 功能

- 拍照（系统相机，不申请相机权限）、相册选图（SAF，不申请存储权限）
- 从微信 / 相册等其他 App 分享图片到本 App
- 自动处理 EXIF 方向；上传前压缩至最长边 1600–2000 px、JPEG 体积不超过约 0.9–1.9 MB
- 识别结果可选中、复制、分享；单张图片请求，不做批量

## 构建

仓库已配好 `.github/workflows/build.yml`：推送到 `main` 自动构建并上传 artifact；打 `v*` 标签会自动创建 GitHub Release 并附上 `app-debug.apk`（debug 签名，可直接侧载安装）。

本地构建（可选）：

```bash
# 需要 JDK 17 + Android SDK（platform 34）
gradle :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

## 大文件 / 电子课本批量识别（PC 端并发，不用手机挂着）

`tools/paddle_batch_ocr.py`：把 PDF/图片目录在电脑上拆块 → 并发提交 PaddleOCR 官方在线任务 → 轮询 → 下载 JSONL → 重新编排。

```bash
pip install -r tools/requirements.txt        # requests / pypdf / pillow
# 令牌：写到 ~/.paddleocr/token.txt（一行，仅本机），或设置环境变量 PADDLEOCR_ACCESS_TOKEN
python tools/paddle_batch_ocr.py 课本.pdf -o out/课本
python tools/paddle_batch_ocr.py 课本.pdf --model PP-OCRv6 --workers 4 --pages 1-120
python tools/paddle_batch_ocr.py 扫描目录/ -o out/扫图
python tools/paddle_batch_ocr.py 课本.pdf --plan      # 只拆分看计划，不联网
python tools/paddle_batch_ocr.py --selftest           # 离线自测
```

- 默认模型 `PaddleOCR-VL-1.8`（文档解析，输出 Markdown，含公式/表格结构，适合教材入库）；`--model PP-OCRv6` 则只取文字行
- 拆块：单文件 ≤ `--chunk-mb`(40MB) 且 ≤ `--chunk-pages`(200 页)；图片目录按 1 图 1 任务
- 并发：`--workers` 个任务同时在飞（默认 4）；HTTP 503/504/断连自动指数退避重试；429 额度用尽则优雅停下（已拿到的页仍会编排）
- 断点续跑：`state.json` 记录每块 jobId 与状态；重跑同命令时已完成块跳过、已提交块继续轮询、失败块重新提交
- 产出：`out/<名>/pages/pNNNN.md`（逐页）、`full.md`（带 `<!-- page N -->` 锚点）、`full.txt`（去 Markdown 标记的纯文本）、`meta.json`（页数、缺失页、失败块、耗时）
- 配额：每模型每日约 3000 页，超了用 `--pages` 分批、次日重跑自动续

## 结构

```
app/src/main/java/xyz/zjl/pocketocr/
  MainActivity.java   界面与交互（纯代码构建界面）
  OcrClient.java      PaddleOCR 官方在线 / ocr.space / 百度 OCR 的 HTTP 调用与图片压缩
tools/
  paddle_batch_ocr.py PC 端大文件并发批处理（拆 PDF、并发任务、断点续跑、重新编排）
  requirements.txt
```
