package xyz.zjl.pocketocr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 101;
    private static final int REQ_CAPTURE = 102;
    private static final int MAX_SIDE = 2000;

    private static final int C_PAGE = Color.parseColor("#F4F6F9");
    private static final int C_PRIMARY = Color.parseColor("#2563EB");
    private static final int C_TEXT = Color.parseColor("#14171A");
    private static final int C_SUB = Color.parseColor("#6B7280");
    private static final int C_HINT = Color.parseColor("#9AA1AC");
    private static final int C_STROKE = Color.parseColor("#DCE1E8");
    private static final int C_FIELD = Color.parseColor("#F1F4F8");

    private SharedPreferences prefs;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private ImageView imageView;
    private TextView previewHint;
    private TextView statusView;
    private TextView resultView;
    private TextView resultPlaceholder;
    private TextView resultCount;
    private TextView btnCamera, btnGallery, btnRecognize, btnCopy, btnShare, btnClear;

    private Bitmap currentBitmap;
    private File captureFile;
    private boolean busy = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("pocketocr", MODE_PRIVATE);
        setContentView(buildUi());
        handleIncoming(getIntent());
        updateStatusIdle();
        // 如果上次有没跑完的批量任务，打开 App 时自动接着跑（锁屏/后台由前台服务保证）
        if (BatchEngine.get(this).hasRunnableWork()) {
            BatchService.start(this);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncoming(intent);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    // ---------------------------------------------------------------- UI

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_PAGE);
        root.setPadding(dp(16), dp(10), dp(16), dp(12));

        // 标题栏
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("掌上 OCR");
        title.setTextSize(22);
        title.setTextColor(C_TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView btnBatch = makeTextButton("批量");
        btnBatch.setOnClickListener(v -> startActivity(new Intent(MainActivity.this, BatchActivity.class)));
        header.addView(btnBatch, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
        TextView btnSettings = makeTextButton("设置");
        btnSettings.setOnClickListener(v -> showSettings());
        header.addView(btnSettings, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
        root.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 预览区
        FrameLayout preview = new FrameLayout(this);
        preview.setBackground(roundRect(Color.WHITE, 16, C_STROKE, 1));
        preview.setPadding(dp(8), dp(8), dp(8), dp(8));
        imageView = new ImageView(this);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        imageView.setVisibility(View.GONE);
        preview.addView(imageView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        previewHint = new TextView(this);
        previewHint.setText("拍照、从相册选择，或在其他 App 里把图片分享到本应用");
        previewHint.setTextColor(C_HINT);
        previewHint.setTextSize(13);
        previewHint.setGravity(Gravity.CENTER);
        previewHint.setLineSpacing(dp(4), 1f);
        preview.addView(previewHint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f);
        plp.topMargin = dp(10);
        root.addView(preview, plp);

        // 拍照 / 相册
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        btnCamera = makeOutlineButton("拍照");
        btnGallery = makeOutlineButton("相册");
        btnCamera.setOnClickListener(v -> takePhoto());
        btnGallery.setOnClickListener(v -> pickImage());
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, dp(46), 1f);
        a.rightMargin = dp(6);
        LinearLayout.LayoutParams b = new LinearLayout.LayoutParams(0, dp(46), 1f);
        b.leftMargin = dp(6);
        row.addView(btnCamera, a);
        row.addView(btnGallery, b);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(12);
        root.addView(row, rlp);

        // 识别
        btnRecognize = makePrimaryButton("识别文字");
        btnRecognize.setOnClickListener(v -> runOcr());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50));
        mlp.topMargin = dp(10);
        root.addView(btnRecognize, mlp);

        statusView = new TextView(this);
        statusView.setTextSize(12);
        statusView.setTextColor(C_SUB);
        statusView.setSingleLine(true);
        statusView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(8);
        root.addView(statusView, slp);

        // 结果卡片
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(Color.WHITE, 16, C_STROKE, 1));
        card.setPadding(dp(12), dp(10), dp(12), dp(8));

        LinearLayout rHead = new LinearLayout(this);
        rHead.setOrientation(LinearLayout.HORIZONTAL);
        rHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView rTitle = new TextView(this);
        rTitle.setText("识别结果");
        rTitle.setTextSize(13);
        rTitle.setTextColor(C_SUB);
        rHead.addView(rTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        resultCount = new TextView(this);
        resultCount.setTextSize(12);
        resultCount.setTextColor(C_HINT);
        rHead.addView(resultCount, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(rHead, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        FrameLayout resFrame = new FrameLayout(this);
        resultView = new TextView(this);
        resultView.setTextSize(15.5f);
        resultView.setTextColor(C_TEXT);
        resultView.setLineSpacing(dp(4), 1f);
        resultView.setTextIsSelectable(true);
        resFrame.addView(resultView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        resultPlaceholder = new TextView(this);
        resultPlaceholder.setText("识别结果会显示在这里");
        resultPlaceholder.setTextColor(C_HINT);
        resultPlaceholder.setTextSize(13);
        resFrame.addView(resultPlaceholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        scroll.addView(resFrame, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scp.topMargin = dp(6);
        card.addView(scroll, scp);

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        clp.topMargin = dp(8);
        root.addView(card, clp);

        // 复制 / 分享 / 清空
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        btnCopy = makeOutlineButton("复制");
        btnShare = makeOutlineButton("分享");
        btnClear = makeOutlineButton("清空");
        btnCopy.setOnClickListener(v -> copyResult());
        btnShare.setOnClickListener(v -> shareResult());
        btnClear.setOnClickListener(v -> clearAll());
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        c1.rightMargin = dp(5);
        LinearLayout.LayoutParams c2 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        c2.leftMargin = dp(5);
        c2.rightMargin = dp(5);
        LinearLayout.LayoutParams c3 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        c3.leftMargin = dp(5);
        bottom.addView(btnCopy, c1);
        bottom.addView(btnShare, c2);
        bottom.addView(btnClear, c3);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(10);
        root.addView(bottom, blp);

        return root;
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundRect(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) {
            g.setStroke(dp(strokeDp), strokeColor);
        }
        return g;
    }

    private android.graphics.drawable.Drawable withRipple(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable base = roundRect(fill, radiusDp, strokeColor, strokeDp);
        return new RippleDrawable(ColorStateList.valueOf(0x1F000000), base, null);
    }

    private TextView makeOutlineButton(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15);
        tv.setTextColor(C_TEXT);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(withRipple(Color.WHITE, 12, C_STROKE, 1));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private TextView makePrimaryButton(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(16);
        tv.setTextColor(Color.WHITE);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(withRipple(C_PRIMARY, 14, 0, 0));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private TextView makeTextButton(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTextColor(C_PRIMARY);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), 0, dp(4), 0);
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    // ---------------------------------------------------------------- 选图

    private void takePhoto() {
        if (busy) {
            return;
        }
        try {
            File dir = new File(getCacheDir(), "capture");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("无法创建缓存目录");
            }
            captureFile = new File(dir, "shot_" + System.currentTimeMillis() + ".jpg");
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", captureFile);
            Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            i.putExtra(MediaStore.EXTRA_OUTPUT, uri);
            i.setClipData(ClipData.newRawUri("", uri));
            i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(i, REQ_CAPTURE);
        } catch (ActivityNotFoundException e) {
            toast("未找到相机应用");
        } catch (Exception e) {
            toast("无法启动相机：" + e.getMessage());
        }
    }

    private void pickImage() {
        if (busy) {
            return;
        }
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(Intent.createChooser(i, "选择图片"), REQ_PICK);
        } catch (Exception e) {
            toast("无法打开相册：" + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK) {
            return;
        }
        if (requestCode == REQ_PICK) {
            if (data == null || data.getData() == null) {
                return;
            }
            setImage(data.getData());
        } else if (requestCode == REQ_CAPTURE) {
            if (captureFile != null && captureFile.length() > 0) {
                setImage(FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", captureFile));
            } else {
                toast("没有拍到照片");
            }
        }
    }

    private void handleIncoming(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) {
            return;
        }
        String type = intent.getType();
        if (type == null || !type.startsWith("image/")) {
            return;
        }
        Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
        if (stream != null) {
            setImage(stream);
        }
    }

    private void setImage(Uri uri) {
        try {
            Bitmap bmp = decodeBitmap(uri);
            currentBitmap = bmp;
            imageView.setImageBitmap(bmp);
            imageView.setVisibility(View.VISIBLE);
            previewHint.setVisibility(View.GONE);
            resultView.setText("");
            resultPlaceholder.setVisibility(View.VISIBLE);
            resultCount.setText("");
        } catch (Exception e) {
            toast("读取图片失败：" + e.getMessage());
        }
    }

    private Bitmap decodeBitmap(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                throw new IOException("无法打开图片");
            }
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new IOException("不是有效的图片");
        }
        int sample = 1;
        int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
        while (maxDim / (sample * 2) >= MAX_SIDE) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                throw new IOException("无法打开图片");
            }
            bmp = BitmapFactory.decodeStream(in, null, opts);
        }
        if (bmp == null) {
            throw new IOException("图片解码失败");
        }

        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in != null) {
                ExifInterface exif = new ExifInterface(in);
                orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            }
        } catch (Exception ignore) {
            // 没有 EXIF 时按正常方向处理
        }
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90:
                m.postRotate(90);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                m.postRotate(180);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                m.postRotate(270);
                break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                m.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                m.postScale(1, -1);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                m.postRotate(90);
                m.postScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                m.postRotate(270);
                m.postScale(-1, 1);
                break;
            default:
                break;
        }
        if (!m.isIdentity()) {
            Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (rotated != bmp) {
                bmp = rotated;
            }
        }
        int maxSide = Math.max(bmp.getWidth(), bmp.getHeight());
        if (maxSide > MAX_SIDE) {
            float s = MAX_SIDE / (float) maxSide;
            bmp = Bitmap.createScaledBitmap(bmp,
                    Math.max(1, Math.round(bmp.getWidth() * s)),
                    Math.max(1, Math.round(bmp.getHeight() * s)), true);
        }
        return bmp;
    }

    // ---------------------------------------------------------------- 识别

    private void runOcr() {
        if (busy) {
            return;
        }
        if (currentBitmap == null) {
            toast("请先拍照或选择一张图片");
            return;
        }
        final Bitmap bmp = currentBitmap;
        final String engine = prefs.getString("engine", OcrClient.ENGINE_OCRSPACE);
        setBusy(true);
        final long start = System.currentTimeMillis();
        executor.execute(() -> {
            try {
                final String text = OcrClient.recognize(bmp, engine, prefs);
                final long ms = System.currentTimeMillis() - start;
                main.post(() -> {
                    setBusy(false);
                    resultView.setText(text);
                    resultPlaceholder.setVisibility(View.GONE);
                    resultCount.setText(text.length() + " 字");
                    statusView.setText("识别完成 · " + String.format(Locale.US, "%.1f", ms / 1000.0)
                            + " s · " + engineLabel(engine));
                });
            } catch (final Exception e) {
                main.post(() -> {
                    setBusy(false);
                    statusView.setText("识别失败");
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("识别失败")
                            .setMessage(msg)
                            .setPositiveButton("知道了", null)
                            .show();
                });
            }
        });
    }

    private void setBusy(boolean b) {
        busy = b;
        btnRecognize.setEnabled(!b);
        btnRecognize.setAlpha(b ? 0.6f : 1f);
        btnRecognize.setText(b ? "识别中…" : "识别文字");
        btnCamera.setEnabled(!b);
        btnCamera.setAlpha(b ? 0.5f : 1f);
        btnGallery.setEnabled(!b);
        btnGallery.setAlpha(b ? 0.5f : 1f);
        if (b) {
            statusView.setText("正在上传并识别，请稍候…");
        } else {
            updateStatusIdle();
        }
    }

    private void updateStatusIdle() {
        statusView.setText("当前引擎：" + engineLabel(prefs.getString("engine", OcrClient.ENGINE_OCRSPACE)));
    }

    private String engineLabel(String engine) {
        if (OcrClient.ENGINE_PADDLE.equals(engine)) {
            boolean ready = !prefs.getString("paddle_token", "").trim().isEmpty();
            String model = prefs.getString("paddle_model", "").trim();
            if (model.isEmpty()) {
                model = "PP-OCRv6";
            }
            return "PaddleOCR 官方在线（" + model + "）" + (ready ? "" : " · 未填访问令牌");
        }
        if (OcrClient.ENGINE_BAIDU.equals(engine)) {
            boolean ready = !prefs.getString("baidu_ak", "").trim().isEmpty()
                    && !prefs.getString("baidu_sk", "").trim().isEmpty();
            return "百度智能云 OCR（高精度）" + (ready ? "" : " · 未填 AK/SK");
        }
        boolean ownKey = !prefs.getString("ocrspace_key", "").trim().isEmpty();
        return "ocr.space 极速识别" + (ownKey ? "（自备 Key）" : "（演示 Key）");
    }

    // ---------------------------------------------------------------- 结果操作

    private void copyResult() {
        String text = resultView.getText().toString();
        if (text.isEmpty()) {
            toast("还没有识别结果");
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("ocr", text));
            toast("已复制到剪贴板");
        }
    }

    private void shareResult() {
        String text = resultView.getText().toString();
        if (text.isEmpty()) {
            toast("还没有识别结果");
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(send, "分享识别结果"));
    }

    private void clearAll() {
        if (busy) {
            return;
        }
        currentBitmap = null;
        imageView.setImageDrawable(null);
        imageView.setVisibility(View.GONE);
        previewHint.setVisibility(View.VISIBLE);
        resultView.setText("");
        resultCount.setText("");
        resultPlaceholder.setVisibility(View.VISIBLE);
        updateStatusIdle();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ---------------------------------------------------------------- 设置

    private TextView fieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(C_SUB);
        tv.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private EditText makeField(String value, String hint, boolean password) {
        EditText et = new EditText(this);
        et.setText(value);
        et.setHint(hint);
        et.setTextSize(14);
        et.setTextColor(C_TEXT);
        et.setHintTextColor(C_HINT);
        et.setSingleLine(true);
        et.setPadding(dp(10), dp(10), dp(10), dp(10));
        et.setBackground(withRipple(C_FIELD, 10, C_STROKE, 1));
        if (password) {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        } else {
            et.setInputType(InputType.TYPE_CLASS_TEXT);
        }
        return et;
    }

    private void showSettings() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(4), dp(20), dp(8));
        sv.addView(box);

        box.addView(fieldLabel("识别引擎"));
        RadioGroup rg = new RadioGroup(this);
        RadioButton rbPaddle = new RadioButton(this);
        rbPaddle.setId(View.generateViewId());
        rbPaddle.setText("PaddleOCR 官方在线（AI Studio 访问令牌）");
        RadioButton rbSpeed = new RadioButton(this);
        rbSpeed.setId(View.generateViewId());
        rbSpeed.setText("极速识别（ocr.space · 开箱即用）");
        RadioButton rbBaidu = new RadioButton(this);
        rbBaidu.setId(View.generateViewId());
        rbBaidu.setText("百度智能云 OCR（高精度 · 需 AK/SK）");
        rg.addView(rbPaddle);
        rg.addView(rbSpeed);
        rg.addView(rbBaidu);
        String savedEngine = prefs.getString("engine", OcrClient.ENGINE_OCRSPACE);
        RadioButton savedRb = rbSpeed;
        if (OcrClient.ENGINE_PADDLE.equals(savedEngine)) {
            savedRb = rbPaddle;
        } else if (OcrClient.ENGINE_BAIDU.equals(savedEngine)) {
            savedRb = rbBaidu;
        }
        rg.check(savedRb.getId());
        box.addView(rg);

        box.addView(fieldLabel("AI Studio 访问令牌（在 aistudio.baidu.com/usercenter/token 复制；PaddleOCR 官方在线服务用它鉴权。令牌只保存在本机，不会上传到别处）"));
        EditText etPaddleToken = makeField(prefs.getString("paddle_token", ""), "粘贴 AI Studio 访问令牌", true);
        box.addView(etPaddleToken);

        box.addView(fieldLabel("PaddleOCR 模型（PP-OCRv6 默认；也可填 PP-OCRv5、PaddleOCR-VL-1.8 等文档解析模型）"));
        String savedModel = prefs.getString("paddle_model", "").trim();
        EditText etPaddleModel = makeField(savedModel, "PP-OCRv6", false);
        etPaddleModel.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        box.addView(etPaddleModel);

        box.addView(fieldLabel("批量并发数（1–8，默认 4；每次开始/继续批量任务时生效，数值太大容易被服务限流）"));
        EditText etWorkers = makeField(prefs.getString("batch_workers", "4"), "4", false);
        etWorkers.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(etWorkers);

        box.addView(fieldLabel("ocr.space API Key（留空则用演示 Key，有频率限制仅供测试；免费个人 Key 在 ocr.space/ocrapi/freekey 申请）"));        EditText etKey = makeField(prefs.getString("ocrspace_key", ""), "留空 = 演示 Key", false);
        etKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        box.addView(etKey);

        box.addView(fieldLabel("百度智能云 API Key"));
        EditText etAk = makeField(prefs.getString("baidu_ak", ""), "百度智能云控制台 → 文字识别 → 应用列表", false);
        box.addView(etAk);

        box.addView(fieldLabel("百度智能云 Secret Key（密钥只保存在本机，不会上传到别处）"));
        EditText etSk = makeField(prefs.getString("baidu_sk", ""), "Secret Key", true);
        box.addView(etSk);

        new AlertDialog.Builder(this)
                .setTitle("识别设置")
                .setView(sv)
                .setPositiveButton("保存", (d, w) -> {
                    String engine = OcrClient.ENGINE_OCRSPACE;
                    if (rg.getCheckedRadioButtonId() == rbPaddle.getId()) {
                        engine = OcrClient.ENGINE_PADDLE;
                    } else if (rg.getCheckedRadioButtonId() == rbBaidu.getId()) {
                        engine = OcrClient.ENGINE_BAIDU;
                    }
                    String model = etPaddleModel.getText().toString().trim();
                    if (model.isEmpty()) {
                        model = "PP-OCRv6";
                    }
                    int workers;
                    try {
                        workers = Integer.parseInt(etWorkers.getText().toString().trim());
                    } catch (Exception ex) {
                        workers = 4;
                    }
                    if (workers < 1) {
                        workers = 1;
                    }
                    if (workers > 8) {
                        workers = 8;
                    }
                    prefs.edit()
                            .putString("engine", engine)
                            .putString("paddle_token", etPaddleToken.getText().toString().trim())
                            .putString("paddle_model", model)
                            .putString("batch_workers", String.valueOf(workers))
                            .putString("ocrspace_key", etKey.getText().toString().trim())
                            .putString("baidu_ak", etAk.getText().toString().trim())
                            .putString("baidu_sk", etSk.getText().toString().trim())
                            .remove("baidu_token")
                            .remove("baidu_token_exp")
                            .apply();
                    updateStatusIdle();
                    toast("已保存");
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
