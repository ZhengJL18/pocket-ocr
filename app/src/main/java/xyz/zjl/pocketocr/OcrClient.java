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

/**
 * 在线 OCR 客户端：ocr.space（默认，开箱即用）与百度智能云文字识别（高精度，PaddleOCR 同源云服务）。
 */
final class OcrClient {

    private OcrClient() {
    }

    static final String ENGINE_OCRSPACE = "ocrspace";
    static final String ENGINE_BAIDU = "baidu";
    static final String DEMO_KEY = "helloworld";

    private static final int CONNECT_TIMEOUT_MS = 20000;
    private static final int READ_TIMEOUT_MS = 90000;

    static String recognize(Bitmap bmp, String engine, SharedPreferences prefs) throws Exception {
        if (ENGINE_BAIDU.equals(engine)) {
            return baiduOcr(bmp, prefs);
        }
        return ocrSpace(bmp, prefs);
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

    private static String postMultipart(String url, String[][] fields, String fileField,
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
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(bytes);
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
            throw new IOException("HTTP " + code + (snippet.isEmpty() ? "" : "：" + snippet));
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
