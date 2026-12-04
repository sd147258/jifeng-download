package com.jifeng.download;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.database.Cursor;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;
import android.net.wifi.WifiManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/** 前台服务：按设置并行下载，完成后把文件发布到系统「下载」目录。 */
public class DownloadService extends Service {

    public static final String ACTION_ADD = "com.jifeng.ADD";
    public static final String ACTION_PAUSE = "com.jifeng.PAUSE";
    public static final String ACTION_RESUME = "com.jifeng.RESUME";
    public static final String ACTION_CANCEL = "com.jifeng.CANCEL";
    public static final String ACTION_SYNC = "com.jifeng.SYNC";
    public static final String ACTION_DELETE = "com.jifeng.DELETE";
    public static final String ACTION_BATCH_DELETE = "com.jifeng.BATCH_DELETE";
    public static final String ACTION_BATCH_PAUSE = "com.jifeng.BATCH_PAUSE";
    public static final String ACTION_BATCH_RESUME = "com.jifeng.BATCH_RESUME";
    public static final String ACTION_PRIORITIZE = "com.jifeng.PRIORITIZE";
    public static final String ACTION_DEQUEUE = "com.jifeng.DEQUEUE";
    public static final String ACTION_RETRY_FAILED = "com.jifeng.RETRY_FAILED";
    public static final String ACTION_PAUSE_ALL = "com.jifeng.PAUSE_ALL";
    public static final String ACTION_RESUME_ALL = "com.jifeng.RESUME_ALL";
    public static final String ACTION_CLEAR_DONE = "com.jifeng.CLEAR_DONE";
    public static final String ACTION_LIMIT = "com.jifeng.LIMIT";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_ID = "id";
    public static final String EXTRA_IDS = "ids";
    public static final String EXTRA_FILE = "with_file";
    public static final String EXTRA_REFERER = "referer";
    public static final String EXTRA_COOKIE = "cookie";
    public static final String EXTRA_UA = "ua";
    public static final String EXTRA_LIMIT_KB = "limit_kb";

    /** 删除失败的中文原因，供界面在刷新时取走提示。 */
    private static final ArrayList<String> deleteFailures = new ArrayList<>();

    public static List<String> drainDeleteFailures() {
        synchronized (deleteFailures) {
            ArrayList<String> out = new ArrayList<>(deleteFailures);
            deleteFailures.clear();
            return out;
        }
    }

    private static final String CHANNEL = "jifeng_downloads";
    private static final String CHANNEL_DONE = "jifeng_done";
    private static final int NOTIF_ID = 1001;
    private static final int DEFAULT_PARALLEL = 2;
    private static volatile int maxParallel = DEFAULT_PARALLEL;
    /** 网络类失败后自动重试次数，0 表示关闭。 */
    private static volatile int autoRetryTimes;
    /** 仅 Wi-Fi / 以太网下载；移动网络下自动暂停在跑任务并等待。 */
    private static volatile boolean onlyWifi;
    /** 当前是否因为“等 Wi-Fi”而停住，通知栏给用户明确原因。 */
    private static volatile boolean waitingWifi;
    private static final Object LOCK = new Object();
    private static DownloadService instance;
    private int lastStartId = -1;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback netCb;
    /** 因为断网被自动暂停的任务 id，网回来后自动续传。 */
    private final ArrayList<String> netPaused = new ArrayList<>();
    /** 定时下载/闲时计划：只在每天这个窗口内跑任务。 */
    private static volatile boolean scheduleOn;
    private static volatile int scheduleStartMin = 0;
    private static volatile int scheduleEndMin = 7 * 60;
    /** 当前是否因为不在定时窗口而停住，通知栏给用户明确原因。 */
    private static volatile boolean waitingSchedule;
    /** 因为定时窗口结束被自动暂停的任务 id，回到窗口内自动续传。 */
    private final ArrayList<String> schedulePaused = new ArrayList<>();

    private DownloadEngine engine;
    private final ArrayList<DownloadEngine.Task> tasks = new ArrayList<>();
    private final ArrayList<DownloadEngine.Task> running = new ArrayList<>();
    /** 已点“继续”但并发位已满，等待空闲位后直接调用 engine.resume，保住断点。 */
    private final ArrayList<DownloadEngine.Task> resumeQueue = new ArrayList<>();
    private Handler main;
    private long lastNotify;
    /** 正在保存成品（相册/云匣）的任务数；保存期间不能停服务，否则大文件发布会被系统掐断。 */
    private int publishing = 0;
    /** 下载期间持有 CPU / Wi-Fi 锁，避免锁屏后 Doze 把网络和线程挂起，表现成“0 B/s 不动”。 */
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    /** 当前允许同时下载的任务数（1–4），设置保存后立即生效。 */
    public static int maxParallel() {
        return maxParallel;
    }

    private void loadSettings() {
        try {
            int p = getSharedPreferences("cfg", MODE_PRIVATE).getInt("parallel", DEFAULT_PARALLEL);
            maxParallel = Math.max(1, Math.min(4, p));
            autoRetryTimes = Math.max(0, Math.min(3,
                    getSharedPreferences("cfg", MODE_PRIVATE).getInt("autoRetry", 1)));
            DownloadEngine.speedLimit =
                    getSharedPreferences("cfg", MODE_PRIVATE).getLong("speedKb", 0) * 1024L;
            boolean wifi = getSharedPreferences("cfg", MODE_PRIVATE)
                    .getBoolean("wifiOnly", false);
            boolean oldWifi = onlyWifi;
            onlyWifi = wifi;
            if (oldWifi != wifi) {
                if (!onlyWifi) main.post(netUpCheck);
                else if (!networkAllowed()) main.post(netDownCheck);
            }
            android.content.SharedPreferences cfg = getSharedPreferences("cfg", MODE_PRIVATE);
            boolean sch = cfg.getBoolean("scheduleOn", false);
            int schStart = parseClock(cfg.getString("scheduleStart", "00:00"));
            int schEnd = parseClock(cfg.getString("scheduleEnd", "07:00"));
            if (schStart < 0 || schEnd < 0) {
                sch = false;
                schStart = 0;
                schEnd = 7 * 60;
            }
            scheduleOn = sch;
            scheduleStartMin = schStart;
            scheduleEndMin = schEnd;
            // 设置保存后无论开关是否变化都重新检查一次，时间改了也能立即收敛。
            main.post(new Runnable() {
                public void run() {
                    scheduleCheck();
                }
            });
            int seg = segmentCap();
            synchronized (LOCK) {
                for (DownloadEngine.Task t : tasks) {
                    if (!"bt".equals(t.kind)) t.segmentsCount = seg;
                }
            }
        } catch (Exception ignored) {
            maxParallel = DEFAULT_PARALLEL;
        }
    }

    /** 当前网络是否符合“仅 Wi-Fi/以太网”的数据策略。 */
    private boolean networkAllowed() {
        if (!onlyWifi) return true;
        try {
            if (cm == null) {
                cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            }
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        } catch (Throwable e) {
            return false;
        }
    }

    /** HH:mm -> 当天分钟数；格式不对返回 -1。 */
    private static int parseClock(String s) {
        if (s == null) return -1;
        String v = s.trim();
        int colon = v.indexOf(':');
        if (colon <= 0) return -1;
        try {
            int h = Integer.parseInt(v.substring(0, colon).trim());
            int m = Integer.parseInt(v.substring(colon + 1).trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return -1;
            return h * 60 + m;
        } catch (Exception e) {
            return -1;
        }
    }

    private static String clockText(int minutes) {
        int m = Math.max(0, Math.min(24 * 60 - 1, minutes));
        return String.format(java.util.Locale.US, "%02d:%02d", m / 60, m % 60);
    }

    /** 当前是否在定时下载窗口内；开始=结束表示全天。 */
    private boolean scheduleAllowed() {
        if (!scheduleOn) return true;
        int s = scheduleStartMin;
        int e = scheduleEndMin;
        if (s == e) return true;
        java.util.Calendar c = java.util.Calendar.getInstance();
        int now = c.get(java.util.Calendar.HOUR_OF_DAY) * 60
                + c.get(java.util.Calendar.MINUTE);
        if (s < e) return now >= s && now < e;
        // 跨午夜，例如 23:00–07:00
        return now >= s || now < e;
    }

    private String scheduleWindowText() {
        return clockText(scheduleStartMin) + "–" + clockText(scheduleEndMin);
    }

    /**
     * 极速模式默认开启：单文件 16 段并发，把支持 Range 的源站带宽尽量跑满。
     * 用户手动关掉后退回自定义 1–16 段。
     */
    private int segmentCap() {
        android.content.SharedPreferences cfg = getSharedPreferences("cfg", MODE_PRIVATE);
        if (cfg.getBoolean("fastMode", true)) return 16;
        return Math.max(1, Math.min(16, cfg.getInt("segments", 8)));
    }

    /** 下载期间保 CPU + Wi-Fi 常亮；任务全部停下就释放，避免无谓耗电。 */
    private void keepAwake(boolean on) {
        try {
            if (on) {
                if (wakeLock == null) {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    if (pm != null) {
                        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jifeng:download");
                        wakeLock.setReferenceCounted(false);
                    }
                }
                if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
                if (wifiLock == null) {
                    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                    if (wm != null) {
                        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "jifeng:download");
                        wifiLock.setReferenceCounted(false);
                    }
                }
                if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
            } else {
                if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
                if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    public static List<DownloadEngine.Task> snapshot() {
        DownloadService s = instance;
        if (s == null) return new ArrayList<>();
        synchronized (LOCK) {
            return new ArrayList<>(s.tasks);
        }
    }

    /**
     * 分析报告用：服务在跑就取内存快照，服务没起就从 downloads 目录的
     * .jfstate 记录恢复一份历史。只做只读统计，不会触发下载。
     */
    public static List<DownloadEngine.Task> historySnapshot(Context context) {
        List<DownloadEngine.Task> live = snapshot();
        if (!live.isEmpty()) return live;
        try {
            File dir = context.getExternalFilesDir("downloads");
            if (dir == null) dir = new File(context.getFilesDir(), "downloads");
            DownloadEngine engine = new DownloadEngine(dir, null);
            List<DownloadEngine.Task> loaded = engine.loadAll();
            return loaded == null ? new ArrayList<>() : loaded;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** 任务在等待队列中的位次（1 开始，0 表示不在排队）。 */
    public static int queuePosition(DownloadEngine.Task t) {
        DownloadService s = instance;
        if (s == null || t == null) return 0;
        synchronized (LOCK) {
            int n = 1;
            for (DownloadEngine.Task q : s.resumeQueue) {
                if (!s.tasks.contains(q)) continue;
                if (q == t) return n;
                if (q.queued) n++;
            }
            for (DownloadEngine.Task x : s.tasks) {
                if (!"pending".equals(x.status)) continue;
                if (x == t) return n;
                n++;
            }
            return 0;
        }
    }

    public static boolean alive() {
        return instance != null;
    }

    /** 界面用：该任务是否正被定时窗口挡住。 */
    public static boolean scheduleHeld(DownloadEngine.Task t) {
        DownloadService s = instance;
        if (s == null || t == null) return false;
        synchronized (LOCK) {
            return waitingSchedule && (("pending".equals(t.status) || t.queued)
                    || s.schedulePaused.contains(t.id));
        }
    }

    public static String scheduleWindow() {
        return clockText(scheduleStartMin) + "–" + clockText(scheduleEndMin);
    }

    public IBinder onBind(Intent intent) {
        return null;
    }

    public void onCreate() {
        super.onCreate();
        instance = this;
        main = new Handler(Looper.getMainLooper());
        // 必须先把通知通道建好：Android 8+ 上如果带着不存在的 channel 调
        // startForeground()，系统会直接判为 bad notification 并杀掉服务。
        createChannel();
        // 网络监听也放在恢复任务之前，避免首批任务在断网状态下空转重试。
        setupNetworkWatch();
        loadSettings();
        File dir = getExternalFilesDir("downloads");
        if (dir == null) dir = new File(getFilesDir(), "downloads");
        engine = new DownloadEngine(dir, new DownloadEngine.Callback() {
            public void onUpdate(DownloadEngine.Task t) {
                long now = System.currentTimeMillis();
                if (now - lastNotify > 700 || "done".equals(t.status) || "error".equals(t.status)) {
                    lastNotify = now;
                    updateNotification(t);
                }
            }

            public void onFinished(final DownloadEngine.Task t) {
                main.post(new Runnable() {
                    public void run() {
                        handleFinished(t);
                    }
                });
            }
        });
        List<DownloadEngine.Task> loaded = engine.loadAll();
        int segLimit = segmentCap();
        synchronized (LOCK) {
            for (DownloadEngine.Task t : loaded) {
                if (!"bt".equals(t.kind)) t.segmentsCount = segLimit;
                tasks.add(t);
                // 被强杀中断的任务：落盘状态仍为 running，重启后自动续传；
                // 用户主动暂停的任务状态为 paused，保持暂停等用户点继续。
                // 但恢复数量必须受“同时下载任务”上限约束，不能一开机就把 N 条全拉起来。
                if ("running".equals(t.status)) {
                    if (!scheduleAllowed()) {
                        // 重启时已经出了定时窗口：先保留断点，等窗口回来。
                        t.status = "paused";
                        schedulePaused.add(t.id);
                    } else if (!networkAllowed()) {
                        t.status = "paused";
                        netPaused.add(t.id);
                    } else if (running.size() < maxParallel) {
                        engine.resume(t);
                        running.add(t);
                    } else {
                        t.status = "paused";
                        t.queued = true;
                        resumeQueue.add(t);
                    }
                }
            }
        }
        if (!tasks.isEmpty()) pump();
        main.removeCallbacks(scheduleTick);
        main.postDelayed(scheduleTick, 30 * 1000);
    }

    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        if (intent == null) {
            pump();
            // 进程被系统回收后让服务有机会带着最近任务重新起来；pump 会按并发上限续传。
            return START_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_ADD.equals(action)) {
            String url = intent.getStringExtra(EXTRA_URL);
            if (url != null && url.length() > 0) {
                String referer = intent.getStringExtra(EXTRA_REFERER);
                String cookie = intent.getStringExtra(EXTRA_COOKIE);
                String ua = intent.getStringExtra(EXTRA_UA);
                String title = intent.getStringExtra(EXTRA_NAME);
                addTask(url, referer == null ? "" : referer, cookie == null ? "" : cookie,
                        ua == null ? "" : ua, title == null ? "" : title);
            }
        } else if (ACTION_PAUSE.equals(action)) {
            DownloadEngine.Task t = find(intent.getStringExtra(EXTRA_ID));
            if (t != null) {
                engine.pause(t);
                // 用户主动暂停后，不能再被定时窗口自动拉起。
                if (t.id != null) schedulePaused.remove(t.id);
                updateNotification(t);
                pump();
            }
        } else if (ACTION_RESUME.equals(action)) {
            DownloadEngine.Task t = find(intent.getStringExtra(EXTRA_ID));
            if (t != null) {
                resumeDirect(t);
                pump();
            }
        } else if (ACTION_DEQUEUE.equals(action)) {
            DownloadEngine.Task t = find(intent.getStringExtra(EXTRA_ID));
            if (t != null) {
                synchronized (LOCK) {
                    resumeQueue.remove(t);
                    t.queued = false;
                }
                updateNotification(t);
                pump();
            }
        } else if (ACTION_PRIORITIZE.equals(action)) {
            DownloadEngine.Task t = find(intent.getStringExtra(EXTRA_ID));
            if (t != null) prioritize(t);
        } else if (ACTION_RETRY_FAILED.equals(action)) {
            ArrayList<DownloadEngine.Task> copy;
            synchronized (LOCK) {
                copy = new ArrayList<>(tasks);
            }
            for (DownloadEngine.Task t : copy) {
                if ("error".equals(t.status)) resumeDirect(t);
            }
            pump();
        } else if (ACTION_SYNC.equals(action)) {
            loadSettings();
            pump();
        } else if (ACTION_LIMIT.equals(action)) {
            DownloadEngine.Task t = find(intent.getStringExtra(EXTRA_ID));
            if (t != null) {
                long kb = intent.getLongExtra(EXTRA_LIMIT_KB, 0);
                t.limit = Math.max(0, kb) * 1024L;
                try {
                    engine.save(t);
                } catch (Exception ignored) {
                }
                updateNotification(t);
                pump();
            }
        } else if (ACTION_PAUSE_ALL.equals(action)) {
            pauseAll();
        } else if (ACTION_RESUME_ALL.equals(action)) {
            resumeAll();
        } else if (ACTION_CLEAR_DONE.equals(action)) {
            clearDone();
        } else if (ACTION_CANCEL.equals(action)) {
            DownloadEngine.Task t = find(intent.getStringExtra(EXTRA_ID));
            if (t != null) {
                engine.cancel(t);
                synchronized (LOCK) {
                    resumeQueue.remove(t);
                    t.queued = false;
                    tasks.remove(t);
                    running.remove(t);
                }
                pump();
            }
        } else if (ACTION_DELETE.equals(action)) {
            DownloadEngine.Task t = find(intent.getStringExtra(EXTRA_ID));
            if (t != null) {
                boolean withFile = intent.getBooleanExtra(EXTRA_FILE, false);
                String reason = deleteTask(t, withFile);
                if (reason != null) {
                    synchronized (deleteFailures) {
                        deleteFailures.add(reason);
                    }
                }
                pump();
            }
        } else if (ACTION_BATCH_PAUSE.equals(action)) {
            ArrayList<String> ids = intent.getStringArrayListExtra(EXTRA_IDS);
            if (ids != null) {
                for (String id : ids) {
                    DownloadEngine.Task t = find(id);
                    if (t != null) {
                        engine.pause(t);
                        if (t.id != null) schedulePaused.remove(t.id);
                        updateNotification(t);
                    }
                }
                pump();
            }
        } else if (ACTION_BATCH_RESUME.equals(action)) {
            ArrayList<String> ids = intent.getStringArrayListExtra(EXTRA_IDS);
            if (ids != null) {
                for (String id : ids) {
                    DownloadEngine.Task t = find(id);
                    if (t != null && ("paused".equals(t.status) || "error".equals(t.status))) {
                        resumeDirect(t);
                    }
                }
                pump();
            }
        } else if (ACTION_BATCH_DELETE.equals(action)) {
            ArrayList<String> ids = intent.getStringArrayListExtra(EXTRA_IDS);
            boolean withFile = intent.getBooleanExtra(EXTRA_FILE, true);
            if (ids != null) {
                for (String id : ids) {
                    DownloadEngine.Task t = find(id);
                    if (t != null) {
                        String reason = deleteTask(t, withFile);
                        if (reason != null) {
                            synchronized (deleteFailures) {
                                deleteFailures.add(reason);
                            }
                        }
                    }
                }
                pump();
            }
        }
        // 正在跑下载时保持 sticky；任务全部结束时会走 stopSelfResult 正常停掉。
        return START_STICKY;
    }

    /** 任务是否属于“成品已下载完，但保存到相册/云匣失败”，可直接重试发布。 */
    private boolean isPublishRetry(DownloadEngine.Task t) {
        if (t == null || !"error".equals(t.status)) return false;
        String msg = t.error == null ? "" : t.error;
        if (!msg.startsWith("保存成品失败") && !msg.startsWith("成品已下载但尚未保存")) return false;
        File f = t.file();
        return f.exists() && (f.isDirectory() || f.length() > 0);
    }

    /** 恢复任务：有空闲位就直接续传，否则进入等待队列，保住断点且不顶穿并发上限。 */
    private void resumeDirect(DownloadEngine.Task t) {
        t.autoRetryPending = false;
        // 不在定时窗口内点时“继续”，不能真的跑流量：放回等待队列，窗口到了自动开始。
        if (scheduleOn && !scheduleAllowed()) {
            synchronized (LOCK) {
                t.status = "paused";
                t.error = "";
                t.queued = true;
                if (!resumeQueue.contains(t)) resumeQueue.add(t);
                if (t.id != null && !schedulePaused.contains(t.id)) schedulePaused.add(t.id);
            }
            updateNotification(t);
            pump();
            return;
        }
        // 成品已经下载完、只是保存到相册/云匣失败：直接重试发布，绝不重新下载。
        if (isPublishRetry(t)) {
            t.status = "preparing";
            t.error = "";
            publishAsync(t);
            return;
        }
        t.error = "";
        boolean direct;
        synchronized (LOCK) {
            // 失败/暂停的任务可能还占着 running 名额，先释放自己的位置再判断，
            // 否则点「重试」会被误判成没空位、只排队不真正启动。
            if ("error".equals(t.status) || "paused".equals(t.status)) {
                running.remove(t);
            }
            direct = running.size() < maxParallel;
            if (direct) {
                t.queued = false;
                resumeQueue.remove(t);
                if (!running.contains(t)) running.add(t);
            } else {
                t.queued = true;
                if (!resumeQueue.contains(t)) resumeQueue.add(t);
            }
        }
        if (!direct) return;
        try {
            startForeground(NOTIF_ID, buildNotification(t, true));
        } catch (Throwable ignored) {
        }
        engine.resume(t);
        updateNotification(t);
    }

    /** 置顶排队：下一个空闲下载位优先给它；已暂停/出错的会同时请求继续。 */
    private void prioritize(DownloadEngine.Task t) {
        synchronized (LOCK) {
            tasks.remove(t);
            tasks.add(0, t);
            resumeQueue.remove(t);
            if ("paused".equals(t.status) || "error".equals(t.status)) {
                t.queued = true;
                resumeQueue.add(0, t);
            }
        }
        pump();
        updateNotification(t);
    }

    /** 一键暂停所有正在跑和排队中的任务，已暂停的保持不变。 */
    private void pauseAll() {
        ArrayList<DownloadEngine.Task> copy;
        synchronized (LOCK) {
            for (DownloadEngine.Task q : resumeQueue) q.queued = false;
            resumeQueue.clear();
            copy = new ArrayList<>(tasks);
            // 用户点「全部暂停」是明确停掉所有任务，等待定时的任务也不能在窗口到了自动复活。
            for (DownloadEngine.Task t : copy) {
                if (t.id != null) schedulePaused.remove(t.id);
            }
        }
        for (DownloadEngine.Task t : copy) {
            if ("running".equals(t.status) || "preparing".equals(t.status)
                    || "pending".equals(t.status)) {
                engine.pause(t);
                if (t.id != null) schedulePaused.remove(t.id);
                updateNotification(t);
            }
        }
        pump();
    }

    /** 一键继续所有暂停或出错的任务。 */
    private void resumeAll() {
        ArrayList<DownloadEngine.Task> copy;
        synchronized (LOCK) {
            copy = new ArrayList<>(tasks);
        }
        for (DownloadEngine.Task t : copy) {
            if ("paused".equals(t.status) || "error".equals(t.status)) {
                resumeDirect(t);
            }
        }
        pump();
    }

    /** 清理已完成记录，保留已经发布到「下载/云匣」的成品文件。 */
    private void clearDone() {
        ArrayList<DownloadEngine.Task> done = new ArrayList<>();
        synchronized (LOCK) {
            for (DownloadEngine.Task t : tasks) {
                if ("done".equals(t.status)) done.add(t);
            }
        }
        for (DownloadEngine.Task t : done) {
            String reason = deleteTask(t, false);
            if (reason != null) {
                synchronized (deleteFailures) {
                    deleteFailures.add(reason);
                }
            }
        }
        pump();
    }

    /**
     * 删除一个任务：停引擎、清发布文件（按 URI 删并回查确认）、清私有临时/状态文件、
     * 从列表移除。返回非空中文原因表示有文件没删干净；全部清理成功返回 null。
     */
    private String deleteTask(DownloadEngine.Task t, boolean withFile) {
        engine.cancel(t);
        if (t.id != null) schedulePaused.remove(t.id);
        String reason = null;
        if (withFile) {
            reason = removeSavedFile(t);
        }
        try {
            File artifact = t.file();
            if (artifact.isDirectory()) deleteRecursive(artifact);
            else artifact.delete();
        } catch (Exception ignored) {
        }
        try {
            t.stateFile().delete();
            t.stateBackup().delete();
        } catch (Exception ignored) {
        }
        cleanupTempSiblings(t);
        synchronized (LOCK) {
            resumeQueue.remove(t);
            t.queued = false;
            tasks.remove(t);
            running.remove(t);
        }
        return reason;
    }

    /** 优先按 MediaStore URI 删，删完回查确认真的没了；失败再按路径删。 */
    private String removeSavedFile(DownloadEngine.Task t) {
        String name = t.filename == null ? "" : t.filename;
        if (t.publicUri != null && t.publicUri.startsWith("folder:")) {
            return removeSavedFolder(name);
        }
        if (t.publicUri != null && t.publicUri.startsWith("cloudbox:")) {
            try {
                String rel = t.publicUri.substring("cloudbox:".length());
                Uri del = Uri.parse("content://com.yunxia.cloudbox.import/import").buildUpon()
                        .appendQueryParameter("rel", rel)
                        .build();
                int n = getContentResolver().delete(del, null, null);
                return n > 0 ? null : ("云匣里的「" + name + "」未能删除，可到云匣里手动删除。");
            } catch (Exception e) {
                return "删除云匣里的「" + name + "」失败：" + DownloadEngine.friendly(e);
            }
        }
        if (t.publicUri != null && t.publicUri.length() > 0) {
            Uri uri = Uri.parse(t.publicUri);
            try {
                getContentResolver().delete(uri, null, null);
                if (mediaStorePresent(uri)) {
                    return "系统下载目录里的「" + name + "」未能删除（文件可能被占用），可到文件管理手动删除。";
                }
                return null;
            } catch (Exception e) {
                return "删除「" + name + "」失败：" + DownloadEngine.friendly(e);
            }
        }
        try {
            java.io.File f = new java.io.File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "疾风下载/" + name);
            if (f.exists() && !f.delete() && f.exists()) {
                return "下载目录里的「" + name + "」未能删除（文件可能被占用），可到文件管理手动删除。";
            }
        } catch (Exception e) {
            return "删除「" + name + "」失败：" + DownloadEngine.friendly(e);
        }
        return null;
    }

    /** 删掉一个磁力种子目录：MediaStore 里按相对目录前缀删，老系统直接删文件。 */
    private String removeSavedFolder(String name) {
        String rel = Environment.DIRECTORY_DOWNLOADS + "/疾风下载/" + name;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?", new String[]{rel + "%"});
                return null;
            } catch (Exception e) {
                return "删除「" + name + "」目录失败：" + DownloadEngine.friendly(e);
            }
        }
        try {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "疾风下载/" + name);
            deleteRecursive(dir);
            return dir.exists() ? ("下载目录里的「" + name + "」没能删干净，可到文件管理手动删除。") : null;
        } catch (Exception e) {
            return "删除「" + name + "」目录失败：" + DownloadEngine.friendly(e);
        }
    }

    /** 回查 MediaStore：该 URI 是否仍有记录。查询异常按「仍在」处理，避免误报已删。 */
    private boolean mediaStorePresent(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns._ID}, null, null, null);
            return c != null && c.getCount() > 0;
        } catch (Exception e) {
            return true;
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 清掉同一任务可能残留的分片临时件、转封装中间件与状态文件。 */
    private void cleanupTempSiblings(DownloadEngine.Task t) {
        try {
            File dir = t.file().getParentFile();
            if (dir == null || !dir.exists()) return;
            String stem = t.filename;
            int dot = stem.lastIndexOf('.');
            if (dot > 0) stem = stem.substring(0, dot);
            File[] kids = dir.listFiles();
            if (kids == null) return;
            for (File f : kids) {
                String n = f.getName();
                if (!n.startsWith(stem)) continue;
                if (n.endsWith(".jfstate") || n.endsWith(".jfstate.bak")
                        || n.endsWith(".part") || n.endsWith(".norm.mp4")
                        || n.endsWith(".ts")) {
                    f.delete();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private DownloadEngine.Task find(String id) {
        if (id == null) return null;
        synchronized (LOCK) {
            for (DownloadEngine.Task t : tasks) {
                if (id.equals(t.id)) return t;
            }
        }
        return null;
    }

    private void addTask(String url, String referer, String cookie) {
        addTask(url, referer, cookie, "");
    }

    private void addTask(String url, String referer, String cookie, String ua) {
        addTask(url, referer, cookie, ua, "");
    }

    private void addTask(String url, String referer, String cookie, String ua, String title) {
        String seedName = null;
        if (Magnet.looksLike(url)) {
            Magnet m = Magnet.parse(url);
            if (m != null && m.name.length() > 0) seedName = m.name;
        }
        DownloadEngine.Task t = engine.addWithTitle(url, title, referer, cookie, ua);
        if (Magnet.looksLike(url)) {
            t.kind = "bt";
            t.filename = seedName == null ? "" : BtDownloader.clean(seedName);
            t.segmentsCount = 1;
        }
        t.segmentsCount = "bt".equals(t.kind) ? 1 : segmentCap();
        synchronized (LOCK) {
            // 追加到队尾：先加的任务先获得空闲下载位，避免后来的链接不断插队。
            tasks.add(t);
        }
        pump();
    }

    /** 定时窗口结束时暂停正在跑/解析的任务，保留断点，窗口回来再自动续传。 */
    private void pauseForSchedule() {
        ArrayList<DownloadEngine.Task> copy;
        synchronized (LOCK) {
            copy = new ArrayList<>(running);
            for (DownloadEngine.Task t : copy) {
                if (t.id != null && !schedulePaused.contains(t.id)) schedulePaused.add(t.id);
            }
        }
        for (DownloadEngine.Task t : copy) {
            engine.pause(t);
            updateNotification(t);
        }
        synchronized (LOCK) {
            running.removeAll(copy);
        }
    }

    /** 回到定时窗口后，把因窗口结束而暂停的任务重新送入队列。 */
    private void resumeSchedulePaused() {
        ArrayList<String> ids;
        synchronized (LOCK) {
            ids = new ArrayList<>(schedulePaused);
            schedulePaused.clear();
        }
        for (String id : ids) {
            DownloadEngine.Task t = find(id);
            if (t != null && "paused".equals(t.status) && !t.queued) resumeDirect(t);
        }
    }

    /** 每 30 秒检查一次窗口边界；系统时间/设置改变也能在一个 tick 内收敛。 */
    private void scheduleCheck() {
        if (!scheduleOn) {
            waitingSchedule = false;
            if (!schedulePaused.isEmpty()) resumeSchedulePaused();
            pump();
            return;
        }
        if (scheduleAllowed()) {
            waitingSchedule = false;
            if (!schedulePaused.isEmpty()) resumeSchedulePaused();
            pump();
        } else {
            pump();
        }
    }

    private final Runnable scheduleTick = new Runnable() {
        public void run() {
            try {
                scheduleCheck();
            } catch (Throwable ignored) {
            }
            main.postDelayed(this, 30 * 1000);
        }
    };

    private void pump() {
        if (scheduleOn && !scheduleAllowed()) {
            pauseForSchedule();
            synchronized (LOCK) {
                waitingSchedule = true;
                waitingWifi = false;
                DownloadEngine.Task wait = null;
                for (DownloadEngine.Task t : tasks) {
                    if ("pending".equals(t.status) || t.queued) {
                        wait = t;
                        break;
                    }
                }
                if (wait == null) {
                    for (DownloadEngine.Task t : tasks) {
                        if (schedulePaused.contains(t.id)) {
                            wait = t;
                            break;
                        }
                    }
                }
                if (wait != null) {
                    try {
                        startForeground(NOTIF_ID, buildNotification(wait, true));
                    } catch (Throwable ignored) {
                    }
                    keepAwake(false);
                    return;
                }
                keepAwake(false);
                try {
                    stopForeground(true);
                } catch (Exception ignored) {
                }
            }
            return;
        }
        waitingSchedule = false;
        synchronized (LOCK) {
            if (!networkAllowed()) {
                waitingWifi = true;
                DownloadEngine.Task wait = null;
                for (DownloadEngine.Task t : tasks) {
                    if ("pending".equals(t.status) || t.queued) {
                        wait = t;
                        break;
                    }
                }
                // 没有待开始任务，但有被网络策略暂停的任务时，仍保持前台服务，
                // 否则系统可能在等 Wi-Fi 期间回收服务，网络恢复后就没人续传了。
                if (wait == null) {
                    for (DownloadEngine.Task t : tasks) {
                        if (netPaused.contains(t.id)) {
                            wait = t;
                            break;
                        }
                    }
                }
                if (wait != null) {
                    try {
                        startForeground(NOTIF_ID, buildNotification(wait, true));
                    } catch (Throwable ignored) {
                    }
                    keepAwake(false);
                    return;
                }
                waitingWifi = false;
                keepAwake(false);
                try {
                    stopForeground(true);
                } catch (Exception ignored) {
                }
                return;
            }
            waitingWifi = false;
            for (int i = running.size() - 1; i >= 0; i--) {
                DownloadEngine.Task rt = running.get(i);
                if (!"running".equals(rt.status) && !"preparing".equals(rt.status)) {
                    running.remove(i);
                }
            }
            int limit = maxParallel;
            while (running.size() < limit && !resumeQueue.isEmpty()) {
                DownloadEngine.Task q = resumeQueue.remove(0);
                q.queued = false;
                if (!"paused".equals(q.status) && !"error".equals(q.status)) continue;
                if (!tasks.contains(q)) continue;
                running.add(q);
                startForeground(NOTIF_ID, buildNotification(q, true));
                engine.resume(q);
            }
            for (DownloadEngine.Task t : tasks) {
                if (running.size() >= limit) break;
                if ("pending".equals(t.status)) {
                    running.add(t);
                    startForeground(NOTIF_ID, buildNotification(t, true));
                    engine.start(t);
                }
            }
        }
        synchronized (LOCK) {
            // 只按“是否还有下载动作”决定前台通知和唤醒锁；历史任务仍留在 tasks 里，
            // 供界面展示，不能因为全部完成就把服务停掉（否则列表会变空）。
            boolean active = !running.isEmpty() || !resumeQueue.isEmpty() || publishing > 0;
            if (!active) {
                keepAwake(false);
                try {
                    stopForeground(true);
                } catch (Exception ignored) {
                }
            } else {
                keepAwake(true);
            }
            if (tasks.isEmpty() && lastStartId >= 0) stopSelfResult(lastStartId);
        }
    }

    private void handleFinished(DownloadEngine.Task t) {
        android.util.Log.i("JfRetry", "handleFinished status=" + t.status
                + " auto=" + autoRetryTimes + " count=" + t.autoRetryCount
                + " pending=" + t.autoRetryPending + " err=" + t.error);
        synchronized (LOCK) {
            running.remove(t);
        }
        if ("done".equals(t.status)) {
            publishAsync(t);
            // 发布（拷贝到相册/云匣）可能很慢；下载名额已经释放，先让排队任务跑起来，
            // 不要等发布线程结束才启动下一条。
            pump();
            return;
        }
        if ("error".equals(t.status)) {
            notifyResult(t, false);
            scheduleAutoRetry(t);
        }
        if ("canceled".equals(t.status)) {
            synchronized (LOCK) {
                tasks.remove(t);
            }
        }
        pump();
    }

    /** 网络类失败自动再试；403/404/410、格式错误和成品发布失败不重试。 */
    private void scheduleAutoRetry(final DownloadEngine.Task t) {
        android.util.Log.i("JfRetry", "handle error auto=" + autoRetryTimes
                + " count=" + t.autoRetryCount + " pending=" + t.autoRetryPending
                + " err=" + t.error);
        if (autoRetryTimes <= 0 || t.autoRetryPending
                || t.autoRetryCount >= autoRetryTimes) return;
        String e = t.error == null ? "" : t.error;
        if (e.contains("404") || e.contains("403") || e.contains("410")
                || e.contains("链接不存在") || e.contains("永久失效")
                || e.contains("保存成品失败") || e.contains("尚未保存")
                || e.contains("格式") || e.contains("不支持")
                || e.contains("没有可用") || e.contains("已取消")) return;
        t.autoRetryPending = true;
        final int attempt = t.autoRetryCount + 1;
        android.util.Log.i("JfRetry", "schedule attempt=" + attempt);
        main.postDelayed(new Runnable() {
            public void run() {
                android.util.Log.i("JfRetry", "fire status=" + t.status
                        + " count=" + t.autoRetryCount);
                t.autoRetryPending = false;
                if (!"error".equals(t.status)) return;
                t.autoRetryCount = attempt;
                t.error = "";
                resumeDirect(t);
                pump();
            }
        }, 8000L * attempt);
    }

    private void publishAsync(final DownloadEngine.Task t) {
        synchronized (LOCK) {
            publishing++;
        }
        new Thread(new Runnable() {
            public void run() {
                String uri = "";
                try {
                    uri = publish(t);
                } catch (Exception e) {
                    t.error = "保存成品失败：" + DownloadEngine.friendly(e);
                    t.status = "error";
                }
                final String u = uri;
                main.post(new Runnable() {
                    public void run() {
                        t.publicUri = u;
                        if (u.length() > 0) {
                            // 发布重试前会把状态改成 preparing；保存成功后必须恢复 done，
                            // 否则卡片会停在“保存中”，重启后也不在已完成列表里。
                            t.status = "done";
                            t.error = "";
                            t.autoRetryCount = 0;
                            t.autoRetryPending = false;
                            // 成品已进了系统下载目录（临时件由 publish 自己删干净），
                            // 这里保留一条「已完成」状态，重启 App 后历史记录还在。
                            t.finishedAt = System.currentTimeMillis();
                            try {
                                engine.save(t);
                            } catch (Exception ignored) {
                            }
                            try {
                                engine.pruneDone(60);
                            } catch (Exception ignored) {
                            }
                        } else {
                            // 保存失败也要落盘：成品还留在私有目录，重启后仍能点「继续」
                            // 直接重试发布，而不是重新下载一遍。
                            try {
                                engine.save(t);
                            } catch (Exception ignored) {
                            }
                        }
                        if (u.length() > 0 && getSharedPreferences("cfg", MODE_PRIVATE)
                                .getBoolean("soundOn", true)) {
                            notifyResult(t, true);
                            try {
                                android.os.Vibrator v = (android.os.Vibrator)
                                        getSystemService(Context.VIBRATOR_SERVICE);
                                if (v != null) v.vibrate(180);
                            } catch (Exception ignored) {
                            }
                        }
                        updateNotification(t);
                        synchronized (LOCK) {
                            if (publishing > 0) publishing--;
                        }
                        pump();
                    }
                });
            }
        }, "publish-" + t.id).start();
    }

    // ------------------------------------------------------------ 发布到「下载」
    /** 读 MediaStore 里这条记录的实际文件名。 */
    /** 磁力多文件种子：整个目录按原结构发布到 下载/疾风下载/<种子名>/。 */
    private String publishFolder(DownloadEngine.Task t, File src) throws IOException {
        if (cloudBoxOn()) {
            try {
                return publishFolderToCloudBox(t, src);
            } catch (IOException ce) {
                if (!isCloudProviderMissing(ce)) throw ce;
                android.util.Log.w("JfPublish", "cloud folder import unavailable, fallback", ce);
            }
        }
        ArrayList<File> all = new ArrayList<File>();
        collectFiles(src, all);
        if (all.isEmpty()) throw new IOException("种子目录里没有文件");
        String base = Environment.DIRECTORY_DOWNLOADS + "/疾风下载/" + t.filename;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver r = getContentResolver();
            for (File f : all) {
                String relPath = relativeOf(src, f);
                int cut = relPath.lastIndexOf('/');
                String dirPart = cut > 0 ? relPath.substring(0, cut) : "";
                String name = cut > 0 ? relPath.substring(cut + 1) : relPath;
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(DownloadEngine.extOfName(name)));
                v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        dirPart.length() == 0 ? base : (base + "/" + dirPart));
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IOException("系统下载目录拒绝写入");
                InputStream in = null;
                OutputStream out = null;
                try {
                    out = r.openOutputStream(uri);
                    in = new FileInputStream(f);
                    if (out == null) throw new IOException("无法写入下载目录");
                    copy(in, out);
                    out.flush();
                } finally {
                    try {
                        if (in != null) in.close();
                    } catch (Exception ignored) {
                    }
                    try {
                        if (out != null) out.close();
                    } catch (Exception ignored) {
                    }
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                r.update(uri, done, null, null);
            }
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "疾风下载/" + t.filename);
            for (File f : all) {
                File dst = new File(dir, relativeOf(src, f));
                File parent = dst.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("无法创建下载子目录");
                }
                InputStream in = null;
                OutputStream out = null;
                try {
                    in = new FileInputStream(f);
                    out = new FileOutputStream(dst);
                    copy(in, out);
                    out.flush();
                } finally {
                    try {
                        if (in != null) in.close();
                    } catch (Exception ignored) {
                    }
                    try {
                        if (out != null) out.close();
                    } catch (Exception ignored) {
                    }
                }
                MediaScannerConnection.scanFile(this, new String[]{dst.getAbsolutePath()}, null, null);
            }
        }
        deleteRecursive(src);
        return "folder:" + t.filename;
    }

    private static void collectFiles(File dir, ArrayList<File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) collectFiles(f, out);
            else out.add(f);
        }
    }

    private static String relativeOf(File root, File f) {
        String a = root.getAbsolutePath();
        String b = f.getAbsolutePath();
        if (b.startsWith(a)) {
            b = b.substring(a.length());
            if (b.startsWith(File.separator)) b = b.substring(File.separator.length());
        }
        return b.replace('\\', '/');
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }

    private Uri cloudBoxUri(String name) {
        return cloudBoxUri(name, "下载/疾风下载");
    }

    private Uri cloudBoxUri(String name, String dir) {
        return Uri.parse("content://com.yunxia.cloudbox.import/import").buildUpon()
                .appendQueryParameter("name", name)
                .appendQueryParameter("dir", dir)
                .build();
    }

    /** 是否已安装云匣，并且用户开了「下载完直接存入云匣」。 */
    private boolean cloudBoxOn() {
        if (!getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("cloudBoxOn", true)) return false;
        try {
            getPackageManager().getPackageInfo("com.yunxia.cloudbox", 0);
            ProviderInfo pi = getPackageManager().resolveContentProvider(
                    "com.yunxia.cloudbox.import", 0);
            return pi != null && pi.enabled;
        } catch (Exception e) {
            return false;
        }
    }

    /** 云匣已安装但导入接口不可用（常见于装错版本、被冻结或未启动过）。 */
    private static boolean isCloudProviderMissing(Throwable e) {
        if (e == null) return false;
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase(java.util.Locale.US);
        return m.contains("no content provider")
                || m.contains("unknown authority")
                || m.contains("unable to find provider")
                || m.contains("failed to find provider")
                || m.contains("provider not found");
    }

    /**
     * 成品直接流进云匣的 ContentProvider。云匣落到自己的私有目录，
     * 不进 MediaStore，相册/文件管理里的「下载」都看不到这份视频。
     */
    private String publishToCloudBox(DownloadEngine.Task t, File src) throws IOException {
        String token = t.id;
        Uri uri = cloudBoxUri(t.filename).buildUpon()
                .appendQueryParameter("size", String.valueOf(src.length()))
                .appendQueryParameter("token", token)
                .build();
        copyToCloudBox(uri, src);
        // 云匣可能给同名文件加 (1)，回查它实际落盘的名字，卡片/删除才对得上。
        // 新云匣会等落盘和大小校验完成后再返回 ok，避免把半成品当成成功。
        String rel = null;
        String cloudError = null;
        try {
            Bundle res = getContentResolver().call(uri, "resolve", token, null);
            if (res != null) {
                rel = res.getString("rel");
                if (!res.getBoolean("ok", rel != null)) {
                    cloudError = res.getString("error");
                }
            }
        } catch (Exception e) {
            cloudError = DownloadEngine.friendly(e);
        }
        if (rel == null || rel.length() == 0) {
            if (cloudError == null || cloudError.length() == 0) {
                cloudError = "云匣未确认保存结果";
            }
            throw new IOException(cloudError);
        }
        try {
            src.delete();
        } catch (Exception ignored) {
        }
        int cut = rel.lastIndexOf('/');
        if (cut >= 0 && cut + 1 < rel.length()) t.filename = rel.substring(cut + 1);
        return "cloudbox:" + rel;
    }

    /** 磁力多文件种子：按原目录结构逐文件写进云匣，完成后删掉私有临时目录。 */
    private String publishFolderToCloudBox(DownloadEngine.Task t, File src) throws IOException {
        ArrayList<File> all = new ArrayList<File>();
        collectFiles(src, all);
        if (all.isEmpty()) throw new IOException("种子目录里没有文件");
        String seed = FileNameUtil.clean(t.filename);
        String base = "下载/疾风下载/" + seed;
        int i = 0;
        for (File f : all) {
            String relPath = relativeOf(src, f);
            int cut = relPath.lastIndexOf('/');
            String dirPart = cut > 0 ? relPath.substring(0, cut) : "";
            String name = cut > 0 ? relPath.substring(cut + 1) : relPath;
            String dir = dirPart.length() == 0 ? base : (base + "/" + dirPart);
            String token = t.id + ":" + i++;
            Uri uri = cloudBoxUri(name, dir).buildUpon()
                    .appendQueryParameter("size", String.valueOf(f.length()))
                    .appendQueryParameter("token", token)
                    .build();
            copyToCloudBox(uri, f);
            Bundle res = getContentResolver().call(uri, "resolve", token, null);
            if (res == null || !res.getBoolean("ok", res.getString("rel") != null)
                    || res.getString("rel") == null) {
                String why = res == null ? "云匣未响应回查" : res.getString("error");
                throw new IOException("云匣未完整保存「" + name + "」"
                        + (why == null || why.length() == 0 ? "" : "：" + why));
            }
        }
        deleteRecursive(src);
        return "cloudbox:" + base;
    }

    private void copyToCloudBox(Uri uri, File src) throws IOException {
        OutputStream out = null;
        InputStream in = null;
        try {
            out = getContentResolver().openOutputStream(uri);
            if (out == null) throw new IOException("云匣未响应写入请求");
            in = new FileInputStream(src);
            copy(in, out);
            out.flush();
        } finally {
            try {
                if (in != null) in.close();
            } catch (Exception ignored) {
            }
            try {
                if (out != null) out.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String displayNameOf(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private String publish(DownloadEngine.Task t) throws IOException {
        File src = t.file();
        if (!src.exists()) throw new IOException("临时文件不存在");
        if ("bt".equals(t.kind) && t.btMulti) return publishFolder(t, src);

        // m3u8：TS 分片拼接件与 fMP4 直拼件都过一道 MediaExtractor+MediaMuxer 归一化，
        // 输出标准 MP4（fMP4 源 moov 时长为 0，分片 tfdt 携带时长，归一化后 moov 才会
        // 写入总时长，系统播放器/retriever 才能读到时长）；失败则保留原拼接件兜底。
        if ("m3u8".equals(t.kind)) {
            String base = t.filename;
            int dot = base.lastIndexOf('.');
            if (dot > 0) base = base.substring(0, dot);
            File mp4 = new File(src.getParentFile(), base + ".mp4");
            if (mp4.equals(src)) {
                mp4 = new File(src.getParentFile(), base + ".norm.mp4");
            }
            File remuxed = null;
            if (Wmv.remuxToMp4(this, src, mp4)) {
                remuxed = mp4;
            } else {
                // ffmpeg 不可用/失败时退回系统 MediaExtractor；它读不了大文件时
                // 会把半成品 mp4 删掉，原始 .ts 仍是兜底。
                if (mp4.exists()) mp4.delete();
                remuxed = AndroidM3u8Post.remuxTsToMp4(src, mp4);
            }
            if (remuxed != null) {
                logMediaInfo(remuxed, remuxed.getName());
                src.delete();
                File finalMp4 = new File(src.getParentFile(), base + ".mp4");
                if (!remuxed.equals(finalMp4)) {
                    remuxed.renameTo(finalMp4);
                    remuxed = finalMp4;
                }
                src = remuxed;
                t.filename = remuxed.getName();
                t.ext = "mp4";
                // 已经转成标准 MP4；后续保存失败重试时不要再走一遍 m3u8 转封装。
                t.kind = "file";
            } else {
                logMediaInfo(src, src.getName());
            }
        }

        // 兜底：任何路径都不允许产生 .txt / 无扩展名成品。
        String fallbackExt = t.ext;
        if (fallbackExt == null || fallbackExt.length() == 0) {
            fallbackExt = DownloadEngine.extFromContentType(t.contentType);
        }
        if (fallbackExt == null || fallbackExt.length() == 0) fallbackExt = "bin";
        t.filename = FileNameUtil.withExt(t.filename, fallbackExt, true);

        // 已安装「云匣」且开启开关：成品直接写进云匣私有空间，不落系统下载目录/相册。
        // 云匣进程被冻结/装成了没有 import provider 的版本时，不能让整条任务失败；
        // 自动退回系统下载目录，成品至少还在，重试也不会重新下载。
        if (cloudBoxOn()) {
            try {
                return publishToCloudBox(t, src);
            } catch (IOException ce) {
                if (!isCloudProviderMissing(ce)) throw ce;
                android.util.Log.w("JfPublish", "cloud import unavailable, fallback to Downloads", ce);
                t.error = "云匣导入接口不可用，已改存系统下载目录";
            }
        }

        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver r = getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, t.filename);
            v.put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(t.ext));
            v.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/疾风下载");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("系统下载目录拒绝写入");
            OutputStream out = null;
            InputStream in = null;
            try {
                out = r.openOutputStream(uri);
                in = new FileInputStream(src);
                if (out == null) throw new IOException("无法写入下载目录");
                copy(in, out);
                out.flush();
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                r.update(uri, done, null, null);
                // MediaStore 遇到同名会自动改名（big.bin -> big (1).bin），把实际名字同步回卡片，
                // 否则界面上显示的名字和下载目录里的文件对不上。
                String real = displayNameOf(uri);
                if (real != null && real.length() > 0) t.filename = real;
                try {
                    src.delete();
                } catch (Exception ignored) {
                }
                return uri.toString();
            } catch (Exception e) {
                // 写一半失败/用户取消发布会留下 IS_PENDING=1 的幽灵记录，占着名字却看不到文件；
                // 失败时把这条 MediaStore 记录删掉，成品仍留在私有目录供重试保存。
                try {
                    r.delete(uri, null, null);
                } catch (Exception ignored) {
                }
                if (e instanceof IOException) throw (IOException) e;
                throw new IOException(DownloadEngine.friendly(e));
            } finally {
                try {
                    if (in != null) in.close();
                } catch (Exception ignored) {
                }
                try {
                    if (out != null) out.close();
                } catch (Exception ignored) {
                }
            }
        }
        File dir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS);
        // API 28 及以下无法可靠创建 Download/疾风下载 子目录（高 targetSdk 会被
        // SELinux 拒绝 DIRECT I/O），改为把成品落到系统「下载」根目录，
        // 再通过 MediaStore 让 media provider 落盘。
        File dst = uniqueFile(dir, t.filename);
        t.filename = dst.getName();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DATA, dst.getAbsolutePath());
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, dst.getName());
        v.put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(t.ext));
        v.put(MediaStore.MediaColumns.SIZE, src.length());
        ContentResolver r = getContentResolver();
        Uri uri = r.insert(MediaStore.Files.getContentUri("external"), v);
        if (uri == null) throw new IOException("系统媒体库拒绝写入下载目录");
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = r.openOutputStream(uri);
            if (out == null) throw new IOException("无法写入下载目录");
            copy(in, out);
            out.flush();
            try {
                src.delete();
            } catch (Exception ignored) {
            }
            return uri.toString();
        } catch (Exception e) {
            // 失败时清掉这条半成品记录，避免下载目录里出现 0 字节或残缺文件。
            try {
                r.delete(uri, null, null);
            } catch (Exception ignored) {
            }
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException(DownloadEngine.friendly(e));
        } finally {
            try {
                if (in != null) in.close();
            } catch (Exception ignored) {
            }
            try {
                if (out != null) out.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static File uniqueFile(File dir, String name) {
        return new File(dir, FileNameUtil.unique(dir, name, null, DownloadEngine.SUFFIX));
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    /** 扩展名 -> MIME，必须与最终扩展名一致，避免 octet-stream 配 mp4。 */
    private static String mimeFor(String ext) {
        if (ext == null) ext = "";
        switch (ext) {
            case "mp4": return "video/mp4";
            case "m4a": return "audio/mp4";
            case "mov": return "video/quicktime";
            case "flv": return "video/x-flv";
            case "mp3": return "audio/mpeg";
            case "pdf": return "application/pdf";
            case "zip": return "application/zip";
            case "ts": return "video/mp2t";
            case "mkv": return "video/x-matroska";
            case "flac": return "audio/flac";
            case "rar": return "application/x-rar-compressed";
            case "7z": return "application/x-7z-compressed";
            case "ogg": return "audio/ogg";
            case "avi": return "video/x-msvideo";
            default:
                String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                return m == null ? "application/octet-stream" : m;
        }
    }

    /** 验收用：用 MediaMetadataRetriever 读取成品时长/分辨率，写入 logcat。 */
    private void logMediaInfo(File f, String tag) {
        android.media.MediaMetadataRetriever mm = new android.media.MediaMetadataRetriever();
        try {
            mm.setDataSource(f.getAbsolutePath());
            String dur = mm.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            String w = mm.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = mm.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            android.util.Log.i("jifeng.m3u8", tag + " path=" + f.getName() + " size=" + f.length()
                    + " durationMs=" + dur + " video=" + w + "x" + h);
        } catch (Exception e) {
            android.util.Log.e("jifeng.m3u8", tag + " retriever failed: " + e.getClass().getSimpleName()
                    + " " + e.getMessage());
        } finally {
            try { mm.release(); } catch (Exception ignored) {}
        }
    }

    private int req(DownloadEngine.Task t) {
        return t.id == null ? 7 : Math.abs(t.id.hashCode());
    }

    /** 下载完成/失败的独立提醒：默认通道很低调，这条走会响的通道。 */
    private void notifyResult(DownloadEngine.Task t, boolean ok) {
        try {
            String nm = t.filename == null || t.filename.length() == 0 ? "文件" : t.filename;
            String title = ok ? ("下载完成：" + nm) : ("下载失败：" + nm);
            boolean cloud = ok && t.publicUri != null && t.publicUri.startsWith("cloudbox:");
            String text = ok ? (TaskAdapter.fmtSize(t.downloaded)
                    + (cloud ? "，已存入云匣 下载/疾风下载" : "，已存到 下载/疾风下载"))
                    : (t.error == null || t.error.length() == 0 ? "下载失败" : t.error);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_DONE);
            else b = new Notification.Builder(this);
            b.setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true)
                    .setWhen(System.currentTimeMillis());
            if (ok) b.setDefaults(Notification.DEFAULT_ALL);
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            int pi = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) pi |= PendingIntent.FLAG_IMMUTABLE;
            b.setContentIntent(PendingIntent.getActivity(this, req(t), open, pi));
            if (cloud) {
                String rel = t.publicUri.substring("cloudbox:".length());
                Intent cb = new Intent(Intent.ACTION_MAIN)
                        .setClassName("com.yunxia.cloudbox", "com.yunxia.cloudbox.ui.LockActivity")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (t.btMulti) {
                    cb.putExtra("dir", rel);
                } else {
                    cb.putExtra("rel", rel);
                    int cut = rel.lastIndexOf('/');
                    if (cut > 0) cb.putExtra("dir", rel.substring(0, cut));
                }
                b.addAction(android.R.drawable.ic_menu_view, "在云匣查看",
                        PendingIntent.getActivity(this, 3000 + req(t), cb, pi));
            }
            NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr != null) mgr.notify(2000 + (req(t) & 0xffff), b.build());
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ 通知
    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "下载任务",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            NotificationChannel done = new NotificationChannel(CHANNEL_DONE, "下载完成提醒",
                    NotificationManager.IMPORTANCE_DEFAULT);
            done.enableVibration(true);
            done.setShowBadge(true);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(ch);
                nm.createNotificationChannel(done);
            }
        }
    }

    private Notification buildNotification(DownloadEngine.Task t, boolean indeterminate) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL);
        else b = new Notification.Builder(this);

        String text;
        boolean waitingThis = waitingWifi && (("pending".equals(t.status) || t.queued)
                || netPaused.contains(t.id));
        boolean scheduleThis = waitingSchedule && (("pending".equals(t.status) || t.queued)
                || schedulePaused.contains(t.id));
        if (scheduleThis) {
            text = "定时下载：等待 " + scheduleWindowText();
        } else if (waitingThis) {
            text = "仅 Wi-Fi 模式：等待 Wi-Fi / 以太网";
        } else if ("preparing".equals(t.status)) text = "正在解析链接…";
        else if ("done".equals(t.status)) text = "已完成";
        else text = TaskAdapter.fmtSpeed(t.speed) + "   " + TaskAdapter.fmtSize(t.downloaded)
                    + " / " + TaskAdapter.fmtSize(t.total);

        int pi = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) pi |= PendingIntent.FLAG_IMMUTABLE;

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, pi);

        b.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(t.filename == null || t.filename.length() == 0
                        ? "疾风下载" : t.filename)
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing("running".equals(t.status) || "preparing".equals(t.status))
                .setOnlyAlertOnce(true);
        int active = 0;
        int waiting = 0;
        synchronized (LOCK) {
            for (DownloadEngine.Task x : tasks) {
                if ("running".equals(x.status) || "preparing".equals(x.status)) active++;
                else if ("pending".equals(x.status) || x.queued) waiting++;
            }
        }
        b.setSubText("队列 " + active + "/" + maxParallel
                + (waiting > 0 ? " · 等待 " + waiting : ""));
        if (t.total > 0) {
            b.setProgress(100, t.percent(), false);
        } else {
            b.setProgress(0, 0, indeterminate);
        }
        if ("running".equals(t.status) || "preparing".equals(t.status)) {
            Intent pauseIntent = new Intent(this, DownloadService.class)
                    .setAction(ACTION_PAUSE).putExtra(EXTRA_ID, t.id);
            b.addAction(android.R.drawable.ic_media_pause, "暂停",
                    PendingIntent.getService(this, 1, pauseIntent, pi));
            Intent allIntent = new Intent(this, DownloadService.class).setAction(ACTION_PAUSE_ALL);
            b.addAction(android.R.drawable.ic_media_pause, "全部暂停",
                    PendingIntent.getService(this, 2, allIntent, pi));
        } else if ("paused".equals(t.status)) {
            Intent resumeIntent = new Intent(this, DownloadService.class)
                    .setAction(ACTION_RESUME).putExtra(EXTRA_ID, t.id);
            b.addAction(android.R.drawable.ic_media_play, "继续",
                    PendingIntent.getService(this, 3, resumeIntent, pi));
            Intent allIntent = new Intent(this, DownloadService.class).setAction(ACTION_RESUME_ALL);
            b.addAction(android.R.drawable.ic_media_play, "全部继续",
                    PendingIntent.getService(this, 4, allIntent, pi));
        }
        return b.build();
    }

    private void updateNotification(DownloadEngine.Task t) {
        if (t == null) return;
        boolean inRunning;
        synchronized (LOCK) {
            inRunning = running.contains(t);
        }
        if (!inRunning) return;
        if ("done".equals(t.status) || "error".equals(t.status) || "canceled".equals(t.status)) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(t, true));
        } catch (Exception ignored) {
        }
    }

    /** 盯着网络：断了先暂停在跑的任务，回来了自动接着下，避免无谓重试与空转耗电。 */
    private void setupNetworkWatch() {
        try {
            cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            netCb = new ConnectivityManager.NetworkCallback() {
                public void onLost(Network n) {
                    main.postDelayed(netDownCheck, 2500);
                }

                public void onAvailable(Network n) {
                    main.post(netUpCheck);
                }

                public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
                    boolean wifi = caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                            || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
                    if (onlyWifi && !wifi) main.post(netDownCheck);
                    else main.post(netUpCheck);
                }
            };
            cm.registerNetworkCallback(req, netCb);
        } catch (Throwable ignored) {
        }
    }

    /** 自检用：强制走一次「断网」分支，便于在无触摸环境验证暂停逻辑。 */
    static volatile boolean forceNetDown;

    /** 自检用：把所有正在跑的任务暂停（不模拟断网，网络请求仍可用）。 */
    public static void debugPauseAll() {
        DownloadService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            public void run() {
                synchronized (LOCK) {
                    for (DownloadEngine.Task t : s.tasks) {
                        if ("running".equals(t.status) || "preparing".equals(t.status)) {
                            s.engine.pause(t);
                        }
                    }
                }
                s.pump();
            }
        });
    }

    public static void debugNetPause() {
        DownloadService s = instance;
        if (s == null) return;
        forceNetDown = true;
        s.main.post(s.netDownCheck);
    }

    public static void debugNetResume() {
        DownloadService s = instance;
        if (s == null) return;
        s.main.post(s.netUpCheck);
    }

    private final Runnable netDownCheck = new Runnable() {
        public void run() {
            boolean down = false;
            if (forceNetDown) {
                forceNetDown = false;
                down = true;
            } else if (onlyWifi && !networkAllowed()) {
                down = true;
            } else {
                try {
                    if (cm == null) return;
                    Network act = cm.getActiveNetwork();
                    if (act != null) {
                        NetworkCapabilities cap = cm.getNetworkCapabilities(act);
                        if (cap != null && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return;
                    }
                } catch (Throwable ignored) {
                    return;
                }
                down = true;
            }
            if (!down) return;
            int paused = 0;
            synchronized (LOCK) {
                for (DownloadEngine.Task t : new ArrayList<>(running)) {
                    if ("running".equals(t.status) || "preparing".equals(t.status)) {
                        engine.pause(t);
                        if (!netPaused.contains(t.id)) netPaused.add(t.id);
                        paused++;
                    }
                }
            }
            if (paused > 0) {
                try {
                    stopForeground(true);
                } catch (Exception ignored) {
                }
            }
            pump();
        }
    };

    private final Runnable netUpCheck = new Runnable() {
        public void run() {
            if (!networkAllowed()) return;
            ArrayList<String> ids;
            synchronized (LOCK) {
                ids = new ArrayList<>(netPaused);
                netPaused.clear();
            }
            for (String id : ids) {
                DownloadEngine.Task t = find(id);
                if (t != null && "paused".equals(t.status)) {
                    // 走统一的恢复入口：有空位才启动，没空位继续排队，不能因为网络恢复
                    // 一次性把所有任务都拉起来顶穿并发上限。
                    resumeDirect(t);
                }
            }
            pump();
        }
    };

    public void onDestroy() {
        try {
            if (main != null) main.removeCallbacks(scheduleTick);
        } catch (Throwable ignored) {
        }
        try {
            if (cm != null && netCb != null) cm.unregisterNetworkCallback(netCb);
        } catch (Throwable ignored) {
        }
        try {
            synchronized (LOCK) {
                for (DownloadEngine.Task t : running) {
                    if ("running".equals(t.status) || "preparing".equals(t.status)) {
                        engine.pause(t);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        keepAwake(false);
        instance = null;
        super.onDestroy();
    }
}
