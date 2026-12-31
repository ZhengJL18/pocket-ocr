package xyz.zjl.pocketocr;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 在线 OCR 客户端：ocr.space（默认，开箱即用）与百度智能云文字识别（高精度，PaddleOCR 同源云服务）。
 */
final class OcrClient {

    private OcrClient() {
    }

    static final String ENGINE_OCRSPACE = "ocrspace";
    static final String ENGINE_BAIDU = "baidu";
    static final String ENGINE_PADDLE = "paddle";
    static final String DEMO_KEY = "helloworld";

    /** PaddleOCR 官方在线服务（AI Studio 访问令牌 = Bearer token） */
    private static final String PADDLE_JOB_URL = "https://paddleocr.aistudio-app.com/api/v2/ocr/jobs";
    private static final String PADDLE_DEFAULT_MODEL = "PP-OCRv6";
    private static final int POLL_INTERVAL_MS = 2000;
    private static final int POLL_TIMEOUT_MS = 180000;

    private static final int CONNECT_TIMEOUT_MS = 20000;
    private static final int READ_TIMEOUT_MS = 90000;

    /**
     * 带分类的 HTTP/接口异常：kind 取值 auth / quota / toolarge / bad / notfound / transient / pollfail / submitfail。
     * 继承 IOException，老的调用方无需改动。
     */
    static final class ApiException extends IOException {
        final int http;
        final String kind;

        ApiException(int http, String kind, String msg) {
            super(msg);
            this.http = http;
            this.kind = kind;
        }
    }

    static String recognize(Bitmap bmp, String engine, SharedPreferences prefs) throws Exception {
        if (ENGINE_PADDLE.equals(engine)) {
            return paddleOcr(bmp, prefs);
        }
        if (ENGINE_BAIDU.equals(engine)) {
            return baiduOcr(bmp, prefs);
        }
        return ocrSpace(bmp, prefs);
    }

    // ---------------------------------------------------------------- PaddleOCR 官方在线服务

    private static String paddleOcr(Bitmap bmp, SharedPreferences prefs) throws Exception {
        String token = prefs.getString("paddle_token", "").trim();
        if (token.isEmpty()) {
            throw new IOException("请先在「设置」中填写 AI Studio 访问令牌（aistudio.baidu.com/usercenter/token）");
        }
        String model = prefs.getString("paddle_model", "").trim();
        if (model.isEmpty()) {
            model = PADDLE_DEFAULT_MODEL;
        }
        String bearer = "Bearer " + token;
        byte[] jpeg = compressJpeg(bmp, 2000, 3 * 1024 * 1024);

        // 1. 提交任务（multipart：model / optionalPayload / file）
        String submit = postMultipart(
                PADDLE_JOB_URL,
                bearer,
                new String[][]{
                        {"model", model},
                        {"optionalPayload", "{}"}
                },
                "file", "image.jpg", "image/jpeg", jpeg);
        JSONObject sroot = new JSONObject(submit);
        int scode = sroot.optInt("code", 0);
        if (scode != 0) {
            throw new IOException("PaddleOCR 提交失败：" + paddleMsg(sroot));
        }
        JSONObject sdata = sroot.optJSONObject("data");
        String jobId = sdata == null ? "" : sdata.optString("jobId", "");
        if (jobId.isEmpty()) {
            throw new IOException("PaddleOCR 未返回任务 ID");
        }

        // 2. 轮询任务状态：pending → running → done / failed
        long deadline = System.currentTimeMillis() + POLL_TIMEOUT_MS;
        String jsonUrl = "";
        while (true) {
            if (System.currentTimeMillis() > deadline) {
                throw new IOException("PaddleOCR 识别超时（任务排队或处理过久），请稍后重试");
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("已取消");
            }
            String poll = httpGet(PADDLE_JOB_URL + "/" + urlEncode(jobId), bearer);
            JSONObject proot = new JSONObject(poll);
            int pcode = proot.optInt("code", 0);
            if (pcode != 0) {
                throw new IOException("PaddleOCR 查询任务失败：" + paddleMsg(proot));
            }
            JSONObject pdata = proot.optJSONObject("data");
            if (pdata == null) {
                throw new IOException("PaddleOCR 查询任务返回异常");
            }
            String state = pdata.optString("state", "");
            if ("done".equals(state)) {
                JSONObject ru = pdata.optJSONObject("resultUrl");
                jsonUrl = ru == null ? "" : ru.optString("jsonUrl", "");
                break;
            }
            if ("failed".equals(state)) {
                throw new IOException("PaddleOCR 任务失败：" + pdata.optString("errorMsg", "未知原因"));
            }
        }
        if (jsonUrl.isEmpty()) {
            throw new IOException("PaddleOCR 任务完成但未返回结果地址");
        }

        // 3. 下载 JSONL 结果（每行一页）并提取文字
        String jsonl = httpGet(jsonUrl, null);
        String text = extractPaddleText(jsonl);
        if (text.isEmpty()) {
            throw new IOException("未识别到文字，换一张更清晰的图片试试");
        }
        return text;
    }

    private static String paddleMsg(JSONObject root) {
        String msg = root.optString("msg", "");
        int code = root.optInt("code", 0);
        if (msg.isEmpty()) {
            return "错误码 " + code;
        }
        return msg + "（code " + code + "）";
    }

    /**
     * 从 JSONL 结果里提取文字。PP-OCR 系列：result.ocrResults[].prunedResult.rec_texts；
     * PaddleOCR-VL 等文档解析模型：result.layoutParsingResults[].markdown.text。
     */
    private static String extractPaddleText(String jsonl) {
        List<JSONObject> pages = parseJsonlPages(jsonl);
        List<String> texts = new ArrayList<>();
        for (JSONObject page : pages) {
            collectRecTexts(page, texts);
        }
        if (texts.isEmpty()) {
            for (JSONObject page : pages) {
                collectMarkdown(page, texts);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String s : texts) {
            String v = s == null ? "" : s.trim();
            if (v.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(v);
        }
        return sb.toString();
    }

    private static List<JSONObject> parseJsonlPages(String jsonl) {
        List<JSONObject> pages = new ArrayList<>();
        for (String line : jsonl.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            try {
                JSONObject obj = new JSONObject(t);
                Object res = obj.opt("result");
                if (res instanceof JSONObject) {
                    pages.add((JSONObject) res);
                } else {
                    pages.add(obj);
                }
            } catch (Exception ignore) {
                // 跳过无法解析的行
            }
        }
        return pages;
    }

    private static void collectRecTexts(Object node, List<String> out) {
        if (node == null || node == JSONObject.NULL) {
            return;
        }
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            Object rt = o.opt("rec_texts");
            if (rt instanceof JSONArray) {
                JSONArray a = (JSONArray) rt;
                for (int i = 0; i < a.length(); i++) {
                    Object item = a.opt(i);
                    if (item instanceof String) {
                        out.add((String) item);
                    }
                }
            }
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if ("rec_texts".equals(k)) {
                    continue;
                }
                Object v = o.opt(k);
                if (v instanceof String && ((String) v).startsWith("{")) {
                    try {
                        collectRecTexts(new JSONObject((String) v), out);
                        continue;
                    } catch (Exception ignore) {
                        // 不是 JSON 字符串，忽略
                    }
                }
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    collectRecTexts(v, out);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                collectRecTexts(a.opt(i), out);
            }
        }
    }

    private static void collectMarkdown(Object node, List<String> out) {
        if (node == null || node == JSONObject.NULL) {
            return;
        }
        if (node instanceof JSONObject) {
            JSONObject o = (JSONObject) node;
            JSONObject md = o.optJSONObject("markdown");
            if (md != null) {
                String text = md.optString("text", "");
                if (!text.trim().isEmpty()) {
                    out.add(text);
                }
            }
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if ("markdown".equals(k)) {
                    continue;
                }
                Object v = o.opt(k);
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    collectMarkdown(v, out);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray a = (JSONArray) node;
            for (int i = 0; i < a.length(); i++) {
                collectMarkdown(a.opt(i), out);
            }
        }
    }

    // ---------------------------------------------------------------- PaddleOCR 批量任务用的拆解接口

    static String paddleToken(SharedPreferences prefs) throws IOException {
        String token = prefs.getString("paddle_token", "").trim();
        if (token.isEmpty()) {
            throw new ApiException(0, "auth", "未填写 AI Studio 访问令牌，请先在「设置」中填写");
        }
        return token;
    }

    static String optionalPayloadFor(String model) {
        String m = model == null ? "" : model.toUpperCase(Locale.US);
        if (m.contains("VL") || m.contains("STRUCTURE")) {
            return "{\"useDocOrientationClassify\":false,\"useDocUnwarping\":false,\"useChartRecognition\":false}";
        }
        return "{\"useDocOrientationClassify\":false,\"useDocUnwarping\":false,\"useTextlineOrientation\":false}";
    }

    /** 提交单个异步任务（一张图片 = 一页），返回 jobId。 */
    static String paddleSubmit(String token, String model, String fileName, String mime, byte[] fileBytes) throws IOException {
        String resp;
        try {
            resp = postMultipart(
                    PADDLE_JOB_URL,
                    "Bearer " + token,
                    new String[][]{
                            {"model", model},
                            {"optionalPayload", optionalPayloadFor(model)}
                    },
                    "file", fileName, mime, fileBytes);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("提交任务失败：" + describe(e));
        }
        JSONObject root;
        try {
            root = new JSONObject(resp);
        } catch (Exception e) {
            throw new IOException("提交任务返回不是 JSON：" + snippet(resp));
        }
        int code = root.optInt("code", 0);
        if (code != 0) {
            throw new ApiException(200, "submitfail", "提交任务失败：" + paddleMsg(root));
        }
        JSONObject data = root.optJSONObject("data");
        String jobId = data == null ? "" : data.optString("jobId", "");
        if (jobId.isEmpty()) {
            throw new ApiException(200, "submitfail", "提交任务成功但未返回任务 ID");
        }
        return jobId;
    }

    static final class JobStatus {
        String state = "";
        String jsonUrl = "";
        String errorMsg = "";
        int extracted = 0;
        int total = 0;
    }

    /** 查询任务状态：pending / running / done / failed。 */
    static JobStatus paddleJobStatus(String token, String jobId) throws IOException {
        String poll;
        try {
            poll = httpGet(PADDLE_JOB_URL + "/" + urlEncode(jobId), "Bearer " + token);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("查询任务失败：" + describe(e));
        }
        JSONObject root;
        try {
            root = new JSONObject(poll);
        } catch (Exception e) {
            throw new IOException("查询任务返回不是 JSON：" + snippet(poll));
        }
        int code = root.optInt("code", 0);
        if (code != 0) {
            throw new ApiException(200, "pollfail", "查询任务失败：" + paddleMsg(root));
        }
        JSONObject data = root.optJSONObject("data");
        if (data == null) {
            throw new ApiException(200, "pollfail", "查询任务返回异常");
        }
        JobStatus st = new JobStatus();
        st.state = data.optString("state", "");
        JSONObject ru = data.optJSONObject("resultUrl");
        if (ru != null) {
            st.jsonUrl = ru.optString("jsonUrl", "");
        }
        st.errorMsg = data.optString("errorMsg", "");
        JSONObject prog = data.optJSONObject("extractProgress");
        if (prog != null) {
            st.extracted = prog.optInt("extractedPages", 0);
            st.total = prog.optInt("totalPages", 0);
        }
        return st;
    }

    /** 下载结果 JSONL（不需要鉴权头）。 */
    static String paddleDownload(String url) throws IOException {
        try {
            return httpGet(url, null);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("下载结果失败：" + describe(e));
        }
    }

    /**
     * 提取一页的文本（按 Markdown 保留段落）。优先取 PP-OCR 的 rec_texts，没有则取布局解析的 markdown.text。
     * 若返回内容非空但没有任何一行能解析成 JSON，返回 null（调用方按临时错误重试）。
     */
    static String extractPaddlePageMd(String jsonl) {
        List<JSONObject> pages = parseJsonlPages(jsonl);
        if (pages.isEmpty()) {
            if (jsonl != null && jsonl.trim().length() > 0) {
                return null;
            }
            return "";
        }
        List<String> rec = new ArrayList<>();
        for (JSONObject page : pages) {
            collectRecTexts(page, rec);
        }
        StringBuilder sb = new StringBuilder();
        for (String s : rec) {
            String v = s == null ? "" : s.trim();
            if (v.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(v);
        }
        if (sb.length() > 0) {
            return sb.toString();
        }
        List<String> md = new ArrayList<>();
        for (JSONObject page : pages) {
            collectMarkdown(page, md);
        }
        StringBuilder m = new StringBuilder();
        for (String s : md) {
            String v = s == null ? "" : s.trim();
            if (v.isEmpty()) {
                continue;
            }
            if (m.length() > 0) {
                m.append("\n\n");
            }
            m.append(v);
        }
        return m.toString();
    }

    private static String snippet(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    private static String describe(Exception e) {
        String msg = e.getMessage();
        return msg == null || msg.isEmpty() ? e.getClass().getSimpleName() : msg;
    }

    // ---------------------------------------------------------------- ocr.space

    private static String ocrSpace(Bitmap bmp, SharedPreferences prefs) throws Exception {
        String key = prefs.getString("ocrspace_key", "").trim();
        if (key.isEmpty()) {
            key = DEMO_KEY;
        }
        byte[] jpeg = compressJpeg(bmp, 1600, 880 * 1024);
        String resp = postMultipart(
                "https://api.ocr.space/parse/image",
                null,
                new String[][]{
                        {"apikey", key},
                        {"language", "chs"},
                        {"OCREngine", "2"},
                        {"isOverlayRequired", "false"},
                        {"scale", "true"}
                },
                "file", "image.jpg", "image/jpeg", jpeg);

        JSONObject root = new JSONObject(resp);
        if (root.optBoolean("IsErroredOnProcessing")) {
            throw new IOException(errorText(root.opt("ErrorMessage")));
        }
        JSONArray results = root.optJSONArray("ParsedResults");
        if (results == null || results.length() == 0) {
            throw new IOException("服务未返回识别结果");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < results.length(); i++) {
            JSONObject r = results.optJSONObject(i);
            if (r == null) {
                continue;
            }
            String text = r.optString("ParsedText", "");
            if (!text.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(text);
            }
        }
        String out = sb.toString().trim();
        if (out.isEmpty()) {
            throw new IOException("未识别到文字，换一张更清晰的图片试试");
        }
        return out;
    }

    private static String errorText(Object err) {
        if (err == null || err == JSONObject.NULL) {
            return "OCR 服务返回错误";
        }
        if (err instanceof JSONArray) {
            JSONArray arr = (JSONArray) err;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                sb.append(arr.optString(i, ""));
            }
            String s = sb.toString().trim();
            return s.isEmpty() ? "OCR 服务返回错误" : s;
        }
        String s = String.valueOf(err).trim();
        return s.isEmpty() ? "OCR 服务返回错误" : s;
    }

    // ---------------------------------------------------------------- 百度智能云 OCR

    private static String baiduOcr(Bitmap bmp, SharedPreferences prefs) throws Exception {
        String ak = prefs.getString("baidu_ak", "").trim();
        String sk = prefs.getString("baidu_sk", "").trim();
        if (ak.isEmpty() || sk.isEmpty()) {
            throw new IOException("请先在「设置」中填写百度智能云的 API Key 与 Secret Key");
        }
        String token = baiduToken(prefs, ak, sk);
        byte[] jpeg = compressJpeg(bmp, 2000, 1900 * 1024);
        String b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP);
        String resp = postForm(
                "https://aip.baidubce.com/rest/2.0/ocr/v1/accurate_basic?access_token=" + urlEncode(token),
                new String[][]{
                        {"image", b64},
                        {"detect_direction", "true"}
                });
        JSONObject root = new JSONObject(resp);
        if (root.has("error_code")) {
            int code = root.optInt("error_code");
            if (code == 110 || code == 111) {
                prefs.edit().remove("baidu_token").remove("baidu_token_exp").apply();
            }
            throw new IOException("百度 OCR 错误 " + code + "：" + root.optString("error_msg", "未知错误"));
        }
        JSONArray arr = root.optJSONArray("words_result");
        if (arr == null || arr.length() == 0) {
            throw new IOException("未识别到文字，换一张更清晰的图片试试");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject w = arr.optJSONObject(i);
            if (w == null) {
                continue;
            }
            String words = w.optString("words", "");
            if (!words.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(words);
            }
        }
        String out = sb.toString().trim();
        if (out.isEmpty()) {
            throw new IOException("未识别到文字，换一张更清晰的图片试试");
        }
        return out;
    }

    private static String baiduToken(SharedPreferences prefs, String ak, String sk) throws Exception {
        long exp = prefs.getLong("baidu_token_exp", 0L);
        String cached = prefs.getString("baidu_token", "");
        if (!cached.isEmpty() && System.currentTimeMillis() < exp - 60000L) {
            return cached;
        }
        String resp = postForm(
                "https://aip.baidubce.com/oauth/2.0/token?grant_type=client_credentials&client_id="
                        + urlEncode(ak) + "&client_secret=" + urlEncode(sk),
                new String[0][]);
        JSONObject root = new JSONObject(resp);
        if (root.has("error")) {
            throw new IOException("获取百度 Token 失败："
                    + root.optString("error_description", root.optString("error")));
        }
        String token = root.optString("access_token", "");
        if (token.isEmpty()) {
            throw new IOException("获取百度 Token 失败：响应异常");
        }
        long expiresIn = root.optLong("expires_in", 2592000L);
        prefs.edit()
                .putString("baidu_token", token)
                .putLong("baidu_token_exp", System.currentTimeMillis() + expiresIn * 1000L)
                .apply();
        return token;
    }

    // ---------------------------------------------------------------- 图片压缩

    /**
     * 缩放到最长边不超过 maxSide，白底转 JPEG，质量从高到低直到体积不超过 maxBytes。
     */
    static byte[] compressJpeg(Bitmap src, int maxSide, int maxBytes) {
        Bitmap bmp = src;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int max = Math.max(w, h);
        if (max > maxSide) {
            float s = maxSide / (float) max;
            bmp = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)), true);
        }
        Bitmap rgb = Bitmap.createBitmap(bmp.getWidth(), bmp.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(rgb);
        c.drawColor(Color.WHITE);
        c.drawBitmap(bmp, 0, 0, null);

        byte[] out = null;
        for (int q = 86; q >= 40; q -= 10) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            rgb.compress(Bitmap.CompressFormat.JPEG, q, bos);
            out = bos.toByteArray();
            if (out.length <= maxBytes) {
                break;
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- HTTP

    private static String urlEncode(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private static String postForm(String url, String[][] params) throws Exception {
        StringBuilder body = new StringBuilder();
        for (String[] kv : params) {
            if (body.length() > 0) {
                body.append('&');
            }
            body.append(urlEncode(kv[0])).append('=').append(urlEncode(kv[1]));
        }
        byte[] bytes = body.toString().getBytes("UTF-8");
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "PocketOCR/1.0");
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }
        return readResponse(conn);
    }

    private static String postMultipart(String url, String bearer, String[][] fields, String fileField,
                                        String fileName, String mime, byte[] fileBytes) throws Exception {
        String boundary = "----PocketOCR" + System.currentTimeMillis();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (String[] kv : fields) {
            body.write(("--" + boundary + "\r\n").getBytes("UTF-8"));
            body.write(("Content-Disposition: form-data; name=\"" + kv[0] + "\"\r\n\r\n").getBytes("UTF-8"));
            body.write(kv[1].getBytes("UTF-8"));
            body.write("\r\n".getBytes("UTF-8"));
        }
        body.write(("--" + boundary + "\r\n").getBytes("UTF-8"));
        body.write(("Content-Disposition: form-data; name=\"" + fileField + "\"; filename=\"" + fileName + "\"\r\n").getBytes("UTF-8"));
        body.write(("Content-Type: " + mime + "\r\n\r\n").getBytes("UTF-8"));
        body.write(fileBytes);
        body.write("\r\n".getBytes("UTF-8"));
        body.write(("--" + boundary + "--\r\n").getBytes("UTF-8"));
        byte[] bytes = body.toByteArray();

        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "PocketOCR/1.0");
        if (bearer != null && !bearer.isEmpty()) {
            conn.setRequestProperty("Authorization", bearer);
        }
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
        }
        return readResponse(conn);
    }

    private static String httpGet(String url, String bearer) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        conn.setRequestProperty("User-Agent", "PocketOCR/1.0");
        if (bearer != null && !bearer.isEmpty()) {
            conn.setRequestProperty("Authorization", bearer);
        }
        return readResponse(conn);
    }

    private static String readResponse(HttpURLConnection conn) throws Exception {
        int code = conn.getResponseCode();
        InputStream in = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String text = in == null ? "" : readAll(in);
        conn.disconnect();
        if (code < 200 || code >= 300) {
            String snippet = text.length() > 240 ? text.substring(0, 240) : text;
            if (code == 401 || code == 403) {
                throw new ApiException(code, "auth", "鉴权失败（HTTP " + code + "）：访问令牌无效或无权限");
            }
            if (code == 429) {
                throw new ApiException(code, "quota", "请求被限流或今日免费额度已用完（HTTP 429）");
            }
            if (code == 413) {
                throw new ApiException(code, "toolarge", "文件太大（HTTP 413）");
            }
            if (code == 422) {
                throw new ApiException(code, "bad", "请求参数错误（HTTP 422）" + (snippet.isEmpty() ? "" : "：" + snippet));
            }
            if (code == 404) {
                throw new ApiException(code, "notfound", "任务不存在或已过期（HTTP 404）");
            }
            if (code >= 500) {
                throw new ApiException(code, "transient", "服务繁忙或处理超时（HTTP " + code + "），请稍后再试");
            }
            throw new ApiException(code, "bad", "HTTP " + code + (snippet.isEmpty() ? "" : "：" + snippet));
        }
        return text;
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        in.close();
        return bos.toString("UTF-8");
    }
}
