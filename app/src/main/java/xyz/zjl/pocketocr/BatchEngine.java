package xyz.zjl.pocketocr;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * 手机端的大文件批量识别引擎：
 * PDF 逐页用系统 PdfRenderer 渲染成 JPEG（不需要任何第三方库）→ 每页一个异步任务并发提交到
 * PaddleOCR 官方在线服务 → 轮询 → 下载结果 JSONL → 逐页写 pages/pNNNN.md → 全部结束后拼成 full.md / full.txt / meta.json。
 * 每页状态（未提交 / 已提交 jobId / 完成 / 失败）持久化在 files/batch/<taskId>/task.json，
 * 进程被杀、App 被关掉后重新打开会自动接着跑，已提交的页继续轮询同一个 jobId，不会重复消耗额度。
 */
final class BatchEngine {

    interface Listener {
        void onBatchChanged();
    }

    interface Notifier {
        void onNotify(String text);
    }

    interface IdleCallback {
        void onEngineIdle(int gen);
    }

    private static final int RENDER_LONG_SIDE = 2000;
    private static final int MAX_PAGE_BYTES = 1500 * 1024;
    private static final long POLL_INTERVAL_MS = 1500L;
    private static final long POLL_WINDOW_MS = 10 * 60 * 1000L;
    private static final int MAX_SUBMIT_ATTEMPTS = 6;
    private static final int MAX_PAGE_ERRORS = 40;
    private static final long[] BACKOFF_MS = {3000L, 6000L, 12000L, 24000L, 30000L};

    static final class Page {
        int n;
        String state = "new"; // new | submitted | done | failed
        String jobId = "";
        String error = "";
        int attempts = 0;
        // 仅运行时使用，不持久化
        boolean inFlight = false;
        long notBefore = 0L;
    }

    static final class Task {
        String id = "";
        String name = "";
        String model = "";
        boolean pdf = true;
        int totalPages = 0;
        boolean paused = false;
        String error = "";
        long createdAt = 0L;
        File dir;
        final List<Page> pages = new ArrayList<>();
        // 仅运行时
        volatile boolean deleted = false;
        int active = 0;
    }

    /** 给界面用的只读快照，避免界面线程读引擎内部对象。 */
    static final class TaskInfo {
        String id = "";
        String name = "";
        String model = "";
        String error = "";
        boolean paused = false;
        boolean deleted = false;
        int total = 0;
        int done = 0;
        int failed = 0;
        int pending = 0;
        int active = 0;
        long createdAt = 0L;
    }

    private static final class CancelledException extends RuntimeException {
    }

    private static BatchEngine sInstance;

    static synchronized BatchEngine get(Context ctx) {
        if (sInstance == null) {
            sInstance = new BatchEngine(ctx.getApplicationContext());
        }
        return sInstance;
    }

    private final Context app;
    private final SharedPreferences prefs;
    private final File root;
    private final Object lock = new Object();
    private final Object renderLock = new Object();
    private final List<Task> tasks = new ArrayList<>();
    private final Map<String, PdfRenderer> renderers = new HashMap<>();
    private final Map<String, ParcelFileDescriptor> pfds = new HashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private volatile Listener listener;
    private volatile Notifier notifier;
    private volatile IdleCallback idleCallback;

    private boolean schedulerRunning = false;
    private int schedulerGen = 0;
    private int rr = 0;
    private long lastNotify = 0L;

    private BatchEngine(Context app) {
        this.app = app;
        this.prefs = app.getSharedPreferences("pocketocr", Context.MODE_PRIVATE);
        this.root = new File(app.getFilesDir(), "batch");
        synchronized (lock) {
            loadLocked();
        }
    }

    void setListener(Listener l) {
        listener = l;
    }

    void setNotifier(Notifier n) {
        notifier = n;
    }

    void setIdleCallback(IdleCallback c) {
        idleCallback = c;
    }

    // ---------------------------------------------------------------- 对外查询

    List<TaskInfo> snapshotInfos() {
        synchronized (lock) {
            List<TaskInfo> out = new ArrayList<>();
            for (Task t : tasks) {
                TaskInfo ti = new TaskInfo();
                ti.id = t.id;
                ti.name = t.name;
                ti.model = t.model;
                ti.error = t.error == null ? "" : t.error;
                ti.paused = t.paused;
                ti.deleted = t.deleted;
                ti.total = t.totalPages;
                ti.createdAt = t.createdAt;
                for (Page p : t.pages) {
                    if ("done".equals(p.state)) {
                        ti.done++;
                    } else if ("failed".equals(p.state)) {
                        ti.failed++;
                    } else {
                        ti.pending++;
                    }
                }
                ti.active = t.active;
                out.add(ti);
            }
            return out;
        }
    }

    boolean hasRunnableWork() {
        synchronized (lock) {
            for (Task t : tasks) {
                if (t.deleted || t.paused) {
                    continue;
                }
                for (Page p : t.pages) {
                    if ("new".equals(p.state) || "submitted".equals(p.state)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    boolean isRunning() {
        synchronized (lock) {
            return schedulerRunning;
        }
    }

    String summary() {
        synchronized (lock) {
            int done = 0;
            int total = 0;
            int activeTasks = 0;
            String firstName = null;
            int firstDone = 0;
            int firstTotal = 0;
            for (Task t : tasks) {
                if (t.deleted) {
                    continue;
                }
                int d = 0;
                int pending = 0;
                for (Page pg : t.pages) {
                    if ("done".equals(pg.state)) {
                        d++;
                    } else if (!"failed".equals(pg.state)) {
                        pending++;
                    }
                }
                done += d;
                total += t.totalPages;
                if (pending > 0 && !t.paused) {
                    activeTasks++;
                    if (firstName == null) {
                        firstName = t.name;
                        firstDone = d;
                        firstTotal = t.totalPages;
                    }
                }
            }
            if (activeTasks == 0) {
                return total == 0 ? "没有任务" : "任务已暂停或结束（已完成 " + done + "/" + total + " 页）";
            }
            if (activeTasks == 1) {
                return firstName + "  " + firstDone + "/" + firstTotal + " 页";
            }
            return activeTasks + " 个任务进行中 · 总进度 " + done + "/" + total + " 页";
        }
    }

    int[] overallCounts() {
        synchronized (lock) {
            int done = 0;
            int total = 0;
            for (Task t : tasks) {
                if (t.deleted) {
                    continue;
                }
                total += t.totalPages;
                for (Page p : t.pages) {
                    if ("done".equals(p.state)) {
                        done++;
                    }
                }
            }
            return new int[]{done, total};
        }
    }

    // ---------------------------------------------------------------- 创建任务

    Task createFromPdf(Uri uri, String name, String model) throws IOException {
        String id = "b" + System.currentTimeMillis();
        File dir = new File(root, id);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建任务目录（存储空间不足？）");
        }
        try {
            File pdf = new File(dir, "source.pdf");
            copyUri(uri, pdf);
            int count;
            ParcelFileDescriptor pfd = null;
            PdfRenderer r = null;
            try {
                pfd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
                r = new PdfRenderer(pfd);
                count = r.getPageCount();
            } catch (SecurityException se) {
                throw new IOException("PDF 已加密（需要打开密码），无法处理");
            } catch (IOException ioe) {
                throw new IOException("PDF 无法打开，文件可能损坏");
            } finally {
                if (r != null) {
                    try {
                        r.close();
                    } catch (Exception ignore) {
                    }
                }
                if (pfd != null) {
                    try {
                        pfd.close();
                    } catch (Exception ignore) {
                    }
                }
            }
            if (count <= 0) {
                throw new IOException("PDF 没有页面");
            }
            Task t = new Task();
            t.id = id;
            t.name = name == null || name.trim().isEmpty() ? "未命名.pdf" : name.trim();
            t.model = model;
            t.pdf = true;
            t.totalPages = count;
            t.createdAt = System.currentTimeMillis();
            t.dir = dir;
            for (int i = 1; i <= count; i++) {
                Page p = new Page();
                p.n = i;
                t.pages.add(p);
            }
            synchronized (lock) {
                tasks.add(t);
                saveTaskLocked(t);
            }
            dispatchChanged();
            return t;
        } catch (IOException e) {
            deleteRec(dir);
            throw e;
        } catch (RuntimeException e) {
            deleteRec(dir);
            throw new IOException(e.getMessage() == null ? "导入失败" : e.getMessage());
        }
    }

    Task createFromImages(List<Uri> uris, String name, String model) throws IOException {
        if (uris == null || uris.isEmpty()) {
            throw new IOException("没有选择图片");
        }
        if (uris.size() > 1000) {
            throw new IOException("一次最多支持 1000 张图片");
        }
        String id = "b" + System.currentTimeMillis();
        File dir = new File(root, id);
        File srcDir = new File(dir, "src");
        if (!srcDir.mkdirs() && !srcDir.isDirectory()) {
            throw new IOException("无法创建任务目录（存储空间不足？）");
        }
        try {
            int n = 0;
            for (Uri u : uris) {
                n++;
                File dest = new File(srcDir, String.format(Locale.US, "p%04d.bin", n));
                copyUri(u, dest);
            }
            Task t = new Task();
            t.id = id;
            t.name = name == null || name.trim().isEmpty() ? ("图片 " + n + " 张") : name.trim();
            t.model = model;
            t.pdf = false;
            t.totalPages = n;
            t.createdAt = System.currentTimeMillis();
            t.dir = dir;
            for (int i = 1; i <= n; i++) {
                Page p = new Page();
                p.n = i;
                t.pages.add(p);
            }
            synchronized (lock) {
                tasks.add(t);
                saveTaskLocked(t);
            }
            dispatchChanged();
            return t;
        } catch (IOException e) {
            deleteRec(dir);
            throw e;
        } catch (RuntimeException e) {
            deleteRec(dir);
            throw new IOException(e.getMessage() == null ? "导入失败" : e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 任务控制

    void pauseTask(String id) {
        synchronized (lock) {
            Task t = findLocked(id);
            if (t == null || t.deleted) {
                return;
            }
            t.paused = true;
            saveTaskLocked(t);
            lock.notifyAll();
        }
        dispatchChanged();
    }

    void resumeTask(String id) {
        synchronized (lock) {
            Task t = findLocked(id);
            if (t == null || t.deleted) {
                return;
            }
            t.paused = false;
            t.error = "";
            for (Page p : t.pages) {
                if ("failed".equals(p.state)) {
                    p.state = (p.jobId != null && !p.jobId.isEmpty()) ? "submitted" : "new";
                    p.error = "";
                    p.attempts = 0;
                    p.notBefore = 0L;
                } else if (p.notBefore > 0) {
                    p.notBefore = 0L;
                }
            }
            saveTaskLocked(t);
            lock.notifyAll();
        }
        dispatchChanged();
    }

    void deleteTask(String id) {
        Task removed = null;
        synchronized (lock) {
            Task t = findLocked(id);
            if (t == null) {
                return;
            }
            t.deleted = true;
            t.paused = true;
            if (t.active == 0) {
                tasks.remove(t);
                removed = t;
            }
            lock.notifyAll();
        }
        if (removed != null) {
            disposeTask(removed);
        }
        dispatchChanged();
    }

    File exportMarkdown(String id) throws IOException {
        Task t;
        synchronized (lock) {
            t = findLocked(id);
            if (t == null) {
                throw new IOException("任务不存在");
            }
            assembleLocked(t);
        }
        File f = new File(t.dir, "full.md");
        if (!f.exists()) {
            throw new IOException("暂无可导出的内容");
        }
        return f;
    }

    // ---------------------------------------------------------------- 调度器

    void kick() {
        synchronized (lock) {
            if (!schedulerRunning) {
                schedulerRunning = true;
                final int gen = ++schedulerGen;
                Thread th = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        schedulerLoop(gen);
                    }
                }, "batch-scheduler");
                th.setDaemon(true);
                th.start();
            }
            lock.notifyAll();
        }
        dispatchChanged();
    }

    private int workerCount() {
        int w;
        try {
            w = Integer.parseInt(prefs.getString("batch_workers", "4").trim());
        } catch (Exception e) {
            w = 4;
        }
        if (w < 1) {
            w = 1;
        }
        if (w > 8) {
            w = 8;
        }
        return w;
    }

    private void schedulerLoop(final int gen) {
        boolean idle = false;
        final Semaphore sem = new Semaphore(workerCount());
        try {
            while (true) {
                Task pickT = null;
                Page pickP = null;
                synchronized (lock) {
                    if (gen != schedulerGen) {
                        return;
                    }
                    long now = System.currentTimeMillis();
                    long earliest = Long.MAX_VALUE;
                    boolean delayed = false;
                    int n = tasks.size();
                    search:
                    for (int k = 0; k < n; k++) {
                        Task t = tasks.get((rr + k) % n);
                        if (t.paused || t.deleted) {
                            continue;
                        }
                        for (Page p : t.pages) {
                            if (p.inFlight) {
                                continue;
                            }
                            if (!"new".equals(p.state) && !"submitted".equals(p.state)) {
                                continue;
                            }
                            if (p.notBefore > now) {
                                delayed = true;
                                if (p.notBefore < earliest) {
                                    earliest = p.notBefore;
                                }
                                continue;
                            }
                            pickT = t;
                            pickP = p;
                            p.inFlight = true;
                            t.active++;
                            int size = tasks.size();
                            rr = size > 0 ? (rr + k + 1) % size : 0;
                            break search;
                        }
                    }
                    if (pickP == null) {
                        boolean anyInFlight = false;
                        for (Task t : tasks) {
                            if (t.active > 0) {
                                anyInFlight = true;
                                break;
                            }
                        }
                        if (!delayed && !anyInFlight) {
                            idle = true;
                            schedulerRunning = false;
                            break;
                        }
                        long waitMs = delayed ? Math.max(20L, Math.min(1000L, earliest - now)) : 1000L;
                        lock.wait(waitMs);
                        continue;
                    }
                }
                final Task ft = pickT;
                final Page fp = pickP;
                try {
                    sem.acquire();
                } catch (InterruptedException ie) {
                    synchronized (lock) {
                        fp.inFlight = false;
                        ft.active--;
                        schedulerRunning = false;
                        lock.notifyAll();
                    }
                    Thread.currentThread().interrupt();
                    return;
                }
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        Task toDispose = null;
                        try {
                            processPage(ft, fp);
                        } finally {
                            sem.release();
                            synchronized (lock) {
                                fp.inFlight = false;
                                ft.active--;
                                if (ft.deleted && ft.active == 0 && tasks.remove(ft)) {
                                    toDispose = ft;
                                }
                                lock.notifyAll();
                            }
                            if (toDispose != null) {
                                disposeTask(toDispose);
                            }
                            dispatchChanged();
                        }
                    }
                });
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            synchronized (lock) {
                schedulerRunning = false;
                lock.notifyAll();
            }
        }
        if (idle) {
            cleanupIdle();
            IdleCallback cb = idleCallback;
            if (cb != null) {
                try {
                    cb.onEngineIdle(gen);
                } catch (Throwable ignore) {
                }
            }
        }
    }

    // ---------------------------------------------------------------- 单页处理

    private void processPage(Task t, Page p) {
        try {
            if (t.deleted) {
                return;
            }
            String token = OcrClient.paddleToken(prefs);
            if (p.jobId == null) {
                p.jobId = "";
            }

            // 1) 还没提交过：渲染/压缩成 JPEG 后提交
            if (p.jobId.isEmpty()) {
                byte[] data;
                String fileName;
                if (t.pdf) {
                    data = renderPdfPage(t, p.n - 1);
                    fileName = String.format(Locale.US, "page-%04d.jpg", p.n);
                } else {
                    data = loadImagePage(t, p.n);
                    fileName = String.format(Locale.US, "image-%04d.jpg", p.n);
                }
                checkCancelled(t);
                String jobId = OcrClient.paddleSubmit(token, t.model, fileName, "image/jpeg", data);
                synchronized (lock) {
                    if (t.deleted) {
                        return;
                    }
                    p.jobId = jobId;
                    p.state = "submitted";
                    p.error = "";
                    p.notBefore = 0L;
                    t.error = "";
                    saveTaskLocked(t);
                }
                dispatchChanged();
            }

            // 2) 轮询同一 jobId 直到完成
            long pollStart = System.currentTimeMillis();
            while (true) {
                checkCancelled(t);
                sleepQuietly(POLL_INTERVAL_MS);
                OcrClient.JobStatus st = OcrClient.paddleJobStatus(token, p.jobId);
                if ("done".equals(st.state)) {
                    if (st.jsonUrl.isEmpty()) {
                        throw new OcrClient.ApiException(200, "pollfail", "任务完成但没有返回结果地址");
                    }
                    String jsonl = OcrClient.paddleDownload(st.jsonUrl);
                    String text = OcrClient.extractPaddlePageMd(jsonl);
                    if (text == null) {
                        throw new IOException("结果格式异常，将重试");
                    }
                    writePageFile(t, p.n, text);
                    synchronized (lock) {
                        if (t.deleted) {
                            return;
                        }
                        p.state = "done";
                        p.error = "";
                        p.notBefore = 0L;
                        p.attempts = 0;
                        saveTaskLocked(t);
                        if (allFinishedLocked(t)) {
                            assembleLocked(t);
                        }
                    }
                    dispatchChanged();
                    return;
                }
                if ("failed".equals(st.state)) {
                    String msg = st.errorMsg == null || st.errorMsg.trim().isEmpty() ? "云端任务失败" : st.errorMsg.trim();
                    markPageFailed(t, p, msg, true);
                    return;
                }
                if (System.currentTimeMillis() - pollStart > POLL_WINDOW_MS) {
                    // 释放并发槽位，让调度器稍后继续查询同一个 jobId，不重复提交
                    synchronized (lock) {
                        if (t.deleted) {
                            return;
                        }
                        p.notBefore = System.currentTimeMillis() + 2000L;
                    }
                    return;
                }
            }
        } catch (OcrClient.ApiException e) {
            handleApiError(t, p, e);
        } catch (CancelledException e) {
            // 任务被删除，停止处理，保留磁盘上的状态
        } catch (Exception e) {
            handleTransientError(t, p, e);
        }
    }

    private void handleApiError(Task t, Page p, OcrClient.ApiException e) {
        String kind = e.kind == null ? "" : e.kind;
        String msg = e.getMessage() == null ? "请求失败" : e.getMessage();
        switch (kind) {
            case "auth":
                pauseWithError(t, msg);
                return;
            case "quota":
                pauseWithError(t, "请求被限流或今日免费额度已用完（HTTP 429），任务已自动暂停。稍后点「继续」会接着处理，已完成的页不会重复提交");
                return;
            case "submitfail":
                pauseWithError(t, msg + "（任务已暂停，点「继续」可重试）");
                return;
            case "pollfail":
            case "notfound": {
                synchronized (lock) {
                    if (t.deleted) {
                        return;
                    }
                    p.attempts++;
                    p.jobId = "";
                    p.error = msg;
                    if (p.attempts >= MAX_SUBMIT_ATTEMPTS) {
                        p.state = "failed";
                        p.notBefore = 0L;
                    } else {
                        p.state = "new";
                        p.notBefore = System.currentTimeMillis() + backoffMs(p.attempts);
                    }
                    saveTaskLocked(t);
                    if (allFinishedLocked(t)) {
                        assembleLocked(t);
                    }
                }
                dispatchChanged();
                return;
            }
            case "bad":
            case "toolarge":
                markPageFailed(t, p, msg, true);
                return;
            default:
                // 5xx 等临时错误交给退避重试
                handleTransientError(t, p, e);
        }
    }

    private void handleTransientError(Task t, Page p, Exception e) {
        String msg = e.getMessage() == null || e.getMessage().isEmpty() ? e.getClass().getSimpleName() : e.getMessage();
        synchronized (lock) {
            if (t.deleted) {
                return;
            }
            p.error = msg;
            p.attempts++;
            boolean submitted = p.jobId != null && !p.jobId.isEmpty();
            if (!submitted) {
                if (p.attempts >= MAX_SUBMIT_ATTEMPTS) {
                    p.state = "failed";
                    p.notBefore = 0L;
                } else {
                    p.state = "new";
                    p.notBefore = System.currentTimeMillis() + backoffMs(p.attempts);
                }
            } else {
                if (p.attempts >= MAX_PAGE_ERRORS) {
                    // 保留 jobId，点「继续」后可直接接着查询/下载同一任务
                    p.state = "failed";
                    p.notBefore = 0L;
                } else {
                    p.notBefore = System.currentTimeMillis() + backoffMs(Math.min(p.attempts, 5));
                }
            }
            saveTaskLocked(t);
            if (allFinishedLocked(t)) {
                assembleLocked(t);
            }
        }
        dispatchChanged();
    }

    private void markPageFailed(Task t, Page p, String msg, boolean clearJob) {
        synchronized (lock) {
            if (t.deleted) {
                return;
            }
            p.state = "failed";
            p.error = msg;
            p.attempts = 0;
            p.notBefore = 0L;
            if (clearJob) {
                p.jobId = "";
            }
            saveTaskLocked(t);
            if (allFinishedLocked(t)) {
                assembleLocked(t);
            }
        }
        dispatchChanged();
    }

    private void pauseWithError(Task t, String msg) {
        synchronized (lock) {
            if (t.deleted) {
                return;
            }
            t.paused = true;
            t.error = msg;
            saveTaskLocked(t);
            lock.notifyAll();
        }
        dispatchChanged();
    }

    private static long backoffMs(int attempts) {
        if (attempts <= 0) {
            return BACKOFF_MS[0];
        }
        int idx = Math.min(attempts, BACKOFF_MS.length) - 1;
        return BACKOFF_MS[idx];
    }

    private void checkCancelled(Task t) {
        if (t.deleted) {
            throw new CancelledException();
        }
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new CancelledException();
        }
    }

    // ---------------------------------------------------------------- PDF 渲染 / 图片压缩

    private byte[] renderPdfPage(Task t, int index) throws IOException {
        synchronized (renderLock) {
            PdfRenderer renderer = renderers.get(t.id);
            if (renderer == null) {
                File pdf = new File(t.dir, "source.pdf");
                ParcelFileDescriptor pfd;
                try {
                    pfd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY);
                } catch (Exception e) {
                    throw new IOException("无法读取 PDF 源文件");
                }
                try {
                    renderer = new PdfRenderer(pfd);
                } catch (SecurityException se) {
                    closeQuietly(pfd);
                    throw new IOException("PDF 已加密，无法打开");
                } catch (IOException ioe) {
                    closeQuietly(pfd);
                    throw new IOException("PDF 文件损坏或格式不支持");
                } catch (RuntimeException re) {
                    closeQuietly(pfd);
                    throw new IOException("PDF 文件损坏或格式不支持");
                }
                pfds.put(t.id, pfd);
                renderers.put(t.id, renderer);
            }
            if (index < 0 || index >= renderer.getPageCount()) {
                throw new IOException("页码超出范围");
            }
            PdfRenderer.Page page = renderer.openPage(index);
            Bitmap bmp = null;
            try {
                int pw = page.getWidth();
                int ph = page.getHeight();
                if (pw <= 0 || ph <= 0) {
                    throw new IOException("PDF 页面尺寸异常");
                }
                float s = RENDER_LONG_SIDE / (float) Math.max(pw, ph);
                int w = Math.max(1, Math.round(pw * s));
                int h = Math.max(1, Math.round(ph * s));
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                // transform 传 null：系统自动把整页缩放到目标位图大小（fit to bitmap）
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                return OcrClient.compressJpeg(bmp, RENDER_LONG_SIDE + 16, MAX_PAGE_BYTES);
            } catch (SecurityException se) {
                throw new IOException("PDF 页面已加密，无法渲染");
            } catch (IllegalStateException ise) {
                throw new IOException("PDF 页面渲染失败");
            } finally {
                if (bmp != null && !bmp.isRecycled()) {
                    bmp.recycle();
                }
                page.close();
            }
        }
    }

    private byte[] loadImagePage(Task t, int n) throws IOException {
        File f = new File(new File(t.dir, "src"), String.format(Locale.US, "p%04d.bin", n));
        if (!f.exists()) {
            throw new IOException("找不到第 " + n + " 页对应的源图片");
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new IOException("第 " + n + " 页图片无法解码");
        }
        int sample = 1;
        int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
        while (maxDim / (sample * 2) >= RENDER_LONG_SIDE) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        if (bmp == null) {
            throw new IOException("第 " + n + " 页图片无法解码");
        }
        try {
            int orientation = ExifInterface.ORIENTATION_NORMAL;
            try {
                ExifInterface exif = new ExifInterface(f.getAbsolutePath());
                orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            } catch (Exception ignore) {
                // 没有 EXIF 时按正常方向处理
            }
            Matrix m = orientationMatrix(orientation);
            if (!m.isIdentity()) {
                Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                if (rotated != bmp) {
                    bmp.recycle();
                    bmp = rotated;
                }
            }
            return OcrClient.compressJpeg(bmp, RENDER_LONG_SIDE, MAX_PAGE_BYTES);
        } finally {
            if (bmp != null && !bmp.isRecycled()) {
                bmp.recycle();
            }
        }
    }

    private static Matrix orientationMatrix(int orientation) {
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
        return m;
    }

    private void closeRenderer(String taskId) {
        synchronized (renderLock) {
            PdfRenderer r = renderers.remove(taskId);
            if (r != null) {
                try {
                    r.close();
                } catch (Exception ignore) {
                }
            }
            ParcelFileDescriptor p = pfds.remove(taskId);
            if (p != null) {
                closeQuietly(p);
            }
        }
    }

    private void cleanupIdle() {
        synchronized (renderLock) {
            for (PdfRenderer r : renderers.values()) {
                try {
                    r.close();
                } catch (Exception ignore) {
                }
            }
            renderers.clear();
            for (ParcelFileDescriptor p : pfds.values()) {
                closeQuietly(p);
            }
            pfds.clear();
        }
    }

    private void disposeTask(Task t) {
        closeRenderer(t.id);
        if (t.dir != null) {
            deleteRec(t.dir);
        }
    }

    // ---------------------------------------------------------------- 结果写入与编排

    private void writePageFile(Task t, int n, String text) throws IOException {
        File dir = new File(t.dir, "pages");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法写入结果目录");
        }
        writeAtomic(new File(dir, String.format(Locale.US, "p%04d.md", n)), text == null ? "" : text);
    }

    private boolean allFinishedLocked(Task t) {
        for (Page p : t.pages) {
            if (!"done".equals(p.state) && !"failed".equals(p.state)) {
                return false;
            }
        }
        return true;
    }

    private void assembleLocked(Task t) {
        if (t.dir == null) {
            return;
        }
        File pagesDir = new File(t.dir, "pages");
        StringBuilder md = new StringBuilder();
        StringBuilder plain = new StringBuilder();
        List<Integer> missing = new ArrayList<>();
        int withText = 0;
        for (Page p : t.pages) {
            File f = new File(pagesDir, String.format(Locale.US, "p%04d.md", p.n));
            String text = "";
            if (f.exists()) {
                try {
                    text = readFile(f).trim();
                } catch (IOException ignore) {
                }
            }
            if (text.isEmpty()) {
                missing.add(p.n);
                continue;
            }
            withText++;
            if (md.length() > 0) {
                md.append("\n\n---\n\n");
            }
            md.append("<!-- page ").append(p.n).append(" -->\n\n").append(text);
            if (plain.length() > 0) {
                plain.append("\n\n---\n\n");
            }
            plain.append(text);
        }
        try {
            writeAtomic(new File(t.dir, "full.md"), md + "\n");
            writeAtomic(new File(t.dir, "full.txt"), stripMarkdown(plain.toString()) + "\n");
            JSONObject meta = new JSONObject();
            meta.put("name", t.name);
            meta.put("model", t.model);
            meta.put("total_pages", t.totalPages);
            meta.put("pages_with_text", withText);
            meta.put("missing_pages", new JSONArray(missing));
            meta.put("exported_at", System.currentTimeMillis() / 1000L);
            writeAtomic(new File(t.dir, "meta.json"), meta.toString(2));
        } catch (Exception ignore) {
            // 编排写出失败不影响已完成的逐页结果，导出时会再次尝试
        }
    }

    private static String stripMarkdown(String s) {
        String r = s.replaceAll("(?s)<!--.*?-->", "");
        r = r.replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", "");
        r = r.replaceAll("\\n{3,}", "\n\n");
        return r.trim();
    }

    // ---------------------------------------------------------------- 持久化

    private void loadLocked() {
        if (!root.exists() && !root.mkdirs() && !root.isDirectory()) {
            return;
        }
        File[] dirs = root.listFiles();
        if (dirs == null) {
            return;
        }
        List<File> list = new ArrayList<>();
        for (File d : dirs) {
            if (d.isDirectory()) {
                list.add(d);
            }
        }
        Collections.sort(list, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        for (File d : list) {
            Task t = readTask(d);
            if (t != null) {
                tasks.add(t);
            }
        }
    }

    private Task readTask(File dir) {
        File f = new File(dir, "task.json");
        if (!f.exists()) {
            return null;
        }
        try {
            String text = readFile(f);
            JSONObject o = new JSONObject(text);
            Task t = new Task();
            t.id = o.optString("id", dir.getName());
            t.name = o.optString("name", "未命名");
            t.model = o.optString("model", "PP-OCRv6");
            t.pdf = o.optBoolean("pdf", true);
            t.totalPages = o.optInt("totalPages", 0);
            t.paused = o.optBoolean("paused", false);
            t.error = o.optString("error", "");
            t.createdAt = o.optLong("createdAt", 0L);
            t.dir = dir;
            JSONArray arr = o.optJSONArray("pages");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject po = arr.optJSONObject(i);
                    if (po == null) {
                        continue;
                    }
                    Page p = new Page();
                    p.n = po.optInt("n", i + 1);
                    p.state = po.optString("state", "new");
                    p.jobId = po.optString("jobId", "");
                    p.error = po.optString("error", "");
                    p.attempts = po.optInt("attempts", 0);
                    t.pages.add(p);
                }
            }
            if (t.pages.isEmpty() || t.totalPages <= 0) {
                return null;
            }
            for (Page p : t.pages) {
                if (!"done".equals(p.state) && !"failed".equals(p.state) && !"new".equals(p.state) && !"submitted".equals(p.state)) {
                    p.state = "new";
                }
                p.inFlight = false;
                p.notBefore = 0L;
            }
            return t;
        } catch (Exception e) {
            return null;
        }
    }

    private void saveTaskLocked(Task t) {
        if (t.deleted || t.dir == null) {
            return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("id", t.id);
            o.put("name", t.name);
            o.put("model", t.model);
            o.put("pdf", t.pdf);
            o.put("totalPages", t.totalPages);
            o.put("paused", t.paused);
            o.put("error", t.error == null ? "" : t.error);
            o.put("createdAt", t.createdAt);
            JSONArray arr = new JSONArray();
            for (Page p : t.pages) {
                JSONObject po = new JSONObject();
                po.put("n", p.n);
                po.put("state", p.state);
                po.put("jobId", p.jobId == null ? "" : p.jobId);
                po.put("error", p.error == null ? "" : p.error);
                po.put("attempts", p.attempts);
                arr.put(po);
            }
            o.put("pages", arr);
            writeAtomic(new File(t.dir, "task.json"), o.toString());
        } catch (Exception ignore) {
            // 写盘失败时保留内存状态，下次状态变化再尝试
        }
    }

    private Task findLocked(String id) {
        for (Task t : tasks) {
            if (t.id != null && t.id.equals(id)) {
                return t;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- 通知界面 / 服务

    private void dispatchChanged() {
        Listener l = listener;
        if (l != null) {
            try {
                l.onBatchChanged();
            } catch (Throwable ignore) {
            }
        }
        Notifier n = notifier;
        if (n != null) {
            long now = System.currentTimeMillis();
            if (now - lastNotify >= 600L) {
                lastNotify = now;
                try {
                    n.onNotify(summary());
                } catch (Throwable ignore) {
                }
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private void copyUri(Uri uri, File dest) throws IOException {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = app.getContentResolver().openInputStream(uri);
            if (in == null) {
                throw new IOException("无法打开所选文件");
            }
            out = new FileOutputStream(dest);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } catch (SecurityException se) {
            throw new IOException("没有读取该文件的权限，请换一个文件管理器重试");
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    private static String readFile(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            closeQuietly(in);
        }
    }

    private static void writeAtomic(File target, String text) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("无法创建目录");
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        OutputStream os = new FileOutputStream(tmp);
        try {
            os.write(bytes);
            os.flush();
        } finally {
            closeQuietly(os);
        }
        if (tmp.renameTo(target)) {
            return;
        }
        if (target.exists() && !target.delete()) {
            // 删不掉旧文件就退化为直接覆盖写
        }
        if (tmp.renameTo(target)) {
            return;
        }
        OutputStream o2 = new FileOutputStream(target);
        try {
            o2.write(bytes);
            o2.flush();
        } finally {
            closeQuietly(o2);
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignore) {
            }
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRec(c);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
