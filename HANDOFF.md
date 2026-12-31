# HANDOFF · 交接给云端 WorkBuddy

本文件把 `pocket-ocr` 项目的全部脚本、流程、凭证规则、已知坑与待办一次性说清，目的是**换一台机器 / 换一个 WorkBuddy 会话也能无缝接手**。

---

## 1. 这个项目是什么

1. **固定工作流（当前主活）**：用户发来一个文档（PDF 电子课本 / 扫描图片）→ 拆块并发调用 **PaddleOCR 官方在线服务**（AI Studio 访问令牌）→ 下载识别文本与图片 → **重排成一份 A4 PDF** 交付。
2. **安卓 App「掌上OCR」**（同一仓库 `app/`）：单张图片识别 + 手机端批量识别 PDF；GitHub Actions 构建，固定 release 签名，Release 自动发布。

仓库：<https://github.com/ZhengJL18/pocket-ocr>（public，`main` 分支即全部代码与工具）

---

## 2. 固定工作流：PDF → OCR → 重排 PDF

### 一条命令

```bash
# 首次：安装依赖（Python 3.9+）
pip install -r tools/requirements.txt        # requests pypdf pillow markdown pymupdf

# 令牌：~/.paddleocr/token.txt（一行，仅本机）或环境变量 PADDLEOCR_ACCESS_TOKEN

python tools/book_to_pdf.py 课本.pdf --title "书名（第2版）" --workers 4
```

产物（默认 `out/<输入文件名>/`）：

| 文件 | 说明 |
| --- | --- |
| `<标题>_重排.pdf` | **交付物**：A4、封面、标题层级、插图、公式（MathJax SVG 矢量）、表格；每页浅灰标记 `原书 p.N / 总页数`；文字可搜索可复制 |
| `full.md` | 整本 OCR 结果，带 `<!-- page N -->` 锚点（逐页 md 的拼接） |
| `full.txt` | 去掉 Markdown 标记的纯文本 |
| `pages/pNNNN.md` | 逐页识别结果 |
| `imgs/` | 下载到本地的插图（逐页 md 引用 `../imgs/`，full.md 引用 `imgs/`） |
| `meta.json` | total_pages / missing_pages / chunks_failed / elapsed_sec 等 |
| `state.json` | 断点续跑状态（每块的 job_id、状态、页码区间） |

### 分步跑（需要单独调试时）

```bash
python tools/paddle_batch_ocr.py 课本.pdf -o out/课本 --workers 4      # 只识别
python tools/make_reprint_pdf.py out/课本 --title "书名"               # 只重排
python tools/paddle_batch_ocr.py 课本.pdf --plan                       # 只拆块看计划，不联网
python tools/paddle_batch_ocr.py --selftest                           # 离线自测（不联网）
python tools/make_reprint_pdf.py out/课本 --pages 1-30 -o /tmp/demo.pdf   # 小样
python tools/book_to_pdf.py 课本.pdf --no-pdf                         # 只要文本不要 PDF
```

常用参数：`--model PaddleOCR-VL-1.8`（默认，Markdown 含公式/表格）/ `PP-OCRv6`、`PP-OCRv5`（只文字行）；`--pages 1-120`（配额不够时分批）；`--timeout 1800`（单块最长等待秒）；`--page-breaks`（每个原书页另起一页）；`--workers N`（并发块数，默认 4，实测 4 合适）。

### 运行逻辑（排查时看这里）

- **拆块**：pypdf 把 PDF 切成单文件 ≤40MB 且 ≤200 页的块（官方单文件上限 50MB/1000 页）；图片目录 = 1 图 1 任务。
- **提交/轮询**：`POST https://paddleocr.aistudio-app.com/api/v2/ocr/jobs`（multipart：`model`、`optionalPayload`、`file`；头 `Authorization: Bearer <令牌>`）→ `data.jobId`；`GET .../jobs/{jobId}` 轮询 `data.state`：`pending → running → done / failed`；结果在 `data.resultUrl.jsonUrl`（JSONL）。
- **解析**：OCR 模型取 `result.ocrResults[].prunedResult.rec_texts`；文档解析模型（PaddleOCR-VL）取 `result.layoutParsingResults[].markdown.text`。
- **断点续跑**：状态全在 `state.json`。重跑同一命令：`done` 块跳过、`submitted/running` 块继续轮询原 jobId、失败块重提；**已完成的块不会重复提交、不重复扣额度**。
- **重试**：HTTP 503/504/连接断开自动指数退避；HTTP 429（当日免费额度用完）则有序停止，已拿到的页照常编排，次日重跑续。
- **重排**：full.md 按 `<!-- page N -->` 拆页 → markdown 转 HTML（`$...$` 先占位保护）→ MathJax 本地渲染（`tools/vendor/tex-svg.js`，不联网）→ 无头 Chrome/Edge `--print-to-pdf`。

### 云机首次环境准备（Linux，root 身份）

```bash
apt-get update && apt-get install -y python3-pip fonts-noto-cjk chromium   # 关键：中文字体 + 浏览器
pip install -r tools/requirements.txt
# 若 chromium 路径不在 /usr/bin/chromium：用 --browser 或 export CHROME_PATH=...
```

- **中文字体必须装**（`fonts-noto-cjk` 或 `fonts-wqy-zenhei`）：CSS 字体栈是 `"Microsoft YaHei","PingFang SC","Noto Sans CJK SC","Source Han Sans SC"`，Linux 上缺 CJK 字体会渲染成方块。装完可跑 `--pages 1-2` 出小样确认。
- 云容器多以 root 运行，`make_reprint_pdf.py` 已自动在 root 下加 `--no-sandbox --disable-dev-shm-usage`；非 Debian 系或没有 apt 权限时，退路是 `npx @puppeteer/browsers install chrome@stable` 后用 `--browser` 指定可执行文件。
- 网络需能访问 `paddleocr.aistudio-app.com`、`github.com`、结果 JSONL/图片所在的 `*.bcebos.com` 域名。

---

## 3. 凭证与安全规则（硬规则）

- **AI Studio 访问令牌**（用户给的 `ddab...` 那条）：只存在本机 `~/.paddleocr/token.txt`（本机 Windows 路径 `C:\Users\24368\.paddleocr\token.txt`，单行，无换行亦可）。
  - 云机：由用户把令牌发进来或写进 `~/.paddleocr/token.txt` / `export PADDLEOCR_ACCESS_TOKEN=...`。
  - **绝不**回显、**绝不**写进仓库 / README / 交接文档 / 日志 / 输出 PDF / 截图；提交前 `git grep` 自查一下有没有泄漏。
- 脚本支持 `--token-file <路径>` 显式指定。
- 课本 PDF 与原书内容有版权：**不要**把输入 PDF、`out/` 产物提交到公开仓库，也不要传到公开位置。
- 用户硬规则：未经同意不注册 / 付费 / 绑卡。

---

## 4. 配额与规模

- 官方免费额度：**每模型每日 3000 页**（PaddleOCR-VL-1.8 单独计）。超限 HTTP 429。
- 实测规模（2027-01-01，《临床医技学（第2版）》）：490 页 / 161MB → 6 块（18–32MB）→ 4 并发约 6 分钟（含排队）→ 481 页有文字（9 页源 PDF 真空白）、914 张图、51MB；排版 8.6 秒 → **498 页 / 50MB PDF**。当日已用约 490 页。
- 超过 3000 页的书：`--pages 1-2900` 先跑，次日 `--pages 2901-...`，再重跑全量即自动跳过已完成块。

---

## 5. 已知坑（都已在代码里修掉，改代码时别改回去）

1. **官方 JSONL 一行最多 4 页**（PDF 每行 4 页，`result.layoutParsingResults` 有 4 项，`dataInfo.numPages=4`）。按「一行一页」解析会把 4 页并 1 页并错位。`parse_jsonl` 已改为按 `layoutParsingResults` / `ocrResults` 拆页。
2. **PaddleOCR-VL 的插图**在 `markdown.images`：`{相对路径: bcebos URL}`（也兼容 dataURI），`markdown.text` 里是 `<img src="imgs/...">`。脚本会下载到 `imgs/pNNNN_<原名>.jpg`，并把逐页 md 改写为 `../imgs/`、full.md 改写为 `imgs/`。
3. **空页不一定是漏识别**：输出 0 字节 md 时先查源 PDF 该页内容流是否为空（`pypdf` 的 `page.get_contents().get_data()` 长度 0 即真空白页），真空白页不重试、记入 `missing_pages`。
4. **重排页数分母**取 `meta.total_pages`（原书总页数），不是 full.md 里非空页数。
5. `markdown.images` 的 URL 有有效期/可能带签名参数，拿到结果后尽快下载；重跑 `make_reprint_pdf.py` 不需要网络。
6. Windows 上 pypdf 读这本 PDF 会往 stderr 刷 `Odd-length string / invalid hex` 警告，无害，可 grep 过滤。

---

## 6. 安卓 App 侧交接（pocket-ocr APK）

- **构建**：本机无 JDK/Android SDK，全部走 GitHub Actions；推送 `main` 自动构建并上传 artifact；打 `v*` 标签自动创建 Release（附 `app-release.apk`）。`gh` CLI 已登录 `ZhengJL18`。
- **发版步骤（云端可做，不需要本地密钥）**：
  1. 改 `app/build.gradle` 的 `versionCode` +1、`versionName`
  2. `git commit && git push origin main`，等 `gh run watch` 通过
  3. `git tag vX.Y.Z && git push origin vX.Y.Z`，等 Release 构建结束
  4. `gh run download <run-id> -n pocket-ocr-apk -D dist_tmp` 取产物
- **固定签名（v1.3.0+）**：密钥不进仓库，存在 GitHub Actions Secrets（`KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` / `KEY_ALIAS=pocketocr`），已配好；CI 里 `apksigner verify --print-certs` 校验指纹。
  - 证书 SHA-256：`7B:16:0B:FA:87:38:50:80:65:3F:1F:1E:85:9F:25:0C:45:0E:E1:1C:71:C0:C8:25:A0:F9:FB:58:03:CF:13:79`
  - 密钥备份只在本机 `C:\Users\24368\.pocketocr\`（`pocketocr-release.p12`、`pocketocr-release-password.txt`、`README-keystore.txt`）——**丢了就无法再发可覆盖升级的版本**，云端不要尝试重建密钥。
- **v1.0–v1.2 是随机 debug 签名**，首次装 v1.3.0 必须先卸载旧版；之后版本可直接覆盖安装。
- **交接时的版本**：v1.3.0（`versionCode 4`）。最新 APK：<https://github.com/ZhengJL18/pocket-ocr/releases/download/v1.3.0/app-release.apk>
- 已知未验证项：真机运行、真实令牌的端到端识别、手机端「批量」大文件实跑——本机没有安卓设备与令牌，等用户真机反馈报错原文再修。

---

## 7. 当前状态与待办

**已完成并验证**

- 工具链三件套 + MathJax 本地化 + 一键脚本，已推到仓库；`--selftest` 通过；本地 mock 服务端到端通过。
- 《临床医技学（第2版）》490 页整本实跑完成：`out/临床医技学/临床医技学（第2版）_重排.pdf`（498 页 / 50MB）交付；逐页对比源文本与 PDF 文本无系统性丢字，抽检封面/正文/图注/公式页正常。
- APK v1.3.0 固定签名构建通过并双端校验指纹。

**常态任务（用户发来新文档时）**

1. 收文档（PDF / 图片），确认书名（默认用文件名）→ 跑 `book_to_pdf.py`
2. 看 `meta.json`：`missing_pages` 为空或全是真空白页、`chunks_failed` 为空
3. 抽检 PDF：页数、可提取文字、挑 2–3 页渲染成图看公式/插图/中文是否正常（`pymupdf` 可做）
4. `present_files` 交付 PDF（+ full.md / full.txt / meta.json），说明页数、图片数、空白页、用时
5. 处理不了/报错时把原始报错贴给用户，不要静默重试烧额度

**用户提过但未拍板（不要擅自做）**

- 把重排结果拆章放进 `312233.xyz` / study-library（提过一嘴，用户没点头）
- 手机 App 端导出重排 PDF（目前手机端只导出 Markdown；桌面端才出 PDF）

---

## 8. 本机（原机器）遗留路径

| 路径 | 内容 |
| --- | --- |
| `pocket-ocr/` | 仓库工作副本（含 `dist/` 历史 APK） |
| `out/临床医技学/` | 490 页识别产物 + 50MB 重排 PDF（约 103MB） |
| `C:\Users\24368\Downloads\临床医技学.pdf` | 源 PDF（161MB，勿提交） |
| `C:\Users\24368\.paddleocr\token.txt` | 令牌（不回显） |
| `C:\Users\24368\.pocketocr\` | 签名密钥与密码（云端不需要，也不要重建） |
| `.workbuddy/memory/` | 逐日工作日志 + 工作区长期记忆（本文件是精简搬运版） |

---

## 9. 验收自查清单（交付前过一遍）

- [ ] `meta.json`：`chunks_failed` 为 0，`missing_pages` 已核对（真空白页）
- [ ] 重排 PDF 存在、能打开、页数合理（≈ 有文字原书页 + 封面）
- [ ] `pymupdf` 抽查 2–3 页文字可提取、中文无方块、公式是矢量不是乱码、插图在图注上方
- [ ] 仓库无令牌泄漏（`git grep` 令牌前 8 位无结果）
- [ ] 给用户的回复里有：产物路径、页数/大小、空白页清单、模型、用时、已知小瑕疵（OCR 偶发专名误识）
