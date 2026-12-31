package xyz.zjl.pocketocr;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 批量识别界面：选 PDF 课本 / 多张图片 → 选模型 → 手机本地拆页并发提交 → 进度、暂停/继续、导出 Markdown。
 */
public class BatchActivity extends Activity {

    private static final int REQ_PDF = 201;
    private static final int REQ_IMAGES = 202;

    private static final int C_PAGE = Color.parseColor("#F4F6F9");
    private static final int C_PRIMARY = Color.parseColor("#2563EB");
    private static final int C_TEXT = Color.parseColor("#14171A");
    private static final int C_SUB = Color.parseColor("#6B7280");
    private static final int C_HINT = Color.parseColor("#9AA1AC");
    private static final int C_STROKE = Color.parseColor("#DCE1E8");
    private static final int C_WARN = Color.parseColor("#B45309");
    private static final int C_OK = Color.parseColor("#059669");

    private static final String[] MODELS = {"PaddleOCR-VL-1.8", "PP-OCRv6", "PP-OCRv5"};
    private static final String[] MODEL_DESC = {
            "PaddleOCR-VL-1.8（课本推荐：输出 Markdown，保留标题/公式/表格）",
            "PP-OCRv6（只输出文字行，速度较快）",
            "PP-OCRv5（上一代纯文字识别）"
    };

    private interface ModelAction {
        void run(String model);
    }

    private BatchEngine engine;
    private SharedPreferences prefs;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private LinearLayout taskContainer;
    private TextView emptyView;
    private TextView tokenWarn;
    private TextView importStatus;
    private TextView modelHint;
    private TextView btnPdf;
    private TextView btnImages;
    private boolean importing = false;

    private final BatchEngine.Listener listener = new BatchEngine.Listener() {
        @Override
        public void onBatchChanged() {
            scheduleRefresh();
        }
    };

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refresh();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("pocketocr", MODE_PRIVATE);
        engine = BatchEngine.get(this);
        setContentView(buildUi());
        handleIncoming(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncoming(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        engine.setListener(listener);
        refresh();
        if (engine.hasRunnableWork()) {
            BatchService.start(this);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        engine.setListener(null);
        main.removeCallbacks(refreshRunnable);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    // ---------------------------------------------------------------- UI 构建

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

    private Drawable withRipple(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable base = roundRect(fill, radiusDp, strokeColor, strokeDp);
        return new RippleDrawable(ColorStateList.valueOf(0x1F000000), base, null);
    }

    private TextView makeOutlineButton(String text) {
        return makeOutlineButton(text, 14);
    }

    private TextView makeOutlineButton(String text, float size) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(size);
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
        tv.setTextSize(15);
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
        tv.setPadding(dp(6), 0, dp(10), 0);
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_PAGE);
        root.setPadding(dp(16), dp(10), dp(16), dp(12));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = makeTextButton("‹ 返回");
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
        TextView title = new TextView(this);
        title.setText("批量识别 · 大文件");
        title.setTextSize(20);
        title.setTextColor(C_TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(title, new LinearLayout.LayoutParams(0, dp(36), 1f));
        root.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout pickRow = new LinearLayout(this);
        pickRow.setOrientation(LinearLayout.HORIZONTAL);
        btnPdf = makePrimaryButton("选 PDF 电子课本");
        btnImages = makeOutlineButton("选多张图片", 15);
        btnPdf.setOnClickListener(v -> pickPdf());
        btnImages.setOnClickListener(v -> pickImages());
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, dp(48), 1.15f);
        p1.rightMargin = dp(6);
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        p2.leftMargin = dp(6);
        pickRow.addView(btnPdf, p1);
        pickRow.addView(btnImages, p2);
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prlp.topMargin = dp(8);
        root.addView(pickRow, prlp);

        TextView hint = new TextView(this);
        hint.setText("手机上把 PDF 逐页渲染成图片（每页一个任务），并发提交到 PaddleOCR 官方在线服务，云端异步排队处理。"
                + "锁屏、切后台也会继续跑；关掉 App 再打开会自动接着处理，已提交的页不会重复消耗额度。");
        hint.setTextSize(12);
        hint.setTextColor(C_SUB);
        hint.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(10);
        root.addView(hint, hlp);

        tokenWarn = new TextView(this);
        tokenWarn.setText("还没有填 AI Studio 访问令牌：请回到主界面右上角「设置」填写后再来批量识别。");
        tokenWarn.setTextSize(12);
        tokenWarn.setTextColor(C_WARN);
        tokenWarn.setBackground(roundRect(Color.parseColor("#FEF3C7"), 10, Color.parseColor("#FDE68A"), 1));
        tokenWarn.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = dp(8);
        root.addView(tokenWarn, wlp);

        importStatus = new TextView(this);
        importStatus.setTextSize(12);
        importStatus.setTextColor(C_PRIMARY);
        importStatus.setVisibility(View.GONE);
        LinearLayout.LayoutParams islp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        islp.topMargin = dp(6);
        root.addView(importStatus, islp);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(10), 0, dp(8));
        emptyView = new TextView(this);
        emptyView.setText("还没有批量任务\n点上方按钮选择 PDF 电子课本或多张图片");
        emptyView.setTextColor(C_HINT);
        emptyView.setTextSize(13);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setLineSpacing(dp(4), 1f);
        content.addView(emptyView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));
        taskContainer = new LinearLayout(this);
        taskContainer.setOrientation(LinearLayout.VERTICAL);
        content.addView(taskContainer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.addView(content, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        modelHint = new TextView(this);
        modelHint.setTextSize(11);
        modelHint.setTextColor(C_HINT);
        modelHint.setLineSpacing(dp(2), 1f);
        root.addView(modelHint, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return root;
    }

    // ---------------------------------------------------------------- 刷新

    private void scheduleRefresh() {
        main.removeCallbacks(refreshRunnable);
        main.postDelayed(refreshRunnable, 200);
    }

    private void refresh() {
        if (isFinishing()) {
            return;
        }
        List<BatchEngine.TaskInfo> infos = engine.snapshotInfos();
        taskContainer.removeAllViews();
        emptyView.setVisibility(infos.isEmpty() ? View.VISIBLE : View.GONE);
        for (BatchEngine.TaskInfo ti : infos) {
            taskContainer.addView(buildTaskCard(ti));
        }
        boolean noToken = prefs.getString("paddle_token", "").trim().isEmpty();
        tokenWarn.setVisibility(noToken ? View.VISIBLE : View.GONE);
        modelHint.setText("仅支持 PaddleOCR 官方在线（AI Studio 令牌）。上次选用的模型：" + currentModel()
                + "，并发 " + workerLabel() + " 路（可在主界面「设置」里改）。导出文件为 full.md / full.txt / meta.json。");
        updateImportUi();
    }

    private String currentModel() {
        String m = prefs.getString("paddle_model", "").trim();
        return m.isEmpty() ? MODELS[0] : m;
    }

    private String workerLabel() {
        String w = prefs.getString("batch_workers", "4").trim();
        return w.isEmpty() ? "4" : w;
    }

    private View buildTaskCard(final BatchEngine.TaskInfo ti) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundRect(Color.WHITE, 16, C_STROKE, 1));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = dp(10);
        card.setLayoutParams(clp);

        boolean allDone = ti.pending == 0 && ti.failed == 0 && !ti.deleted;

        // 标题行：文件名 + 状态
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(this);
        name.setText(ti.name);
        name.setTextSize(15);
        name.setTextColor(C_TEXT);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        head.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView badge = new TextView(this);
        String badgeText;
        int badgeColor;
        if (ti.deleted) {
            badgeText = "取消中";
            badgeColor = C_SUB;
        } else if (allDone) {
            badgeText = "已完成";
            badgeColor = C_OK;
        } else if (ti.paused) {
            badgeText = "已暂停";
            badgeColor = C_WARN;
        } else if (ti.active > 0) {
            badgeText = "识别中";
            badgeColor = C_PRIMARY;
        } else if (ti.failed > 0 && ti.pending == 0) {
            badgeText = "有失败";
            badgeColor = C_WARN;
        } else {
            badgeText = "等待中";
            badgeColor = C_SUB;
        }
        badge.setText(badgeText);
        badge.setTextSize(12);
        badge.setTextColor(badgeColor);
        badge.setPadding(dp(8), dp(2), 0, dp(2));
        head.addView(badge, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(head, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 进度条
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(Math.max(1, ti.total));
        pb.setProgress(Math.min(ti.done, ti.total));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            pb.setProgressTintList(ColorStateList.valueOf(C_PRIMARY));
        }
        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        pblp.topMargin = dp(8);
        card.addView(pb, pblp);

        // 统计行
        StringBuilder sb = new StringBuilder();
        sb.append(ti.done).append(" / ").append(ti.total).append(" 页");
        if (ti.failed > 0) {
            sb.append(" · 失败 ").append(ti.failed).append(" 页");
        }
        if (ti.active > 0 && !ti.deleted) {
            sb.append(" · ").append(ti.active).append(" 路处理中");
        }
        sb.append(" · ").append(ti.model);
        TextView status = new TextView(this);
        status.setText(sb.toString());
        status.setTextSize(12);
        status.setTextColor(C_SUB);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = dp(6);
        card.addView(status, stlp);

        // 错误 / 提示信息
        if (ti.error != null && !ti.error.trim().isEmpty()) {
            TextView err = new TextView(this);
            err.setText(ti.error.trim());
            err.setTextSize(12);
            err.setTextColor(C_WARN);
            err.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            elp.topMargin = dp(6);
            card.addView(err, elp);
        }

        // 操作按钮
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(10);

        if (!ti.deleted && !allDone) {
            final boolean pausedNow = ti.paused;
            String label;
            if (pausedNow || ti.pending == 0) {
                label = ti.failed > 0 && ti.pending == 0 ? "重试失败页" : "继续";
            } else {
                label = "暂停";
            }
            TextView btn = makeOutlineButton(label);
            btn.setTextSize(13);
            btn.setOnClickListener(v -> {
                if (pausedNow || ti.pending == 0) {
                    engine.resumeTask(ti.id);
                    BatchService.start(BatchActivity.this);
                } else {
                    engine.pauseTask(ti.id);
                }
                scheduleRefresh();
            });
            btns.addView(btn, weighted(1f, dp(40), 0, 5));
        }

        TextView btnExport = makeOutlineButton("导出");
        btnExport.setTextSize(13);
        boolean canExport = ti.done > 0 && !ti.deleted;
        btnExport.setEnabled(canExport);
        btnExport.setAlpha(canExport ? 1f : 0.4f);
        btnExport.setOnClickListener(v -> {
            if (canExport) {
                startExport(ti);
            }
        });
        btns.addView(btnExport, weighted(1f, dp(40), 0, 5));

        TextView btnDel = makeOutlineButton("删除");
        btnDel.setTextSize(13);
        btnDel.setTextColor(Color.parseColor("#B91C1C"));
        btnDel.setOnClickListener(v -> confirmDelete(ti));
        btns.addView(btnDel, weighted(1f, dp(40), 0, 0));

        card.addView(btns, blp);
        return card;
    }

    private LinearLayout.LayoutParams weighted(float weight, int height, int left, int right) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, height, weight);
        lp.leftMargin = dp(left);
        lp.rightMargin = dp(right);
        return lp;
    }

    // ---------------------------------------------------------------- 选择文件

    private boolean checkToken() {
        if (prefs.getString("paddle_token", "").trim().isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("还没填访问令牌")
                    .setMessage("批量识别使用 PaddleOCR 官方在线服务，需要 AI Studio 访问令牌。\n请返回主界面，在右上角「设置」里填写后再来。")
                    .setPositiveButton("返回填写", (d, w) -> finish())
                    .setNegativeButton("取消", null)
                    .show();
            return false;
        }
        return true;
    }

    private void pickPdf() {
        if (importing || !checkToken()) {
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/pdf");
        try {
            startActivityForResult(i, REQ_PDF);
        } catch (Exception e) {
            toast("无法打开文件选择器：" + msg(e));
        }
    }

    private void pickImages() {
        if (importing || !checkToken()) {
            return;
        }
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(Intent.createChooser(i, "选择图片（可多选，每张算一页）"), REQ_IMAGES);
        } catch (Exception e) {
            toast("无法打开相册：" + msg(e));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) {
            return;
        }
        if (requestCode == REQ_PDF) {
            Uri uri = data.getData();
            if (uri == null) {
                return;
            }
            final String name = queryName(uri, "文档.pdf");
            chooseModelThen(new ModelAction() {
                @Override
                public void run(String model) {
                    importPdf(uri, name, model);
                }
            });
        } else if (requestCode == REQ_IMAGES) {
            final List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) {
                        uris.add(u);
                    }
                }
            }
            if (uris.isEmpty() && data.getData() != null) {
                uris.add(data.getData());
            }
            if (uris.isEmpty()) {
                return;
            }
            final String name = "图片 " + uris.size() + " 张";
            chooseModelThen(new ModelAction() {
                @Override
                public void run(String model) {
                    importImages(uris, name, model);
                }
            });
        }
    }

    private void handleIncoming(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        Uri uri = null;
        if (Intent.ACTION_SEND.equals(action)) {
            String type = intent.getType();
            if (type != null && type.startsWith("application/pdf")) {
                uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            }
        } else if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        }
        if (uri == null) {
            return;
        }
        if (!checkToken()) {
            return;
        }
        final Uri furi = uri;
        final String name = queryName(furi, "文档.pdf");
        chooseModelThen(new ModelAction() {
            @Override
            public void run(String model) {
                importPdf(furi, name, model);
            }
        });
    }

    private String queryName(Uri uri, String fallback) {
        String[] proj = {OpenableColumns.DISPLAY_NAME};
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, proj, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String s = c.getString(idx);
                    if (s != null && !s.trim().isEmpty()) {
                        return s.trim();
                    }
                }
            }
        } catch (Exception ignore) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignore) {
                }
            }
        }
        return fallback;
    }

    private void chooseModelThen(final ModelAction action) {
        String cur = prefs.getString("paddle_model", "").trim();
        int checked = 0;
        for (int i = 0; i < MODELS.length; i++) {
            if (MODELS[i].equals(cur)) {
                checked = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("选择识别模型")
                .setSingleChoiceItems(MODEL_DESC, checked, (d, which) -> {
                    d.dismiss();
                    String m = MODELS[which];
                    prefs.edit().putString("paddle_model", m).apply();
                    action.run(m);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------- 导入与执行

    private void requestNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
                }
            } catch (Exception ignore) {
            }
        }
    }

    private void importPdf(final Uri uri, final String name, final String model) {
        requestNotifPermission();
        setImporting(true, "正在导入 PDF 并读取页数…");
        executor.execute(() -> {
            try {
                final BatchEngine.Task t = engine.createFromPdf(uri, name, model);
                main.post(() -> {
                    setImporting(false, null);
                    if (t.totalPages > 3000) {
                        toast("共 " + t.totalPages + " 页，超过单模型每日约 3000 页免费额度，剩余页次日点「继续」接着跑");
                    }
                    BatchService.start(BatchActivity.this);
                    refresh();
                });
            } catch (final Exception e) {
                main.post(() -> {
                    setImporting(false, null);
                    dialog("导入失败", msg(e));
                });
            }
        });
    }

    private void importImages(final List<Uri> uris, final String name, final String model) {
        requestNotifPermission();
        setImporting(true, "正在导入 " + uris.size() + " 张图片…");
        executor.execute(() -> {
            try {
                final BatchEngine.Task t = engine.createFromImages(uris, name, model);
                main.post(() -> {
                    setImporting(false, null);
                    BatchService.start(BatchActivity.this);
                    refresh();
                });
            } catch (final Exception e) {
                main.post(() -> {
                    setImporting(false, null);
                    dialog("导入失败", msg(e));
                });
            }
        });
    }

    private void setImporting(boolean b, String text) {
        importing = b;
        if (b && text != null) {
            importStatus.setText(text);
        }
        importStatus.setVisibility(b ? View.VISIBLE : View.GONE);
        updateImportUi();
    }

    private void updateImportUi() {
        boolean enabled = !importing;
        btnPdf.setEnabled(enabled);
        btnPdf.setAlpha(enabled ? 1f : 0.5f);
        btnImages.setEnabled(enabled);
        btnImages.setAlpha(enabled ? 1f : 0.5f);
    }

    // ---------------------------------------------------------------- 导出 / 删除

    private void startExport(final BatchEngine.TaskInfo ti) {
        if (ti.done == 0) {
            toast("还没有已完成的页");
            return;
        }
        toast("正在生成 full.md…");
        executor.execute(() -> {
            try {
                final File f = engine.exportMarkdown(ti.id);
                main.post(() -> shareFile(f, ti.name));
            } catch (final Exception e) {
                main.post(() -> dialog("导出失败", msg(e)));
            }
        });
    }

    private void shareFile(File f, String taskName) {
        try {
            Uri u = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.putExtra(Intent.EXTRA_SUBJECT, taskName + " 识别结果");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "导出 " + f.getName() + "（Markdown，同目录还有 full.txt / meta.json）"));
        } catch (Exception e) {
            dialog("导出失败", msg(e));
        }
    }

    private void confirmDelete(final BatchEngine.TaskInfo ti) {
        new AlertDialog.Builder(this)
                .setTitle("删除任务？")
                .setMessage("将删除「" + ti.name + "」的源文件和已识别内容。已经提交到云端的任务无法撤回，但不会再继续查询。")
                .setPositiveButton("删除", (d, w) -> {
                    engine.deleteTask(ti.id);
                    scheduleRefresh();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------------------------------------------------------------- 工具

    private void dialog(String title, String message) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .show();
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private static String msg(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        String m = e.getMessage();
        return m == null || m.trim().isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
