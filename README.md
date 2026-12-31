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

## 结构

```
app/src/main/java/xyz/zjl/pocketocr/
  MainActivity.java   界面与交互（纯代码构建界面）
  OcrClient.java      ocr.space / 百度 OCR 的 HTTP 调用与图片压缩
```
