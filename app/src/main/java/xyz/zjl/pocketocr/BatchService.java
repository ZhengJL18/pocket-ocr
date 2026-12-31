package xyz.zjl.pocketocr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/**
 * 批量识别的前台服务：保证锁屏 / 切到后台时上传和轮询继续进行，并在通知栏显示总进度。
 * START_STICKY：进程被系统回收后重启时从磁盘(state.json)恢复未完成的任务继续跑。
 */
public class BatchService extends Service {

    static final String CHANNEL_ID = "batch";
    static final int NOTIF_ID = 1001;
    static final int DONE_NOTIF_ID = 1002;

    /** 从界面启动（必须在界面处于前台时调用）。失败时退化为进程内直接跑。 */
    static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, BatchService.class);
            ContextCompat.startForegroundService(ctx, i);
        } catch (Throwable t) {
            try {
                BatchEngine eng = BatchEngine.get(ctx);
                eng.kick();
            } catch (Throwable ignore) {
            }
        }
    }

    private BatchEngine engine;
    private NotificationManager nm;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean foreground = false;
    private volatile boolean channelReady = false;

    private final BatchEngine.Notifier notifier = new BatchEngine.Notifier() {
        @Override
        public void onNotify(String text) {
            if (!foreground) {
                return;
            }
            try {
                nm.notify(NOTIF_ID, buildNotification(text, false, true));
            } catch (Throwable ignore) {
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        engine = BatchEngine.get(this);
        nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!channelReady) {
            createChannel();
        }
        if (nm != null) {
            try {
                nm.cancel(DONE_NOTIF_ID);
            } catch (Throwable ignore) {
            }
        }
        if (!foreground) {
            try {
                startForeground(NOTIF_ID, buildNotification("准备批量识别…", true, true));
                foreground = true;
            } catch (Throwable t) {
                // 后台启动前台服务受限（Android 12+）时仍继续在进程内跑
                foreground = false;
            }
        }
        engine.setNotifier(notifier);
        engine.setIdleCallback(new BatchEngine.IdleCallback() {
            @Override
            public void onEngineIdle(int gen) {
                handleIdle(gen);
            }
        });
        engine.kick();
        return START_STICKY;
    }

    private void handleIdle(final int gen) {
        if (engine.isRunning()) {
            return;
        }
        final int[] counts = engine.overallCounts();
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (engine.isRunning()) {
                    return;
                }
                foreground = false;
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                } catch (Throwable ignore) {
                }
                if (counts[0] > 0) {
                    try {
                        Notification n = buildNotification("识别已结束：共完成 " + counts[0] + "/" + counts[1]
                                + " 页，点开可查看或导出 Markdown", false, false);
                        nm.notify(DONE_NOTIF_ID, n);
                    } catch (Throwable ignore) {
                    }
                }
                engine.setNotifier(null);
                engine.setIdleCallback(null);
                stopSelf();
            }
        });
    }

    @Override
    public void onDestroy() {
        foreground = false;
        if (engine != null) {
            engine.setNotifier(null);
            engine.setIdleCallback(null);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || nm == null) {
            channelReady = true;
            return;
        }
        try {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "批量识别", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("大文件批量识别的进度通知");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            channelReady = true;
        } catch (Throwable ignore) {
            channelReady = true;
        }
    }

    private Notification buildNotification(String text, boolean indeterminate, boolean ongoing) {
        Intent open = new Intent(this, BatchActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_ocr)
                .setContentTitle("掌上OCR 批量识别")
                .setContentText(text)
                .setTicker(text)
                .setOnlyAlertOnce(true)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS);
        if (indeterminate) {
            b.setProgress(0, 0, true);
        }
        return b.build();
    }
}
