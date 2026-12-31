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

- 单张识别：拍照（系统相机，不申请相机权限）、相册选图（SAF，不申请存储权限）、从其他 App 分享图片进来；自动处理 EXIF 方向；上传前压缩至最长边 1600–2000 px；结果可选中、复制、分享
- **批量识别（手机端大文件）**：主界面右上角「批量」进入，选整本 PDF 电子课本或多张图片；在手机上用系统自带 `PdfRenderer` 逐页渲染成 JPEG（2000 px 长边、不超过约 1.5 MB，无任何第三方库），**每页一个任务**并发提交到 PaddleOCR 官方在线服务；自动轮询、下载 JSONL、写逐页 `pages/pNNNN.md`，全部结束后拼成 `full.md` / `full.txt` / `meta.json`，一键分享导出
  - 并发数在「设置 → 批量并发数」调（1–8，默认 4），模型在选文件时选（`PaddleOCR-VL-1.8` 推荐课本，`PP-OCRv6` / `PP-OCRv5` 纯文字）
  - 前台服务 + 通知栏进度：锁屏、切后台继续跑；`START_STICKY` + `task.json` 持久化每页状态（未提交 / jobId / 完成 / 失败），App 被杀后重开会自动续跑，已提交的页继续轮询同一个 jobId 不重复消耗额度
  - 每页可暂停 / 继续 / 重试失败页；遇到 429 额度用尽或 401 令牌失效自动暂停并提示，已完成的页保留；删除任务会停掉该任务的在飞处理并清理本地文件
  - 也可从文件管理器「分享 → 掌上OCR」把 PDF 直接送进批量识别

## 构建与签名

仓库已配好 `.github/workflows/build.yml`：推送到 `main` 自动构建并上传 artifact；打 `v*` 标签会自动创建 GitHub Release 并附上 `app-release.apk`。

**固定签名（v1.3.0+）**：CI 使用固定的 release 密钥给 APK 签名，后续版本可以直接覆盖安装，不会因签名不同而装不上。密钥不进仓库，存在 GitHub Actions Secrets 里：

| Secret | 内容 |
| --- | --- |
| `KEYSTORE_BASE64` | release keystore（PKCS12）的 base64 |
| `KEYSTORE_PASSWORD` | keystore 密码（key 密码与 store 密码相同） |
| `KEY_ALIAS` | `pocketocr` |

- 证书主体：`CN=PocketOCR, O=ZhengJL18, OU=pocket-ocr`；有效期 30 年
- 证书 SHA-256：`7B:16:0B:FA:87:38:50:80:65:3F:1F:1E:85:9F:25:0C:45:0E:E1:1C:71:C0:C8:25:A0:F9:FB:58:03:CF:13:79`
- 密钥备份只保存在本机 `~/.pocketocr/`（`pocketocr-release.p12` 与密码文件），**丢失后无法再发布可覆盖升级的版本**
- 构建时会自动 `apksigner verify --print-certs` 并打印实际签名证书，可在 Actions 日志里核对指纹
- v1.2.0 及更早是每次随机的 debug 签名，换成固定签名后**首次安装 v1.3.0 需要先卸载旧版**（旧版里的批量任务数据会一并清掉，未跑完的先导出）；之后升级不用再卸载

本地构建（可选）：

```bash
# 需要 JDK 17 + Android SDK（platform 34）
# 不设环境变量时构建的是未签名 release（不能直接安装）；设了才签名
export RELEASE_STORE_FILE=~/.pocketocr/pocketocr-release.p12
export RELEASE_STORE_PASSWORD=$(cat ~/.pocketocr/pocketocr-release-password.txt)
export RELEASE_KEY_ALIAS=pocketocr
export RELEASE_KEY_PASSWORD="$RELEASE_STORE_PASSWORD"
gradle :app:assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

## 一键工作流：PDF → OCR → 重排 PDF（固定工作流）

发来一个文档，产出：`out/<书名>/<书名>_重排.pdf`（A4 排版、保留标题层级/插图/公式/表格，带封面与每页“原书 p.N”标记）。

```bash
pip install -r tools/requirements.txt        # requests / pypdf / pillow / markdown / pymupdf
# 令牌：~/.paddleocr/token.txt（一行，仅本机）或环境变量 PADDLEOCR_ACCESS_TOKEN

python tools/book_to_pdf.py 课本.pdf --title "书名（第2版）" --workers 4
# 流程：PDF/图片 → paddle_batch_ocr.py（拆块并发识别、图片本地化）→ make_reprint_pdf.py（Markdown→HTML→Chrome 无头打印 A4 PDF）
# 中途失败/额度用尽：重跑同一条命令即可续跑；也可拆开跑：
python tools/paddle_batch_ocr.py 课本.pdf -o out/课本 --workers 4
python tools/make_reprint_pdf.py out/课本 --title "书名"        # → out/课本/书名_重排.pdf
```

`make_reprint_pdf.py` 说明：
- 依赖本机 Chrome 或 Edge（无头模式）打印，MathJax 用仓库里的 `tools/vendor/tex-svg.js`（本地，不联网）；可用 `--browser` / `CHROME_PATH` 指定浏览器
- 连续流式排版（默认）；`--page-breaks` 每个原书页另起一页；`--pages 1-30` 只排部分页调试
- 封面自动读 `meta.json`（原文件名、页数、模型）；输出 PDF 文字可搜索可复制，公式以 SVG 矢量嵌入
- 实测：《临床医技学》490 页 → 6 块 4 并发约 6 分钟识别 + 8.6 秒排版 → 498 页 / 50 MB PDF

## 大文件 / 电子课本批量识别

两种方式，任选：

1. **手机 App 内「批量」**（v1.2.0+）：手机上直接拆页、并发提交、轮询、取回、拼回 `full.md`，带断点续跑和通知栏进度，不用电脑
2. **PC 端脚本**（适合超大文件 / 批量多本书）：`tools/paddle_batch_ocr.py` 把 PDF/图片目录在电脑上拆块 → 并发提交 → 轮询 → 下载 JSONL → 重新编排

### 手机端（App）

主界面右上角「批量」→ 选 PDF / 多张图片 → 选模型 → 开始。细节见上面「功能」。任务数据在 App 私有目录 `files/batch/<任务ID>/`：`task.json`（逐页状态）、`source.pdf`、`pages/pNNNN.md`、`full.md`、`full.txt`、`meta.json`。

### PC 端（脚本）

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
- 产出：`out/<名>/pages/pNNNN.md`（逐页）、`full.md`（带 `<!-- page N -->` 锚点）、`full.txt`（去 Markdown 标记的纯文本）、`meta.json`（页数、缺失页、失败块、耗时）、`imgs/`（PaddleOCR-VL 输出的插图，自动下载到本地：逐页 md 引用 `../imgs/`，`full.md` 引用 `imgs/`）
- 实测（490 页《临床医技学》）：官方 JSONL 一行最多装 4 页，`result.layoutParsingResults` 每项一页（`dataInfo.numPages=4`），脚本已按该结构拆页；6 块 4 并发约 6 分钟，914 张图全部本地化；源 PDF 中内容流为空的空白页输出空 md 并记入 `missing_pages`
- 配额：每模型每日约 3000 页，超了用 `--pages` 分批、次日重跑自动续

## 结构

```
app/src/main/java/xyz/zjl/pocketocr/
  MainActivity.java   单张识别界面（纯代码构建界面）+ 设置
  OcrClient.java      各在线 OCR 的 HTTP 调用、Paddle 异步任务接口与图片压缩
  BatchActivity.java  批量识别界面（选 PDF/多图、任务列表、进度、导出）
  BatchEngine.java    批量引擎：PDF 逐页渲染、并发调度、轮询、续跑、持久化、编排
  BatchService.java   前台服务：通知栏进度 + 后台持续运行
tools/
  book_to_pdf.py       一键工作流：PDF/图片 → 批量 OCR → 重排 PDF
  paddle_batch_ocr.py  PC 端大文件并发批处理（拆 PDF、并发任务、断点续跑、重新编排、图片本地化）
  make_reprint_pdf.py  把 out 目录重排成 A4 PDF（Markdown→HTML→Chrome 无头打印，MathJax 本地渲染公式）
  vendor/tex-svg.js    MathJax 3（tex-svg，本地公式渲染，不联网）
  requirements.txt
```
