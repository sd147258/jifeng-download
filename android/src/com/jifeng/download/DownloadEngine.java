package com.jifeng.download;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 纯 Java 下载引擎：多线程 Range 分段 + 断点续传，不依赖 Android，可在桌面 JVM 上测试。
 * 状态用纯文本 sidecar（<文件名>.jfstate）保存，便于跨进程恢复。
 *
 * v1.8 提速要点：
 *  - 段数两级自适应：先按文件大小起步，运行期实测有余量再二分扩段（有上限，且不超过 Range 能力）；
 *  - 连接层：http 走裸 Socket 连接池（Keep-Alive 复用、TCP_NODELAY、独立 connect/read 超时），
 *    https 回退 HttpURLConnection；不再每段 disconnect 掉可复用连接；
 *  - 线程调度：段任务提交到受控固定线程池，不再每段裸 new Thread；
 *  - 段失败按剩余区间二分重分段，新段独立重试预算，而不是整段从头重来；
 *  - 落盘：每段写独立临时件（.p<起始偏移>），段间无全局写锁竞争，完成后顺序合并成品；
 *  - 读超时 / 连接重置只续传当前段剩余区间，不整段失败；
 *  - probe 只发 Range: bytes=0-0 并立即断开，不把响应体读进内存；不支持 Range 的服务器退化单流。
 *
 * 既有护栏不回退：HTML/JSON 落地页拒绝、绝不产 .txt、扩展名三级兜底、m3u8 合并 + 转封装、
 * 403/404/410 致命不重试、成品文件头校验、长度不符保留断点。
 */
public class DownloadEngine {

    public static final String UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/131.0.0.0 Mobile Safari/537.36";
    private static final int CHUNK = 128 * 1024;
    private static final long MIN_SEG = 256 * 1024;

    /** 全局限速（字节/秒），0 表示不限。所有分段共享一个令牌桶。 */
    public static volatile long speedLimit = 0;
    private static final Object LIM_LOCK = new Object();
    private static long limStart;
    private static long limBytes;

    /**
     * 令牌桶：累计发放量不允许超过「时长 × 限速」，多出来的部分自己睡觉等。
     * 先走全局桶，再走任务自己的桶；两个都设时，实际速度由更小的那个决定。
     */
    static void acquire(Task t, long bytes) {
        long global = speedLimit;
        if (global > 0) acquireBucket(bytes, global, true, t);
        long own = t == null ? 0 : t.limit;
        if (own > 0) acquireBucket(bytes, own, false, t);
    }

    /** BT 等没有 Task 级限速的调用：只走全局桶。 */
    static void acquire(long bytes) {
        acquire(null, bytes);
    }

    private static void acquireBucket(long bytes, long limit, boolean global, Task t) {
        long sleep;
        if (global) {
            synchronized (LIM_LOCK) {
                long now = System.currentTimeMillis();
                if (limStart == 0 || now - limStart > 3000) {
                    limStart = now;
                    limBytes = 0;
                }
                long elapsed = now - limStart;
                long allowed = elapsed * limit / 1000L;
                limBytes += bytes;
                if (limBytes <= allowed) return;
                sleep = (limBytes - allowed) * 1000L / limit;
            }
        } else {
            synchronized (t) {
                long now = System.currentTimeMillis();
                if (t.limitStart == 0 || now - t.limitStart > 3000) {
                    t.limitStart = now;
                    t.limitBytes = 0;
                }
                long elapsed = now - t.limitStart;
                long allowed = elapsed * limit / 1000L;
                t.limitBytes += bytes;
                if (t.limitBytes <= allowed) return;
                sleep = (t.limitBytes - allowed) * 1000L / limit;
            }
        }
        if (sleep > 0) {
            try {
                Thread.sleep(Math.min(sleep, 5000));
            } catch (InterruptedException ignored) {
            }
        }
    }

    private static final int MAX_SEGMENTS = 16;
    /** 连接复用允许切到多小：剩余段小于它就不再切，避免碎片过多 */
    private static final long MIN_TAIL = 128 * 1024;

    /** 连接复用（动态分段）开关：置 false 只用于对照测试 */
    public static volatile boolean assistEnabled = true;
    /**
     * 不稳定源站的重连预算：
     * - 单段 12 次；耗尽后按剩余区间二分，新段重新获得预算；
     * - 只有剩余不足 MIN_SEG 时才真正判失败，避免“网络抖一下就整任务失败”；
     * - 探测单独走 5 秒短超时，超时不再阻塞主下载。
     */
    private static final int SEG_RETRY = 12;
    private static final int MAX_RETRY = 8;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 12000;
    private static final int PROBE_CONNECT_TIMEOUT_MS = 3200;
    private static final int PROBE_READ_TIMEOUT_MS = 4200;
    private static final int MAX_REDIRECTS = 6;
    private static final long SAVE_INTERVAL_MS = 1500;
    private static final long SAVE_INTERVAL_BYTES = 2L * 1024 * 1024;
    private static final long EXPAND_WARMUP_MS = 1200;
    public static final String SUFFIX = ".jfstate";
    /** 状态文件上一版备份；主状态损坏时兜底恢复。 */
    public static final String STATE_BACKUP = ".bak";
    private static final AtomicLong TASK_SEQ = new AtomicLong();

    public static final String MSG_REJECTED_TYPE =
            "这个链接返回的是网页/接口数据，不是文件：可能需要登录、链接已失效或被防盗链拦截";
    public static final String MSG_ERROR_PAGE =
            "下载到的是网页/接口错误页：可能需要登录、链接已失效或被防盗链拦截，已删除临时文件";

    public interface Callback {
        void onUpdate(Task t);

        void onFinished(Task t);
    }

    /** 桌面/Android 通用的 HTTP 取字节接口，便于 m3u8 下载器在无 android.* 依赖下测试。 */
    public interface Fetcher {
        byte[] getBytes(String url, String referer, String cookie, String ua) throws IOException;

        /** 区间拉取：start 含、end 含；start<0 表示不指定区间。 */
        byte[] getBytes(String url, String referer, String cookie, String ua, long start, long end) throws IOException;

        String getText(String url, String referer, String cookie, String ua) throws IOException;
    }

    /** 默认实现：HttpURLConnection（Android 与桌面 JVM 均可用），供 m3u8 分片使用。 */
    public static class JavaNetFetcher implements Fetcher {
        public byte[] getBytes(String url, String referer, String cookie, String ua) throws IOException {
            return getBytes(url, referer, cookie, ua, -1, -1);
        }

        public byte[] getBytes(String url, String referer, String cookie, String ua, long start, long end)
                throws IOException {
            HttpURLConnection c = null;
            InputStream in = null;
            try {
                String range = null;
                if (start >= 0) {
                    range = end >= 0 ? "bytes=" + start + "-" + end : "bytes=" + start + "-";
                }
                c = open(url, referer, cookie, ua, range);
                int code = c.getResponseCode();
                if (code != 200 && code != 206) throw new HttpException(code, httpMessage(code), !fatalCode(code));
                in = c.getInputStream();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toByteArray();
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) {}
                if (c != null) c.disconnect();
            }
        }

        public String getText(String url, String referer, String cookie, String ua) throws IOException {
            return new String(getBytes(url, referer, cookie, ua), "UTF-8");
        }
    }

    public static class Segment {
        public long start;
        public long end;   // inclusive, -1 = 未知
        public long done;
        public final Object lock = new Object();

        public Segment(long s, long e, long d) {
            start = s;
            end = e;
            done = d;
        }

        public long size() {
            return end < 0 ? -1 : end - start + 1;
        }
    }

    public static class Task {
        public String id;
        public String url;
        public String filename;
        /** 网页嗅探得到的原标题；只用于起名，和实际文件名分开保存。 */
        public String title = "";
        public String destDir;
        public String status = "pending";   // pending/preparing/running/paused/done/error/canceled
        /** 已恢复但并发位已满：保留 paused 断点，等空闲位再续传。 */
        public volatile boolean queued = false;
        public String error = "";
        public long total = -1;
        public volatile long downloaded;
        public volatile double speed;
        public int segmentsCount = MAX_SEGMENTS;
        public boolean supportsRange;
        public String etag = "";
        public String ua = UA;
        /** 任务级限速（字节/秒），0 表示不限；与全局 speedLimit 同时生效时取更小值。 */
        public long limit;
        private transient long limitStart;
        private transient long limitBytes;
        public String referer = "";
        public String cookie = "";
        public String contentType = "";
        public String ext = "";            // 最终扩展名（不含点），空表示未定
        public String kind = "file";       // file / m3u8
        public String publicUri = "";
        public boolean btMulti;           // 磁力多文件种子：成品是一个目录
        public long createdAt;           // 添加时间（毫秒），用于详情和稳定排序
        public long finishedAt;          // 完成时间（毫秒）；>0 且状态 done 表示历史记录
        public long savedAt;             // 最近一次状态落盘时间，用于历史排序
        /** 状态文件里的已下载字节；BT 没有 segments，用它承载分片校验后的续传提示。 */
        public long persistedDone;
        /** 仅内存字段：在等待队列里的位次（1 开始，0 表示未排队）。 */
        public volatile int queuePosition;
        public final List<Segment> segments = new ArrayList<>();
        public final Object lock = new Object();
        public volatile boolean stop;
        public volatile int generation;
        /** 当前 generation 的段工作线程是否已经启动；防止 resume/start 重入后同一段出现两条连接互写。 */
        public volatile boolean workersAlive;
        public volatile boolean restart;
        public volatile boolean streamSingle;   // 已被播放器挂上，禁止再拆段（保证临时件是从头连续写入的）
        /** 正在自动重连（界面显示“重连中”），不等于失败。 */
        public volatile boolean reconnecting;
        /** 本次任务累计自动重连次数，仅用于诊断。 */
        public volatile int reconnectCount;
        /** 失败后自动重试的次数/是否已排程，仅内存状态。 */
        public volatile int autoRetryCount;
        public volatile boolean autoRetryPending;
        RandomAccessFile raf;
        long lastBytes;
        long lastTick;
        long lastSave;
        long lastSaveBytes;

        public File file() {
            return new File(destDir, filename);
        }

        public File stateFile() {
            return new File(destDir, filename + SUFFIX);
        }

        public File stateBackup() {
            return new File(destDir, filename + SUFFIX + STATE_BACKUP);
        }

        /** 尚未完成的段数（用于界面展示“N 段”）。 */
        public int activeSegments() {
            int n = 0;
            for (Segment s : segments) {
                if (s.end < 0 || s.done < s.size()) n++;
            }
            return n;
        }

        public int percent() {
            if (total <= 0) return 0;
            return (int) Math.min(100, downloaded * 100L / total);
        }

        public String host() {
            if (url != null && url.startsWith("magnet:")) return "磁力链接";
            try {
                return new URL(url).getHost();
            } catch (Exception e) {
                return "";
            }
        }
    }

    private final File dir;
    private final Callback cb;
    private final Fetcher fetcher;
    private final ExecutorService ioPool;

    public DownloadEngine(File dir, Callback cb) {
        this(dir, cb, new JavaNetFetcher());
    }

    public DownloadEngine(File dir, Callback cb, Fetcher fetcher) {
        this.dir = dir;
        this.cb = cb;
        this.fetcher = fetcher == null ? new JavaNetFetcher() : fetcher;
        if (!dir.exists()) dir.mkdirs();
        ThreadFactory tf = new ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread th = new Thread(r);
                th.setDaemon(true);
                th.setName("jifeng-io");
                return th;
            }
        };
        this.ioPool = Executors.newFixedThreadPool(MAX_SEGMENTS, tf);
    }

    public File dir() {
        return dir;
    }

    // ---------------------------------------------------------------- 添加
    public Task add(String url, String name) {
        return add(url, name, "", "");
    }

    public Task add(String url, String name, String referer, String cookie) {
        return add(url, name, referer, cookie, "");
    }

    /**
     * 第五个参数是网页嗅探带出来的 UA。某些站点/CDN 会把 UA 和签名绑定，
     * 下载时必须沿用 WebView 的 UA，否则 403 或拿到试片。
     */
    public Task add(String url, String name, String referer, String cookie, String ua) {
        Task t = new Task();
        // 同毫秒内连续添加多个链接时，仅用 timestamp + url.hashCode 可能生成相同 id，
        // 导致状态文件/队列按 id 查找时串任务；追加进程内单调序号消除碰撞。
        t.id = Long.toHexString(System.currentTimeMillis())
                + Long.toHexString(TASK_SEQ.incrementAndGet())
                + Integer.toHexString(url.hashCode());
        t.url = url;
        t.referer = referer == null ? "" : referer;
        t.cookie = cookie == null ? "" : cookie;
        t.ua = ua == null || ua.length() == 0 ? UA : ua;
        t.destDir = dir.getAbsolutePath();
        t.filename = safe(name != null ? name : nameFromUrl(url));
        long now = System.currentTimeMillis();
        t.createdAt = now;
        t.savedAt = now;
        return t;
    }

    /** 带网页原标题的添加：标题优先于 URL / Content-Disposition，最终落盘名再按真实扩展名补齐。 */
    public Task addWithTitle(String url, String title, String referer, String cookie, String ua) {
        Task t = add(url, null, referer, cookie, ua);
        t.title = FileNameUtil.cleanTitle(title, referer);
        if (t.title.length() > 0) t.filename = safe(t.title);
        return t;
    }

    // ---------------------------------------------------------------- 启动/恢复
    public void start(final Task t) {
        if ("running".equals(t.status) || "preparing".equals(t.status)) return;
        t.stop = false;
        t.status = "preparing";
        fire(t);
        if ("bt".equals(t.kind)) {
            // 磁力拿元数据可能耗时几十秒；先落盘让“刚添加就被杀”也有历史记录，
            // 重启后能凭 done 提示做分片 SHA1 校验续传。
            save(t);
            Thread th = new Thread(new Runnable() {
                public void run() {
                    new BtDownloader(DownloadEngine.this, t).run();
                }
            }, "JfBt-" + Integer.toHexString(t.id.hashCode()));
            th.setDaemon(true);
            th.setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                public void uncaughtException(Thread th2, Throwable err) {
                    try {
                        android.util.Log.i("JfBt", "uncaught on " + th2.getName() + ": " + err);
                    } catch (Throwable ignored) {
                    }
                    BtDownloader.writeCrash(th2.getName() + " uncaught: " + err);
                }
            });
            th.start();
            return;
        }
        ioPool.execute(new Runnable() {
            public void run() {
                prepare(t);
            }
        });
    }

    // ---------------------------------------------------------------- 磁力任务回调（供 BtDownloader 用）
    void btFire(Task t) {
        fire(t);
    }

    void btFinish(Task t) {
        if (t.btMulti) {
            // 多文件种子：成品是一个目录，分片已逐片 SHA1 校验过，不能再走单文件的魔数改名逻辑
            t.status = "done";
            t.downloaded = t.total;
            t.error = "";
            // 同单文件：保留 done 状态，发布失败时可以直接重试保存，不必重新下种子。
            save(t);
        } else {
            finishArtifact(t);
        }
        fire(t);
        if (cb != null) cb.onFinished(t);
    }

    void btFail(Task t, String msg) {
        // 保留已校验通过的字节数，失败后重试才能按分片校验结果跳过这些 piece。
        fail(t, msg);
        save(t);
        fire(t);
        if (cb != null) cb.onFinished(t);
    }

    private void prepare(Task t) {
        try {
            if (!dir.exists()) dir.mkdirs();
            if (t.url != null && t.url.toLowerCase().startsWith("ftp://")) {
                Thread th = new Thread(new Runnable() {
                    public void run() {
                        ftpRun(t);
                    }
                }, "jf-ftp");
                th.setDaemon(true);
                th.start();
                return;
            }
            Probe p = probe(t);
            if ("canceled".equals(t.status)) return;
            if (t.stop || "paused".equals(t.status)) {
                if (t.segments.isEmpty()) initMeta(t, p);
                save(t);
                fire(t);
                return;
            }
            t.contentType = p.contentType;

            if (isM3u8(t.url, p.contentType)) {
                t.kind = "m3u8";
                startM3u8(t, p);
                return;
            }

            String candidate = t.title != null && t.title.length() > 0
                    ? t.title
                    : (p.filename != null && p.filename.length() > 0
                    ? p.filename : nameFromUrl(t.url));
            String typeExt = extFromContentType(p.contentType);
            if (extOfName(candidate).length() == 0 && typeExt.length() > 0) {
                candidate = applyExt(candidate, typeExt);
            }
            if (rejectedType(p.contentType, candidate)) {
                t.status = "error";
                t.error = MSG_REJECTED_TYPE;
                closeQuiet(t);
                fire(t);
                if (cb != null) cb.onFinished(t);
                return;
            }

            if (tryResume(t, p)) {
                if (t.stop) {
                    save(t);
                    fire(t);
                    return;
                }
                t.status = "running";
                fire(t);
                run(t);
                return;
            }
            // 有旧状态但被判不能续传（ETag/总长变化、分段缺失、状态损坏）：
            // 这是一次“重下”，先清掉旧状态/成品/分片，避免 initMeta 因为旧
            // 状态还占着名字而生成 “big (7).bin”，把同一个任务拆成两条历史。
            // 只有状态确实属于当前任务 id 才能删；否则新任务的默认文件名
            // 恰好撞上另一条旧任务时，会把别人的历史误删。
            if (stateBelongs(t)) {
                discardForFresh(t);
            }
            initMeta(t, p);
            save(t);
            if (t.stop) return;
            t.status = "running";
            fire(t);
            run(t);
        } catch (Exception e) {
            fail(t, friendly(e));
            closeQuiet(t);
            save(t);
            fire(t);
            if (cb != null) cb.onFinished(t);
        }
    }

    // ---------------------------------------------------------------- FTP 单流
    /**
     * FTP 没有 Range，只能一条连接从头/断点拉到底：SIZE 拿总长，REST 续传，
     * 每 64 KB 报一次进度；暂停/取消靠 stop 标志，中断后自动续传最多 5 轮。
     */
    private void ftpRun(final Task t) {
        t.kind = "ftp";
        t.supportsRange = false;
        t.status = "running";
        t.stop = false;
        t.speed = 0;
        t.lastBytes = t.downloaded;
        t.lastTick = System.currentTimeMillis();
        fire(t);
        int attempts = 0;
        while (!t.stop) {
            long have = t.file().exists() ? t.file().length() : 0;
            if (t.total > 0 && have >= t.total) break;
            try {
                t.downloaded = have;
                long total = FtpDownloader.fetch(t.url, t.file(), have, new FtpDownloader.Sink() {
                    public boolean onData(int len) {
                        t.downloaded += len;
                        long now = System.currentTimeMillis();
                        long dt = now - t.lastTick;
                        if (dt >= 500) {
                            t.speed = Math.max(0, (t.downloaded - t.lastBytes) * 1000.0 / dt);
                            t.lastBytes = t.downloaded;
                            t.lastTick = now;
                            fire(t);
                            if (now - t.lastSave > SAVE_INTERVAL_MS) {
                                t.lastSave = now;
                                save(t);
                            }
                        }
                        return !t.stop;
                    }

                    public void onMeta(long size) {
                        if (size > 0) t.total = size;
                    }
                });
                if (total > 0) t.total = total;
                attempts = 0;
                long now = t.file().exists() ? t.file().length() : 0;
                if (t.total > 0 && now >= t.total) break;
                if (t.stop) break;
                attempts++;
                if (attempts > 5) {
                    fail(t, "FTP 多次中断，文件没下完（可点继续重试）");
                    break;
                }
                sleepBackoff(attempts);
            } catch (Exception e) {
                android.util.Log.i("JfFtp", "attempt " + attempts + " failed: " + e);
                if (t.stop) break;
                attempts++;
                if (attempts > 4) {
                    fail(t, friendly(e));
                    break;
                }
                try {
                    sleepBackoff(attempts);
                } catch (Exception ignored) {
                }
            }
        }
        t.speed = 0;
        if ("canceled".equals(t.status)) {
            t.file().delete();
            fire(t);
            if (cb != null) cb.onFinished(t);
            return;
        }
        if ("error".equals(t.status)) {
            save(t);
            fire(t);
            if (cb != null) cb.onFinished(t);
            return;
        }
        if (t.stop || "paused".equals(t.status)) {
            save(t);
            fire(t);
            return;
        }
        t.total = t.file().exists() ? t.file().length() : t.total;
        t.downloaded = t.total;
        finishArtifact(t);
        fire(t);
        if (cb != null) cb.onFinished(t);
    }

    private void fail(Task t, String msg) {
        t.status = "error";
        t.error = msg;
        t.stop = true;
        t.reconnecting = false;
        // 失败瞬间先落盘：即便服务立刻被杀，重试也能拿到最后的分段进度，不会从头开始。
        try {
            if (t.filename != null && t.filename.length() > 0) save(t);
        } catch (Throwable ignored) {
        }
    }

    private void initMeta(Task t, Probe p) throws IOException {
        String name = t.title != null && t.title.length() > 0
                ? t.title
                : (p.filename != null && p.filename.length() > 0 ? p.filename : nameFromUrl(t.url));
        String nameExt = extOfName(name);
        String typeExt = extFromContentType(p.contentType);
        String ext = nameExt;
        if (ext.length() == 0 || (typeExt.length() > 0 && FileNameUtil.isJunkExt(ext))) {
            if (typeExt.length() > 0) ext = typeExt;
        }
        t.ext = ext;
        t.filename = freeName(t, FileNameUtil.withExt(safe(name), ext, true));
        // 断点被判失效（如 ETag 变化）后重新初始化：旧 .pN 必须清掉。
        // 否则同名段起点会复用上一次写了一半的临时件，合并时长度不符再次失败。
        deleteAllParts(t, t.filename);
        t.total = p.total;
        if (p.total > 0) {
            long usable = dir.getUsableSpace();
            long reserve = 32L * 1024 * 1024;
            if (usable > 0 && p.total + reserve > usable) {
                throw new IOException("not enough space: need "
                        + (p.total + reserve) + " bytes, usable " + usable);
            }
        }
        t.supportsRange = p.ranges && p.total > 0;
        t.etag = p.etag == null ? "" : p.etag;
        t.segments.clear();
        t.segments.addAll(plan(t.total, t.supportsRange, t.segmentsCount));
        synchronized (t.lock) {
            closeQuiet(t);
            t.downloaded = 0;
        }
        fire(t);
    }

    private boolean tryResume(Task t, Probe p) {
        File sf = t.stateFile();
        File bak = t.stateBackup();
        if (!sf.exists() && !bak.exists()) return false;
        Task s;
        try {
            s = sf.exists() ? parse(sf) : parseOne(bak);
        } catch (Exception e) {
            return false;
        }
        if (s == null || !t.url.equals(s.url)) return false;
        // 关键修复：多分段任务的成品文件要等 mergeParts() 才生成，进程被杀/服务重启时
        // 往往根本不存在；过去这里一票否决，导致明明有 .jfstate 和分段临时件却从头再来。
        // 现在以状态文件 + 各段临时件为准，不再要求成品文件已存在或长度等于总大小。
        if (p.total > 0 && s.total > 0 && p.total != s.total) return false;
        // 远端文件可能在暂停期间被替换：长度相同但 ETag 不同，继续按旧断点写会得到
        // 一份“长度正确、内容错位”的坏文件。强 ETag 不一致时宁可从头发起。
        if (p.etag != null && p.etag.length() > 0
                && s.etag != null && s.etag.length() > 0
                && !p.etag.equals(s.etag)) return false;
        if (s.segments.isEmpty()) return false;
        t.filename = s.filename;
        t.total = s.total;
        t.supportsRange = s.supportsRange;
        t.etag = s.etag;
        t.referer = s.referer;
        t.cookie = s.cookie;
        t.contentType = s.contentType;
        t.ext = s.ext;
        t.kind = s.kind;
        t.segments.clear();
        t.segments.addAll(s.segments);
        // 续传校验：已下载部分对应的段临时件必须还在，且长度不少于已记字节。
        for (Segment seg : t.segments) {
            if (seg.done > 0) {
                File pf = partFile(t, seg);
                if (!pf.exists() || pf.length() < seg.done) return false;
            }
            // 段被重新切分/上次写多时，临时件可能比 done 长；多余尾巴若留到合并，
            // 会让最终长度比声明大。续传前统一截到断点位置。
            File pf = partFile(t, seg);
            if (pf.exists() && pf.length() != seg.done) {
                RandomAccessFile rf = null;
                try {
                    rf = new RandomAccessFile(pf, "rw");
                    rf.setLength(seg.done);
                } catch (Exception e) {
                    return false;
                } finally {
                    try { if (rf != null) rf.close(); } catch (Exception ignored) {}
                }
            }
        }
        long sum = 0;
        for (Segment seg : t.segments) sum += seg.done;
        t.downloaded = sum;
        t.reconnecting = false;
        synchronized (t.lock) {
            try {
                closeQuiet(t);
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    private void run(final Task t) {
        synchronized (t.lock) {
            // 同一任务只允许一代工作线程。resume/start 在 running 状态被重复调用时，
            // 过去会出现两条连接写同一个 seg.done，造成字节重复/错位。
            if (t.workersAlive) return;
            t.workersAlive = true;
            t.generation++;
        }
        final int gen = t.generation;
        android.util.Log.i("JfRun", "run id=" + t.id + " gen=" + gen + " segs=" + t.segments.size());
        t.stop = false;
        t.status = "running";
        t.speed = 0;
        t.lastBytes = t.downloaded;
        t.lastTick = System.currentTimeMillis();
        for (final Segment s : t.segments) {
            if (s.end >= 0 && s.done >= s.size()) continue;
            ioPool.execute(new Runnable() {
                public void run() {
                    segmentLoop(t, s, gen);
                }
            });
        }
        Thread mt = new Thread(new Runnable() {
            public void run() {
                monitor(t, gen);
            }
        }, "jf-monitor");
        mt.setDaemon(true);
        mt.start();
        fire(t);
    }

    // ---------------------------------------------------------------- 段工作线程
    private void segmentLoop(Task t, Segment seg, int gen) {
        android.util.Log.i("JfSeg", "start gen=" + gen + " seg=" + seg.start + "-" + seg.end + " done=" + seg.done);
        int attempts = 0;
        int eofRetries = 0;
        RandomAccessFile part = null;
        try {
            part = new RandomAccessFile(partFile(t, seg), "rw");
        } catch (IOException e) {
            fail(t, friendly(e));
            return;
        }
        while (!t.stop && gen == t.generation) {
            if (seg.end >= 0 && seg.done >= seg.size()) break;
            long pos = seg.start + seg.done;
            Channel.Response r = null;
            InputStream in = null;
            try {
                r = Channel.fetch(t.url, t.referer, t.cookie, t.ua,
                        "bytes=" + pos + "-" + (seg.end < 0 ? "" : String.valueOf(seg.end)),
                        CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
                int code = r.code;
                if (code != 200 && code != 206) {
                    if (fatalCode(code)) {
                        fail(t, httpMessage(code));
                        return;
                    }
                    throw new HttpException(code, httpMessage(code), true);
                }
                // 下载途中服务端换了文件：长度或 ETag 与探测时不一致。继续按旧断点写会得到
                // “长度正确、内容错位”的坏文件，这里直接失败并保留分段，提示用户重新开始。
                String serverTag = r.etag == null ? "" : r.etag.trim();
                if (t.etag != null && t.etag.length() > 0 && serverTag.length() > 0
                        && !t.etag.equals(serverTag)) {
                    fail(t, "服务器文件已更新（ETag 变化），请删除后重新下载");
                    return;
                }
                long serverTotal = code == 206 ? rangeTotal(r.contentRange) : r.contentLength;
                if (t.total > 0 && serverTotal > 0 && serverTotal != t.total) {
                    fail(t, "服务器文件大小已变化（原 " + t.total + " / 现 " + serverTotal
                            + "），请重新下载");
                    return;
                }
                in = r.body;
                // 快速探测没拿到大小时，从首个 206/200 响应补学真实大小，进度和完成判断不再靠猜。
                if (t.total <= 0) {
                    long learned = code == 206 ? rangeTotal(r.contentRange) : r.contentLength;
                    if (learned > 0) {
                        t.total = learned;
                        if (seg.end < 0) seg.end = learned - 1;
                        fire(t);
                    }
                }
                // 关键修复：服务器忽略 Range 返回整文件 200 时，不能 resetSingle 从头重下。
                // 直接把响应体跳过「段起点 + 本段已写字节」，再从当前断点继续写；
                // 这样既支持“服务器偶尔退化”，也支持不支持 Range 的单流断线续传。
                if (code == 200) {
                    long skip = seg.start + seg.done;
                    if (skip > 0) skipFully(in, skip);
                } else {
                    long serverStart = rangeStart(r.contentRange);
                    if (serverStart >= 0 && serverStart != pos) {
                        throw new IOException("服务器返回区间起点 " + serverStart
                                + "，期望 " + pos + "，已断开重连");
                    }
                }
                byte[] buf = new byte[CHUNK];
                while (!t.stop && gen == t.generation) {
                    long remain = seg.end >= 0 ? seg.end - pos + 1 : Long.MAX_VALUE;
                    int want = (int) Math.min(buf.length, remain);
                    long cap = t.limit;
                    if (speedLimit > 0 && (cap <= 0 || speedLimit < cap)) cap = speedLimit;
                    if (cap > 0) want = (int) Math.min(want, Math.max(4096, cap / 64));
                    if (want <= 0) break;
                    acquire(t, want);   // 先按本块大小预扣额度，再读
                    int n = in.read(buf, 0, want);
                    if (n < 0) break;
                    if (t.reconnecting) {
                        t.reconnecting = false;
                        fire(t);
                    }
                    synchronized (seg.lock) {
                        if (gen != t.generation || t.stop) return;
                        // 动态扩段会在他线程里把本段 end 往前收；read 返回后再按新长度钳制，
                        // 避免把多读的字节写进已经切给右段的区间，导致合并时长度错位。
                        long room = seg.end >= 0 ? seg.size() - seg.done : n;
                        if (room <= 0) break;
                        if (n > room) n = (int) room;
                        part.seek(seg.done);
                        part.write(buf, 0, n);
                        // 分段临时件在 FUSE/外置存储上 close 后再由另一文件句柄合并，
                        // 极少数情况下尾部还在写回缓存里，合并会读到错位字节。
                        // 段尾强制落盘，保证 mergeParts 读到的是完整数据。
                        if (seg.done + n >= seg.size()) {
                            try { part.getFD().sync(); } catch (Exception ignored) {}
                        }
                        seg.done += n;
                        t.downloaded += n;
                    }
                    pos += n;
                }
                r.release(code != 200);
                if (gen != t.generation) return;
                if (seg.end < 0) {
                    synchronized (seg.lock) {
                        t.total = seg.start + seg.done;
                        seg.end = t.total - 1;
                    }
                    t.reconnecting = false;
                    return;
                }
                if (seg.done >= seg.size()) {
                    // 连接复用：干完本段不退出，切走最大未完成段的后一半继续跑
                    Segment next = takeTail(t);
                    if (next == null) return;
                    try { if (part != null) part.close(); } catch (Exception ignored) {}
                    part = new RandomAccessFile(partFile(t, next), "rw");
                    seg = next;
                    attempts = 0;
                    eofRetries = 0;
                    t.reconnecting = false;
                    continue;
                }
                // 流提前结束（声明长度 vs 实际字节不符）：允许 4 次短断重连，仍截断才判失败。
                eofRetries++;
                markReconnect(t);
                if (eofRetries > 4) {
                    fail(t, "文件大小与服务器声明不符（实际 " + seg.done + " 字节 / 声明 "
                            + t.total + " 字节），已保留断点可继续");
                    return;
                }
                attempts++;
                if (attempts > SEG_RETRY) {
                    splitOrFail(t, seg);
                    return;
                }
                Thread.sleep(backoff(attempts));
            } catch (Exception e) {
                if (gen != t.generation || t.stop) return;
                if (e instanceof HttpException && !((HttpException) e).retryable) {
                    fail(t, e.getMessage());
                    return;
                }
                if (isFatalNetwork(e)) {
                    fail(t, friendly(e));
                    return;
                }
                markReconnect(t);
                attempts++;
                if (attempts > SEG_RETRY) {
                    splitOrFail(t, seg);
                    return;
                }
                try {
                    Thread.sleep(backoff(attempts));
                } catch (InterruptedException ignored) {
                }
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) {}
                if (r != null) r.release(false);
            }
        }
        try {
            if (part != null) part.close();
        } catch (Exception ignored) {
        }
    }

    /**
     * 段重试预算耗尽：剩余区间足够大就一分为二，右半段交新 worker（独立重试预算）；
     * 剩余太小则保留断点判失败。
     */
    private void splitOrFail(Task t, Segment seg) {
        long remaining = seg.end - (seg.start + seg.done) + 1;
        if (remaining < MIN_SEG) {
            fail(t, "多次重试仍未完成：" + t.filename);
            return;
        }
        Segment right = splitRange(seg);
        // 左段区间被缩短，截断其临时件，去掉旧预分配的尾部零字节。
        File pf = partFile(t, seg);
        if (pf.exists()) {
            RandomAccessFile lp = null;
            try {
                lp = new RandomAccessFile(pf, "rw");
                lp.setLength(Math.max(0, seg.size()));
            } catch (IOException ignored) {
            } finally {
                try { if (lp != null) lp.close(); } catch (Exception ignored) {}
            }
        }
        synchronized (t.lock) {
            t.segments.add(right);
        }
        final int gen = t.generation;
        ioPool.execute(new Runnable() {
            public void run() {
                segmentLoop(t, right, gen);
            }
        });
    }

    /** 标记“正在自动重连”，让界面看到真实状态，而不是只剩 0 B/s。 */
    private void markReconnect(Task t) {
        if (!t.reconnecting) {
            t.reconnecting = true;
            fire(t);
        }
        t.reconnectCount++;
    }

    /** 跳过已下载前缀（服务器忽略 Range、返回整个文件时使用）。 */
    private static void skipFully(InputStream in, long bytes) throws IOException {
        byte[] buf = new byte[8192];
        long left = bytes;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new IOException("服务器返回的数据短于已下载前缀");
            left -= n;
        }
    }

    /** 解析 Content-Range: bytes 123-456/789 里的 123；解析不了返回 -1。 */
    private static long rangeStart(String contentRange) {
        if (contentRange == null) return -1;
        int space = contentRange.indexOf(' ');
        int dash = contentRange.indexOf('-', space + 1);
        if (space < 0 || dash < 0) return -1;
        try {
            return Long.parseLong(contentRange.substring(space + 1, dash).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /** 解析 Content-Range 里的总大小 789；* 或解析不了返回 -1。 */
    private static long rangeTotal(String contentRange) {
        if (contentRange == null) return -1;
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0) return -1;
        try {
            return Long.parseLong(contentRange.substring(slash + 1).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * 纯函数：把段剩余区间一分为二，左段保留已下载前缀，右段从 0 开始。
     * 测试可见，用于校验二分重分段的区间覆盖与续传计数。
     */
    public static Segment splitRange(Segment seg) {
        long remaining = seg.end - (seg.start + seg.done) + 1;
        long mid = seg.start + seg.done + remaining / 2;
        Segment right = new Segment(mid, seg.end, 0);
        seg.end = mid - 1;
        return right;
    }

    /**
     * 连接复用（IDM 式动态分段）：某条连接把手上这段干完，不退出线程，
     * 而是切走当前最大未完成段的后一半继续下，避免"某段早早下完、剩下的大段还在慢慢爬"。
     * 返回新段（从 mid 开始、已从原段尾部切走）；没有可切的返回 null。
     */
    private Segment takeTail(Task t) {
        if (!assistEnabled || !t.supportsRange || t.total <= 0 || t.streamSingle) return null;
        if (t.stop || !"running".equals(t.status)) return null;
        synchronized (t.lock) {
            Segment big = null;
            long bigRest = 0;
            for (Segment s : t.segments) {
                if (s.end < 0) continue;
                long rest = s.size() - s.done;
                if (rest > bigRest && rest >= 2 * MIN_TAIL) {
                    big = s;
                    bigRest = rest;
                }
            }
            if (big == null) return null;
            // 目标段可能正被另一条 worker 写入：锁住段对象再改 end/截断临时件，
            // 配合 segmentLoop 写回时的二次钳制，避免把两个段的字节写到同一段区间。
            synchronized (big.lock) {
                Segment right = splitRange(big);
                truncatePart(t, big);
                t.segments.add(right);
                return right;
            }
        }
    }

    /** 段区间被切短后，把它的临时件截到新区间长度，去掉预分配的尾部零字节。 */
    private void truncatePart(Task t, Segment seg) {
        File pf = partFile(t, seg);
        if (!pf.exists()) return;
        RandomAccessFile lp = null;
        try {
            lp = new RandomAccessFile(pf, "rw");
            lp.setLength(Math.max(0, seg.size()));
        } catch (IOException ignored) {
        } finally {
            try { if (lp != null) lp.close(); } catch (Exception ignored) {}
        }
    }

    private void monitor(Task t, int gen) {
        boolean alive = true;
        long warmupAt = System.currentTimeMillis() + EXPAND_WARMUP_MS;
        boolean expanded = false;
        while (alive && gen == t.generation) {
            alive = false;
            for (Segment s : t.segments) {
                if (s.end < 0 || s.done < s.size()) {
                    alive = true;
                    break;
                }
            }
            if (!alive) break;
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
            if (gen != t.generation) return;
            long now = System.currentTimeMillis();
            long dt = now - t.lastTick;
            if (dt >= 300) {
                double inst = Math.max(0, (t.downloaded - t.lastBytes) * 1000.0 / dt);
                // 慢速服务器常常“一批数据 + 一段静默”，瞬时值会闪成 0；做一点平滑，界面更稳。
                t.speed = t.speed <= 0 ? inst : (t.speed * 0.65 + inst * 0.35);
                t.lastBytes = t.downloaded;
                t.lastTick = now;
                if (now - t.lastSave > SAVE_INTERVAL_MS
                        || t.downloaded - t.lastSaveBytes > SAVE_INTERVAL_BYTES) {
                    t.lastSave = now;
                    t.lastSaveBytes = t.downloaded;
                    save(t);
                }
                fire(t);
            }
            if (!expanded && now >= warmupAt) {
                maybeExpand(t, gen);
                expanded = true;
            }
            if ("canceled".equals(t.status) || "error".equals(t.status)
                    || "paused".equals(t.status) || t.stop) break;
        }
        if (gen != t.generation) return;
        t.workersAlive = false;
        t.speed = 0;
        t.reconnecting = false;

        if (t.restart && "running".equals(t.status)) {
            t.restart = false;
            resetSingle(t);
            run(t);
            return;
        }
        if ("canceled".equals(t.status)) {
            fire(t);
            if (cb != null) cb.onFinished(t);
            return;
        }
        // fail() 会同时把 stop 置 true；必须先判 error，否则网络类失败会被
        // 下面的 stop/paused 分支吞掉，服务层收不到 onFinished，自动重试永远不触发。
        if ("error".equals(t.status)) {
            save(t);
            fire(t);
            if (cb != null) cb.onFinished(t);
            return;
        }
        if (t.stop || "paused".equals(t.status)) {
            save(t);
            fire(t);
            return;
        }
        if (complete(t)) {
            if (!mergeParts(t)) {
                long size = t.file().exists() ? t.file().length() : 0;
                t.status = "error";
                t.error = "文件合并不完整（实际 " + size + " 字节 / 声明 " + t.total
                        + " 字节），已保留断点可继续";
                save(t);
                fire(t);
                if (cb != null) cb.onFinished(t);
                return;
            }
            synchronized (t.lock) {
                closeQuiet(t);
            }
            finishArtifact(t);
        } else {
            long size = t.file().exists() ? t.file().length() : 0;
            if (t.total > 0 && size < t.total) {
                t.status = "error";
                t.error = "文件大小与服务器声明不符（实际 " + size + " 字节 / 声明 " + t.total
                        + " 字节），已保留断点可继续";
                save(t);
            } else {
                t.status = "error";
                if (t.error.length() == 0) t.error = "下载未完成，可继续";
            }
        }
        fire(t);
        if (cb != null) cb.onFinished(t);
    }

    /** 运行期扩段： warmed up 后，若段数未达上限且存在足够大的未完成段，二分最大段。 */
    private void maybeExpand(Task t, int gen) {
        if (!t.supportsRange) return;
        if (t.streamSingle) return;
        int cap = Math.max(1, Math.min(t.segmentsCount, MAX_SEGMENTS));
        synchronized (t.lock) {
            if (t.segments.size() >= cap) return;
            Segment big = null;
            long bigSize = 0;
            for (Segment s : t.segments) {
                if (s.end < 0 || s.done >= s.size()) continue;
                long sz = s.size() - s.done;
                if (sz > bigSize) { big = s; bigSize = sz; }
            }
            if (big == null || bigSize < 2 * MIN_SEG) return;
            // 必须锁住段对象：目标段可能仍有 worker 在写。切完后立刻把旧临时件截到
            // 新区间长度，否则 worker 已经写出的尾部会让 mergeParts 的长度核对失败。
            // worker 写回时也会在 seg.lock 内按新 end 再钳制一次。
            synchronized (big.lock) {
                // 选段时读到的 done 可能已经变化，锁内重新计算剩余区间，避免切出 start > end 的空段。
                long rest = big.size() - big.done;
                if (rest < 2 * MIN_SEG) return;
                long mid = big.start + big.done + rest / 2;
                Segment right = new Segment(mid, big.end, 0);
                big.end = mid - 1;
                truncatePart(t, big);
                t.segments.add(right);
                ioPool.execute(new Runnable() {
                    public void run() {
                        segmentLoop(t, right, gen);
                    }
                });
            }
        }
    }

    /** 把各段临时件按区间顺序合并成成品文件，合并成功后删除段临时件。 */
    private boolean mergeParts(Task t) {
        File f = t.file();
        RandomAccessFile out = null;
        try {
            out = new RandomAccessFile(f, "rw");
            if (t.total > 0) out.setLength(t.total);
            byte[] buf = new byte[CHUNK];
            for (Segment s : t.segments) {
                File pf = partFile(t, s);
                if (!pf.exists()) return false;
                long sz = pf.length();
                if (sz != s.size()) return false;
                RandomAccessFile in = new RandomAccessFile(pf, "r");
                try {
                    long off = 0;
                    while (off < sz) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, sz - off));
                        if (n < 0) break;
                        out.seek(s.start + off);
                        out.write(buf, 0, n);
                        off += n;
                    }
                    if (off != sz) return false;
                } finally {
                    try { in.close(); } catch (Exception ignored) {}
                }
                // debug: keep parts for verification
                // pf.delete();
            }
            try { out.getFD().sync(); } catch (Exception ignored) {}
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            try { if (out != null) out.close(); } catch (Exception ignored) {}
        }
    }

    /** 成品校验：文件头判错误页 / 定真实扩展名 / 长度核对。 */
    private void finishArtifact(Task t) {
        File f = t.file();
        String oldName = t.filename;
        File oldState = t.stateFile();
        if (!f.exists()) {
            fail(t, "临时文件不存在");
            return;
        }
        byte[] head = readHead(f, 64);
        if (looksLikeErrorPage(head)) {
            String name = f.getName();
            synchronized (t.lock) {
                closeQuiet(t);
            }
            f.delete();
            deleteParts(t, oldName);
            t.status = "error";
            t.error = MSG_ERROR_PAGE;
            t.filename = name;
            save(t);
            return;
        }

        String magicExt = sniffExt(head);
        String ext = t.ext;
        if (ext.length() == 0 || (magicExt != null && FileNameUtil.isJunkExt(ext))) {
            if (magicExt != null) ext = magicExt;
        }
        if (ext.length() == 0) ext = "bin";
        t.ext = ext;

        String newName = ensureExt(t.filename, ext);
        if (!newName.equals(t.filename)) {
            File renamed = new File(dir, newName);
            if (renamed.exists()) {
                newName = freeName(t, newName);
                renamed = new File(dir, newName);
            }
            if (f.renameTo(renamed)) {
                t.filename = newName;
                f = renamed;
            }
        }

        long size = f.length();
        if (t.total > 0 && size != t.total) {
            t.status = "error";
            t.error = "文件大小与服务器声明不符（实际 " + size + " 字节 / 声明 " + t.total
                    + " 字节），已保留断点可继续";
            save(t);
            return;
        }
        t.total = size;
        t.downloaded = size;
        t.status = "done";
        t.error = "";
        // 成品已经合并、长度校验通过，分片临时件不再需要；保留它们会让大文件
        // 在下载目录里多占一整份空间。发布失败也能直接用成品重试，不需要分片。
        deleteParts(t, oldName);
        // 不要提前删状态：发布到相册/云匣失败时，任务要能凭这条 done 记录
        // 直接重试发布，而不是重新下载一遍。
        save(t);
        if (oldState.exists() && !oldState.equals(t.stateFile())) {
            oldState.delete();
            new File(oldState.getAbsolutePath() + STATE_BACKUP).delete();
        }
    }

    private void resetSingle(Task t) {
        synchronized (t.lock) {
            t.supportsRange = false;
            t.segments.clear();
            t.segments.add(new Segment(0, t.total - 1, 0));
            t.downloaded = 0;
            try {
                if (t.raf == null) t.raf = new RandomAccessFile(t.file(), "rw");
                t.raf.setLength(0);
                if (t.total > 0) t.raf.setLength(t.total);
            } catch (Exception ignored) {
            }
        }
        fire(t);
    }

    private boolean complete(Task t) {
        if (t.segments.isEmpty()) return false;
        for (Segment s : t.segments) {
            if (s.end < 0 || s.done < s.size()) return false;
        }
        return true;
    }

    // ---------------------------------------------------------------- m3u8 接入
    private void startM3u8(final Task t, Probe p) {
        // 强杀重启后，先从 sidecar 恢复文件名 / referer / cookie 等元数据。
        File sf = t.stateFile();
        if (sf.exists()) {
            try {
                Task s = parse(sf);
                if (s != null) {
                    t.filename = s.filename;
                    t.title = s.title;
                    t.ext = s.ext;
                    t.kind = s.kind;
                    t.referer = s.referer;
                    t.cookie = s.cookie;
                    t.total = s.total;
                    t.segments.clear();
                    t.segments.addAll(s.segments);
                }
            } catch (Exception ignored) {
            }
        }
        t.status = "running";
        fire(t);
        final M3u8Downloader dl = new M3u8Downloader(fetcher, dir, t, new M3u8Downloader.Listener() {
            public void onProgress(Task task) {
                saveThrottled(task);
                fire(task);
            }

            public void onDone(Task task) {
                finishM3u8(task);
            }

            public void onError(Task task, String msg) {
                fail(task, msg);
                fire(task);
                if (cb != null) cb.onFinished(task);
            }
        });
        ioPool.execute(new Runnable() {
            public void run() {
                dl.run();
            }
        });
    }

    /** m3u8 拼接完成后的成品校验（与普通下载同一套规则）。 */
    private void finishM3u8(Task t) {
        File f = t.file();
        File oldState = t.stateFile();
        if (!f.exists() || f.length() == 0) {
            fail(t, "m3u8 下载失败：没有拿到可播放的分片");
            fire(t);
            if (cb != null) cb.onFinished(t);
            return;
        }
        byte[] head = readHead(f, 64);
        if (looksLikeErrorPage(head)) {
            f.delete();
            t.status = "error";
            t.error = MSG_ERROR_PAGE;
            save(t);
            fire(t);
            if (cb != null) cb.onFinished(t);
            return;
        }
        String magicExt = sniffExt(head);
        String ext = t.ext;
        if (ext.length() == 0 || (magicExt != null && FileNameUtil.isJunkExt(ext))) {
            if (magicExt != null) ext = magicExt;
        }
        if (ext.length() == 0) ext = "bin";
        t.ext = ext;
        String newName = ensureExt(t.filename, ext);
        if (!newName.equals(t.filename)) {
            File renamed = new File(t.destDir, newName);
            if (renamed.exists()) {
                newName = freeName(t, newName);
                renamed = new File(t.destDir, newName);
            }
            if (f.renameTo(renamed)) {
                t.filename = newName;
                f = renamed;
            }
        }
        t.total = f.length();
        t.downloaded = f.length();
        t.status = "done";
        t.error = "";
        // 保留 done 状态到发布成功；发布失败时任务仍能定位到成品并重试保存。
        save(t);
        if (oldState.exists() && !oldState.equals(t.stateFile())) {
            oldState.delete();
            new File(oldState.getAbsolutePath() + STATE_BACKUP).delete();
        }
        fire(t);
        if (cb != null) cb.onFinished(t);
    }

    // ---------------------------------------------------------------- 控制
    public void pause(Task t) {
        if (!"running".equals(t.status) && !"preparing".equals(t.status) && !"pending".equals(t.status)) return;
        t.status = "paused";
        t.stop = true;
        save(t);
        fire(t);
    }

    public void resume(Task t) {
        if (!"paused".equals(t.status) && !"error".equals(t.status) && !"running".equals(t.status)) return;
        t.error = "";
        t.stop = false;
        // 失败/暂停/进程被杀后恢复：先换代释放运行标记，旧线程会在下一次
        // gen 检查时退出，不会和新线程同时写同一分段。
        // 强杀恢复时状态可能还是 running；这里先降回 paused，否则 start()
        // 会因为 status=running 直接 return，界面显示“进行中”但永远 0 B/s。
        synchronized (t.lock) {
            if (t.workersAlive) {
                t.generation++;
                t.workersAlive = false;
            }
        }
        if ("running".equals(t.status)) t.status = "paused";
        if ("bt".equals(t.kind)) {
            t.status = "pending";
            start(t);
            return;
        }
        if ("m3u8".equals(t.kind)) {
            start(t);
            return;
        }
        if (t.segments.isEmpty() || "pending".equals(t.status)) {
            start(t);
            return;
        }
        // 失败后重试不能直接 run(t) 复用内存里的旧 ETag/旧分段：
        // 远端可能已经换文件，直接跑只会在 segmentLoop 里再失败一次。
        // 统一回到 start(t) 重新探测，让 tryResume 决定续传还是清空重下。
        start(t);
    }

    public void cancel(Task t) {
        t.status = "canceled";
        t.stop = true;
        t.generation++;
        synchronized (t.lock) {
            closeQuiet(t);
            File f = t.file();
            File s = t.stateFile();
            File b = t.stateBackup();
            if (f.exists()) f.delete();
            if (s.exists()) s.delete();
            if (b.exists()) b.delete();
            for (Segment seg : t.segments) {
                File pf = partFile(t, seg);
                if (pf.exists()) pf.delete();
            }
        }
        fire(t);
    }

    public void remove(Task t) {
        cancel(t);
    }

    // ---------------------------------------------------------------- 探测
    public static class Probe {
        public long total = -1;
        public boolean ranges;
        public String filename = "";
        public String etag = "";
        public String contentType = "";
    }

    private Probe probe(Task t) throws IOException {
        long started = System.currentTimeMillis();
        Probe p;
        // 第一优先：Range 0-0 快速拿总大小；只给 3.2 秒连接 / 4.2 秒读。
        try {
            p = probeOnce(t, true);
            if (p != null) return p;
        } catch (IOException e) {
            if (isFatalNetwork(e)
                    || (e instanceof HttpException && !((HttpException) e).retryable)) throw e;
            // 已经卡了超过 1.2 秒就不再串行等第二次 GET：直接开下，首个分段响应会补齐真实大小。
            if (System.currentTimeMillis() - started > 1200) return unknownProbe(t);
        }
        // 第二优先：Range 被明确拒绝或刚连就失败时，用普通 GET 只读响应头。
        try {
            p = probeOnce(t, false);
            if (p != null) return p;
        } catch (IOException e) {
            if (isFatalNetwork(e)
                    || (e instanceof HttpException && !((HttpException) e).retryable)) throw e;
        }
        // 探测失败不等于下载失败：返回未知大小，让任务先跑起来。
        return unknownProbe(t);
    }

    private static Probe unknownProbe(Task t) {
        Probe unknown = new Probe();
        unknown.filename = nameFromUrl(t.url);
        return unknown;
    }

    /**
     * 单次探测；返回 null 表示服务器明确拒绝 Range（调用方会改普通 GET）。
     * 探测阶段一律短超时，且不读 body。
     */
    private Probe probeOnce(Task t, boolean range) throws IOException {
        Probe p = new Probe();
        Channel.Response r = null;
        try {
            r = Channel.fetch(t.url, t.referer, t.cookie, t.ua,
                    range ? "bytes=0-0" : null,
                    PROBE_CONNECT_TIMEOUT_MS, PROBE_READ_TIMEOUT_MS);
            int code = r.code;
            if (range && (code == 400 || code == 405 || code == 416 || code == 501)) {
                return null; // 明确不支持 Range，交给普通 GET 探测
            }
            if (code != 200 && code != 206) {
                if (fatalCode(code)) throw new HttpException(code, httpMessage(code), false);
                throw new HttpException(code, httpMessage(code), true);
            }
            if (code == 206) {
                p.ranges = true;
                String cr = r.contentRange;
                if (cr != null) {
                    int slash = cr.lastIndexOf('/');
                    if (slash >= 0) {
                        try {
                            p.total = Long.parseLong(cr.substring(slash + 1).trim());
                        } catch (Exception ignored) {
                        }
                    }
                }
            } else {
                // 200 表示服务器忽略了 Range；不再按 Accept-Ranges 盲目拆 16 段，
                // 避免 16 条连接各自从 0 开始空跑。真实支持 Range 的服务器会回 206。
                p.ranges = false;
                p.total = r.contentLength;
            }
            p.contentType = normalizeType(r.contentType);
            p.filename = nameFromDisposition(r.disposition);
            p.etag = r.etag == null ? "" : r.etag;
            if (p.filename.length() == 0) p.filename = nameFromUrl(t.url);
            return p;
        } finally {
            if (r != null) r.release(false);
        }
    }

    // ---------------------------------------------------------------- 连接通道
    /**
     * 轻量 HTTP 通道：http 走裸 Socket 连接池（Keep-Alive 复用 + TCP_NODELAY），
     * https 回退 HttpURLConnection。probe 不读响应体；段请求读完 body 后按保活策略归还连接。
     */
    /** 头部值去掉 CR/LF，防止从网页/分享参数带进来的换行拼出额外请求头。 */
    static String headerSafe(String s) {
        if (s == null) return "";
        return s.replace('\r', ' ').replace('\n', ' ');
    }

    static class Channel {
        private static final Object POOL_LOCK = new Object();
        private static final HashMap<String, Deque<Socket>> POOL = new HashMap<>();

        static class Response {
            int code;
            String contentType = "";
            String etag = "";
            String contentRange = "";
            String disposition = "";
            String acceptRanges = "";
            String location = "";
            long contentLength = -1;
            InputStream body;
            Socket socket;
            boolean pooled;

            /** body 读完后归还连接；fullyConsumed=false 表示连接不可复用，直接关闭。 */
            void release(boolean fullyConsumed) {
                if (body != null) try { body.close(); } catch (Exception ignored) {}
                body = null;
                if (socket == null) return;
                if (pooled && fullyConsumed) {
                    Channel.returnSocket(socket);
                } else {
                    try { socket.close(); } catch (Exception ignored) {}
                }
                socket = null;
            }
        }

        static Response fetch(String url, String referer, String cookie, String ua, String range,
                              int connectMs, int readMs) throws IOException {
            URL u = new URL(url);
            for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
                Response r;
                if (u.getProtocol().equalsIgnoreCase("https")) {
                    r = fetchHttps(u, referer, cookie, ua, range, connectMs, readMs);
                } else {
                    r = fetchHttp(u, referer, cookie, ua, range, connectMs, readMs);
                }
                if (isRedirectCode(r.code) && r.location != null && r.location.length() > 0) {
                    URL next = new URL(u, r.location);
                    r.release(false);
                    if (!"http".equalsIgnoreCase(next.getProtocol())
                            && !"https".equalsIgnoreCase(next.getProtocol())) {
                        throw new IOException("重定向到了不支持的协议：" + next.getProtocol());
                    }
                    // 跨站重定向不转发 Cookie/Referer，避免私人站点的登录票据被带到第三方 CDN。
                    if (!next.getHost().equalsIgnoreCase(u.getHost())) {
                        cookie = "";
                        referer = "";
                    }
                    u = next;
                    continue;
                }
                return r;
            }
            throw new IOException("重定向次数过多");
        }

        private static boolean isRedirectCode(int code) {
            return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
        }

        private static Response fetchHttp(URL u, String referer, String cookie, String ua, String range,
                                          int connectMs, int readMs) throws IOException {
            String host = u.getHost();
            int port = u.getPort() == -1 ? 80 : u.getPort();
            String key = host + ":" + port;
            Socket s = borrow(key, host, port, connectMs);
            s.setSoTimeout(readMs);
            String path = u.getPath() + (u.getQuery() != null ? "?" + u.getQuery() : "");
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append(port == 80 ? "" : ":" + port).append("\r\n");
            req.append("User-Agent: ").append(headerSafe(ua == null || ua.length() == 0 ? UA : ua)).append("\r\n");
            req.append("Accept: */*\r\n");
            req.append("Accept-Encoding: identity\r\n");
            if (referer != null && referer.length() > 0) req.append("Referer: ").append(headerSafe(referer)).append("\r\n");
            if (cookie != null && cookie.length() > 0) req.append("Cookie: ").append(headerSafe(cookie)).append("\r\n");
            if (range != null) req.append("Range: ").append(headerSafe(range)).append("\r\n");
            // 稳定性优先：不复用裸 Socket。断流/丢包后复用旧连接很容易把上一条响应的
            // 残余字节带进下一条，表现为“续传后文件内容错位”；16 段并发本身已够快。
            req.append("Connection: close\r\n\r\n");
            try {
                s.getOutputStream().write(req.toString().getBytes("ISO-8859-1"));
                s.getOutputStream().flush();

                BufferedInputStream bis = new BufferedInputStream(s.getInputStream());
                String statusLine = readHeaderLine(bis);
                if (statusLine == null) throw new IOException("空响应");
                Response resp = new Response();
                try {
                    resp.code = Integer.parseInt(statusLine.split(" ")[1]);
                } catch (Exception e) {
                    throw new IOException("响应状态无法解析: " + statusLine);
                }
                String line;
                boolean chunked = false;
                boolean keepAlive = true;
                while ((line = readHeaderLine(bis)) != null && line.length() > 0) {
                    int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    String k = line.substring(0, colon).trim();
                    String v = line.substring(colon + 1).trim();
                    if ("Content-Type".equalsIgnoreCase(k)) resp.contentType = v;
                    else if ("ETag".equalsIgnoreCase(k)) resp.etag = v;
                    else if ("Content-Range".equalsIgnoreCase(k)) resp.contentRange = v;
                    else if ("Content-Disposition".equalsIgnoreCase(k)) resp.disposition = v;
                    else if ("Accept-Ranges".equalsIgnoreCase(k)) resp.acceptRanges = v;
                    else if ("Location".equalsIgnoreCase(k)) resp.location = v;
                    else if ("Connection".equalsIgnoreCase(k)
                            && v.toLowerCase().contains("close")) keepAlive = false;
                    else if ("Transfer-Encoding".equalsIgnoreCase(k)
                            && v.toLowerCase().contains("chunked")) chunked = true;
                    else if ("Content-Length".equalsIgnoreCase(k)) {
                        try { resp.contentLength = Long.parseLong(v); } catch (Exception ignored) {}
                    }
                }
                resp.body = chunked ? new ChunkedInputStream(bis) : bis;
                resp.socket = s;
                // 由于请求固定 Connection: close，裸 Socket 一律不回收。
                resp.pooled = false;
                return resp;
            } catch (IOException e) {
                try { s.close(); } catch (Exception ignored) {}
                throw e;
            }
        }

        /** 按字节读一行 header（\r\n 或 \n），不吞 body 字节。 */
        private static String readHeaderLine(BufferedInputStream in) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) >= 0) {
                if (b == '\n') break;
                if (b != '\r') line.write(b);
            }
            if (b < 0 && line.size() == 0) return null;
            return new String(line.toByteArray(), "ISO-8859-1");
        }

        /**
         * HTTP/1.1 chunked 解码。部分 CDN 对大文件不回 Content-Length，
         * 直接返回 chunked；不解析会把 chunk 长度行当文件内容写进去，表现为下载损坏/断流。
         */
        static class ChunkedInputStream extends InputStream {
            private final InputStream in;
            private long remaining;
            private boolean eof;

            ChunkedInputStream(InputStream in) {
                this.in = in;
            }

            public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xff;
            }

            public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                if (eof) return -1;
                if (remaining == 0 && !nextChunk()) return -1;
                int n = in.read(b, off, (int) Math.min(len, remaining));
                if (n < 0) throw new IOException("chunked 响应提前结束");
                remaining -= n;
                if (remaining == 0) consumeCrlf();
                return n;
            }

            private boolean nextChunk() throws IOException {
                String line = readAsciiLine();
                if (line == null) throw new IOException("chunked 响应缺少块长度");
                int semi = line.indexOf(';');
                String sizeText = (semi >= 0 ? line.substring(0, semi) : line).trim();
                long size;
                try {
                    size = Long.parseLong(sizeText, 16);
                } catch (Exception e) {
                    throw new IOException("chunked 块长度无法解析: " + line);
                }
                if (size == 0) {
                    // 读完 trailer，保持 keep-alive 连接干净
                    while (true) {
                        String trailer = readAsciiLine();
                        if (trailer == null || trailer.length() == 0) break;
                    }
                    eof = true;
                    return false;
                }
                remaining = size;
                return true;
            }

            private void consumeCrlf() throws IOException {
                int b = in.read();
                if (b == '\n') return;
                if (b == '\r') {
                    int n = in.read();
                    if (n == '\n') return;
                }
                throw new IOException("chunked 块结束标记异常");
            }

            private String readAsciiLine() throws IOException {
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                int b;
                while ((b = in.read()) >= 0) {
                    if (b == '\n') break;
                    if (b != '\r') line.write(b);
                }
                if (b < 0 && line.size() == 0) return null;
                return new String(line.toByteArray(), "ISO-8859-1");
            }
        }

        private static Response fetchHttps(URL u, String referer, String cookie, String ua, String range,
                                           int connectMs, int readMs) throws IOException {
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            // 重定向统一由 Channel.fetch 处理，http→https 才能安全跟过去。
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(connectMs);
            c.setReadTimeout(readMs);
            c.setRequestProperty("User-Agent", headerSafe(ua == null || ua.length() == 0 ? UA : ua));
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Encoding", "identity");
            if (referer != null && referer.length() > 0) c.setRequestProperty("Referer", headerSafe(referer));
            if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", headerSafe(cookie));
            if (range != null) c.setRequestProperty("Range", headerSafe(range));
            Response resp = new Response();
            resp.code = c.getResponseCode();
            resp.contentType = c.getContentType();
            resp.etag = c.getHeaderField("ETag");
            resp.contentRange = c.getHeaderField("Content-Range");
            resp.disposition = c.getHeaderField("Content-Disposition");
            resp.acceptRanges = c.getHeaderField("Accept-Ranges");
            resp.location = c.getHeaderField("Location");
            resp.contentLength = c.getContentLength();
            resp.body = resp.code >= 400 ? c.getErrorStream() : c.getInputStream();
            resp.socket = null;
            resp.pooled = false;
            // 连接不可在裸通道里归还；body 关闭后由 HttpURLConnection 连接池复用。
            return resp;
        }

        private static Socket borrow(String key, String host, int port, int connectMs) throws IOException {
            String poolKey = key;
            try {
                // 池按远端 IP 存；借用时也换算成 IP，域名链接才能真正命中复用连接。
                poolKey = java.net.InetAddress.getByName(host).getHostAddress() + ":" + port;
            } catch (Exception ignored) {
            }
            synchronized (POOL_LOCK) {
                Deque<Socket> dq = POOL.get(poolKey);
                if (dq != null) {
                    Socket s = dq.pollFirst();
                    if (s != null && !s.isClosed() && s.isConnected()) return s;
                }
            }
            Socket s = new Socket();
            s.setTcpNoDelay(true);
            s.connect(new java.net.InetSocketAddress(host, port), connectMs);
            return s;
        }

        private static void returnSocket(Socket s) {
            if (s == null || s.isClosed()) return;
            String key;
            try {
                String host = s.getInetAddress().getHostAddress();
                key = host + ":" + s.getPort();
            } catch (Exception e) {
                try { s.close(); } catch (Exception ignored) {}
                return;
            }
            synchronized (POOL_LOCK) {
                Deque<Socket> dq = POOL.get(key);
                if (dq == null) { dq = new LinkedList<>(); POOL.put(key, dq); }
                if (dq.size() < MAX_SEGMENTS) dq.addLast(s);
                else try { s.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static HttpURLConnection open(String url, String referer, String cookie, String ua, String range)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setRequestProperty("User-Agent", headerSafe(ua == null || ua.length() == 0 ? UA : ua));
        c.setRequestProperty("Accept", "*/*");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (referer != null && referer.length() > 0) c.setRequestProperty("Referer", headerSafe(referer));
        if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", headerSafe(cookie));
        if (range != null) c.setRequestProperty("Range", headerSafe(range));
        return c;
    }

    // ---------------------------------------------------------------- 类型 / 扩展名判定
    static boolean isM3u8(String url, String contentType) {
        String u = url == null ? "" : url.toLowerCase();
        if (u.contains(".m3u8")) return true;
        if (contentType != null && contentType.contains("mpegurl")) return true;
        return false;
    }

    static boolean rejectedType(String contentType, String filename) {
        if (contentType == null) return false;
        String l = contentType.toLowerCase().trim();
        if (isTextTarget(filename)) return false;
        if (l.startsWith("text/html")) return true;
        if (l.startsWith("application/json")) return true;
        if (l.startsWith("text/javascript") || l.startsWith("application/javascript")) return true;
        if (l.startsWith("text/plain")) return true;
        return false;
    }

    private static boolean isTextTarget(String filename) {
        String e = extOfName(filename);
        return e.equals("txt") || e.equals("csv") || e.equals("md") || e.equals("log")
                || e.equals("srt") || e.equals("json") || e.equals("xml");
    }

    static String extFromContentType(String ct) {
        if (ct == null) return "";
        String l = ct.toLowerCase().trim();
        int semi = l.indexOf(';');
        if (semi >= 0) l = l.substring(0, semi).trim();
        if (l.startsWith("image/")) {
            if (l.equals("image/jpeg") || l.equals("image/jpg")) return "jpg";
            if (l.equals("image/png")) return "png";
            if (l.equals("image/gif")) return "gif";
            if (l.equals("image/webp")) return "webp";
            if (l.equals("image/svg+xml")) return "svg";
            if (l.equals("image/heic") || l.equals("image/heif")) return "heic";
            if (l.equals("image/bmp")) return "bmp";
            if (l.equals("image/tiff")) return "tiff";
        }
        if (l.startsWith("audio/")) {
            if (l.equals("audio/mp4") || l.equals("audio/x-m4a")) return "m4a";
            if (l.equals("audio/mpeg") || l.equals("audio/mp3") || l.equals("audio/x-mpeg")) return "mp3";
            if (l.equals("audio/aac")) return "aac";
            if (l.equals("audio/opus")) return "opus";
            if (l.equals("audio/ogg") || l.equals("application/ogg")) return "ogg";
            if (l.equals("audio/flac") || l.equals("audio/x-flac")) return "flac";
            if (l.equals("audio/wav") || l.equals("audio/x-wav") || l.equals("audio/wave")) return "wav";
            if (l.equals("audio/x-ms-wma")) return "wma";
        }
        if (l.startsWith("video/")) {
            if (l.equals("video/mp4")) return "mp4";
            if (l.equals("video/quicktime")) return "mov";
            if (l.equals("video/x-flv")) return "flv";
            if (l.equals("video/mp2t")) return "ts";
            if (l.equals("video/x-matroska")) return "mkv";
            if (l.equals("video/webm")) return "webm";
            if (l.equals("video/x-msvideo")) return "avi";
            if (l.equals("video/3gpp")) return "3gp";
            if (l.equals("video/x-ms-wmv") || l.equals("video/x-ms-asf")
                    || l.equals("application/vnd.ms-asf") || l.equals("application/x-ms-asf")) return "wmv";
            if (l.equals("application/vnd.apple.mpegurl") || l.equals("application/x-mpegurl")
                    || l.equals("audio/mpegurl") || l.equals("audio/x-mpegurl")) return "m3u8";
        }
        switch (l) {
            case "application/pdf": return "pdf";
            case "application/zip":
            case "application/x-zip-compressed": return "zip";
            case "application/x-rar-compressed": return "rar";
            case "application/x-7z-compressed": return "7z";
            case "application/x-tar": return "tar";
            case "application/gzip":
            case "application/x-gzip": return "gz";
            case "application/x-bzip2": return "bz2";
            case "application/x-xz": return "xz";
            case "application/epub+zip": return "epub";
            case "application/vnd.android.package-archive": return "apk";
            case "application/msword": return "doc";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document": return "docx";
            case "application/vnd.ms-excel": return "xls";
            case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": return "xlsx";
            case "application/vnd.ms-powerpoint": return "ppt";
            case "application/vnd.openxmlformats-officedocument.presentationml.presentation": return "pptx";
            case "application/json": return "json";
            case "application/xml": return "xml";
            case "text/html": return "html";
            case "text/plain": return "txt";
            case "text/csv": return "csv";
            case "application/x-subrip":
            case "text/srt": return "srt";
            case "application/vnd.apple.mpegurl": return "m3u8";
            default: return "";
        }
    }

    /** 按文件头判定真实类型，返回扩展名（不含点），识别不出返回 null。 */
    /** 最近一次 ffmpeg 转码的 stderr，仅用于失败原因排查。 */
    public static volatile String lastFfmpegLog = "";

    static String sniffExt(byte[] b) {
        if (b == null || b.length < 4) return null;
        if (b.length >= 12 && b[4] == 0x66 && b[5] == 0x74 && b[6] == 0x79 && b[7] == 0x70) {
            String brand = new String(b, 8, Math.min(4, b.length - 8)).toLowerCase();
            return brand.startsWith("m4a") ? "m4a" : "mp4";
        }
        if (b[0] == 0x25 && b[1] == 0x50 && b[2] == 0x44 && b[3] == 0x46) return "pdf";
        if (b[0] == 0x50 && b[1] == 0x4B) return "zip";
        if (b[0] == 0x52 && b[1] == 0x61 && b[2] == 0x72) return "rar";
        if (b.length >= 4 && b[0] == 0x37 && b[1] == 0x7A && b[2] == (byte) 0xBC && b[3] == (byte) 0xAF) return "7z";
        if (b[0] == 0x1A && b[1] == 0x45 && b[2] == (byte) 0xDF && b[3] == (byte) 0xA3) return "mkv";
        if (b[0] == 0x49 && b[1] == 0x44 && b[2] == 0x33) return "mp3";
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0) return "mp3";
        if (b[0] == 0x66 && b[1] == 0x4C && b[2] == 0x61 && b[3] == 0x63) return "flac";
        if (b[0] == 0x4F && b[1] == 0x67 && b[2] == 0x67 && b[3] == 0x53) return "ogg";
        if (b[0] == 0x52 && b[1] == 0x49 && b[2] == 0x46 && b[3] == 0x46
                && b.length >= 12 && b[8] == 0x41 && b[9] == 0x56 && b[10] == 0x49) return "avi";
        // ASF 头 GUID 30 26 B2 75 8E 66 CF 11 A6 D9 00 AA 00 62 CE 6C（wmv / wma 共用）
        if (b.length >= 16 && (b[0] & 0xFF) == 0x30 && (b[1] & 0xFF) == 0x26
                && (b[2] & 0xFF) == 0xB2 && (b[3] & 0xFF) == 0x75 && (b[4] & 0xFF) == 0x8E
                && (b[5] & 0xFF) == 0x66 && (b[6] & 0xFF) == 0xCF && (b[7] & 0xFF) == 0x11
                && (b[8] & 0xFF) == 0xA6 && (b[9] & 0xFF) == 0xD9 && (b[10] & 0xFF) == 0x00
                && (b[11] & 0xFF) == 0xAA && (b[12] & 0xFF) == 0x00 && (b[13] & 0xFF) == 0x62
                && (b[14] & 0xFF) == 0xCE && (b[15] & 0xFF) == 0x6C) return "wmv";
        return null;
    }

    /** 文件头是否为网页/接口错误页。 */
    static boolean looksLikeErrorPage(byte[] b) {
        if (b == null || b.length == 0) return false;
        int i = 0;
        while (i < b.length && b[i] <= 0x20) i++;
        if (i >= b.length) return false;
        String head = new String(b, i, Math.min(b.length - i, 64), java.nio.charset.StandardCharsets.UTF_8)
                .trim().toLowerCase();
        if (head.startsWith("<!doctype") || head.startsWith("<html") || head.startsWith("<!do")) return true;
        if (b[i] == '{' || b[i] == '[') {
            for (int j = i; j < Math.min(b.length, i + 64); j++) {
                if (b[j] == '"') return true;
            }
        }
        return false;
    }

    private static byte[] readHead(File f, int n) {
        java.io.RandomAccessFile r = null;
        try {
            r = new java.io.RandomAccessFile(f, "r");
            byte[] b = new byte[n];
            int got = r.read(b);
            if (got < 0) return new byte[0];
            if (got < n) {
                byte[] trim = new byte[got];
                System.arraycopy(b, 0, trim, 0, got);
                return trim;
            }
            return b;
        } catch (Exception e) {
            return new byte[0];
        } finally {
            try { if (r != null) r.close(); } catch (Exception ignored) {}
        }
    }

    static String extOfName(String name) {
        return FileNameUtil.extOf(name);
    }

    static String applyExt(String name, String ext) {
        return FileNameUtil.applyExt(name, ext);
    }

    private static String ensureExt(String name, String ext) {
        return FileNameUtil.ensureExt(name, ext);
    }

    private static String normalizeType(String ct) {
        if (ct == null) return "";
        int semi = ct.indexOf(';');
        return (semi >= 0 ? ct.substring(0, semi) : ct).trim();
    }

    private static String nameFromDisposition(String cd) {
        return FileNameUtil.fromDisposition(cd);
    }

    public static String nameFromUrl(String url) {
        return FileNameUtil.fromUrl(url);
    }

    public static String safe(String name) {
        return FileNameUtil.clean(name);
    }

    /** 段临时件：<文件名>.p<段起始偏移>，续传按偏移匹配。 */
    private File partFile(Task t, Segment seg) {
        return new File(t.destDir, t.filename + ".p" + seg.start);
    }

    /**
     * 合并完成且成品校验通过后，分片临时件已经没有价值；旧版这里留着调试，
     * 导致大文件下载会额外占一整份磁盘。按当前文件名/旧文件名分别清理，避免改名后漏删。
     */
    private void deleteParts(Task t, String baseName) {
        if (t == null || baseName == null || baseName.length() == 0) return;
        // Windows 上空闲文件句柄释放有延迟；Android 上 unlink 通常立即成功。
        // 两轮清理保证测试台和真机都不会因为时机关闭漏掉分片。
        for (int round = 0; round < 2; round++) {
            boolean remaining = false;
            for (Segment s : t.segments) {
                File pf = new File(t.destDir, baseName + ".p" + s.start);
                try {
                    if (pf.exists()) {
                        if (!pf.delete()) remaining = true;
                    }
                } catch (Exception ignored) {
                    remaining = true;
                }
            }
            if (!remaining) return;
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 当前默认文件名下的状态是否真的属于这个任务（同 id），防止误删别人的断点。 */
    private boolean stateBelongs(Task t) {
        if (t == null || t.id == null) return false;
        File[] candidates = new File[]{t.stateFile(), t.stateBackup()};
        for (File f : candidates) {
            if (f == null || !f.exists()) continue;
            try {
                Task s = parse(f);
                if (s != null && t.id.equals(s.id)) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    /** 同一任务确定要重下时，清掉旧状态/成品/分片，保留文件名和 id。 */
    private void discardForFresh(Task t) {
        synchronized (t.lock) {
            closeQuiet(t);
            try {
                File f = t.file();
                if (f.exists()) f.delete();
            } catch (Exception ignored) {}
            try {
                File s = t.stateFile();
                if (s.exists()) s.delete();
            } catch (Exception ignored) {}
            try {
                File b = t.stateBackup();
                if (b.exists()) b.delete();
            } catch (Exception ignored) {}
            deleteAllParts(t, t.filename);
            t.segments.clear();
            t.downloaded = 0;
            t.publicUri = null;
            t.error = "";
        }
    }

    /** 删除某个成品名下所有数字后缀分片（不依赖当前 segments 是否还保留旧布局）。 */
    private void deleteAllParts(Task t, String baseName) {        if (t == null || baseName == null || baseName.length() == 0) return;
        deleteParts(t, baseName);
        File[] files = dir.listFiles();
        if (files == null) return;
        String prefix = baseName + ".p";
        for (File f : files) {
            String n = f.getName();
            if (!n.startsWith(prefix)) continue;
            String tail = n.substring(prefix.length());
            if (tail.length() == 0) continue;
            boolean digits = true;
            for (int i = 0; i < tail.length(); i++) {
                if (tail.charAt(i) < '0' || tail.charAt(i) > '9') {
                    digits = false;
                    break;
                }
            }
            if (digits) {
                try { f.delete(); } catch (Exception ignored) {}
            }
        }
    }

    /** 自适应段数：不支持 Range → 1；小文件（<2MB）单流；其余按容量起步，上限 cap。 */
    public static int planCount(long total, boolean ranges) {
        return planCount(total, ranges, MAX_SEGMENTS);
    }

    public static int planCount(long total, boolean ranges, int cap) {
        if (!ranges || total <= 0) return 1;
        int c = Math.max(1, Math.min(cap, MAX_SEGMENTS));
        int n;
        if (total < 2L * 1024 * 1024) n = 1;
        else if (total < 8L * 1024 * 1024) n = 4;
        else n = MAX_SEGMENTS;   // ≥8MB 起步 16 路，但仍受用户设置 cap 限制
        if (n > c) n = c;
        return Math.max(1, Math.min(n, (int) Math.max(1, total / MIN_SEG)));
    }

    private List<Segment> plan(long total, boolean ranges, int cap) {
        List<Segment> list = new ArrayList<>();
        if (!ranges || total <= 0) {
            list.add(new Segment(0, total > 0 ? total - 1 : -1, 0));
            return list;
        }
        int n = planCount(total, ranges, cap);
        long pos = 0;
        for (int i = 0; i < n; i++) {
            long end = (i == n - 1) ? total - 1 : pos + (total / n) - 1;
            list.add(new Segment(pos, end, 0));
            pos = end + 1;
        }
        return list;
    }

    private String freeName(String name) {
        return FileNameUtil.unique(dir, name, null, SUFFIX);
    }

    /**
     * 初始化元数据时给任务选名：允许复用该任务自己的状态文件，
     * 否则“暂停一个还没开始的任务再继续”会被自己的 .jfstate 挤成“文件 (1).bin”。
     */
    private String freeName(Task t, String name) {
        File ownState = t.stateFile();
        // 只有状态文件确实属于当前任务（同 id）时才允许复用这个名字；
        // 否则两个不同链接都叫 big.bin 时，新任务会把旧任务的成品/断点状态覆盖掉。
        boolean own = false;
        if (ownState.exists()) {
            try {
                Task existing = parse(ownState);
                own = existing != null && t.id != null && t.id.equals(existing.id);
            } catch (Exception ignored) {
            }
        }
        return FileNameUtil.unique(dir, name, own ? ownState : null, SUFFIX);
    }

    static String freeName(File dir, String name) {
        return FileNameUtil.unique(dir, name, null, SUFFIX);
    }

    // ---------------------------------------------------------------- 状态持久化
    void save(Task t) {
        synchronized (t.lock) {
            writeState(t);
        }
    }

    /** 切片任务分段完成很密，按时间和字节双重阈值落盘，避免频繁重写状态文件。 */
    private void saveThrottled(Task t) {
        long now = System.currentTimeMillis();
        if (now - t.lastSave <= SAVE_INTERVAL_MS
                && t.downloaded - t.lastSaveBytes <= SAVE_INTERVAL_BYTES) {
            return;
        }
        t.lastSave = now;
        t.lastSaveBytes = t.downloaded;
        save(t);
    }

    private void writeState(Task t) {
        StringBuilder sb = new StringBuilder();
        sb.append("id=").append(enc(t.id)).append('\n');
        sb.append("url=").append(enc(t.url)).append('\n');
        sb.append("file=").append(enc(t.filename)).append('\n');
        sb.append("title=").append(enc(t.title == null ? "" : t.title)).append('\n');
        sb.append("total=").append(t.total).append('\n');
        sb.append("ranges=").append(t.supportsRange ? 1 : 0).append('\n');
        sb.append("etag=").append(enc(t.etag)).append('\n');
        sb.append("referer=").append(enc(t.referer)).append('\n');
        sb.append("cookie=").append(enc(t.cookie)).append('\n');
        sb.append("ua=").append(enc(t.ua)).append('\n');
        sb.append("limit=").append(t.limit).append('\n');
        sb.append("contentType=").append(enc(t.contentType)).append('\n');
        sb.append("ext=").append(enc(t.ext)).append('\n');
        sb.append("kind=").append(enc(t.kind)).append('\n');
        sb.append("status=").append(enc(t.status)).append('\n');
        sb.append("err=").append(enc(t.error == null ? "" : t.error)).append('\n');
        sb.append("segs=");
        for (int i = 0; i < t.segments.size(); i++) {
            Segment s = t.segments.get(i);
            if (i > 0) sb.append(';');
            sb.append(s.start).append(',').append(s.end).append(',').append(s.done);
        }
        sb.append('\n');
        sb.append("done=").append(t.downloaded).append('\n');
        sb.append("uri=").append(enc(t.publicUri)).append('\n');
        sb.append("when=").append(t.finishedAt).append('\n');
        sb.append("created=").append(t.createdAt).append('\n');
        sb.append("multi=").append(t.btMulti ? 1 : 0).append('\n');
        File tmp = new File(t.destDir, t.filename + SUFFIX + ".tmp");
        FileOutputStream out = null;
        boolean promoted = false;
        try {
            byte[] data = sb.toString().getBytes("UTF-8");
            out = new FileOutputStream(tmp);
            out.write(data);
            out.flush();
            // 状态文件必须落到存储介质再改名，否则突然断电/进程被杀时可能得到 0 字节状态。
            try { out.getFD().sync(); } catch (Exception ignored) {}
            out.close();
            out = null;
            File state = t.stateFile();
            File bak = t.stateBackup();
            // 先把旧状态改名为 .bak，再让新状态顶上；任何一步失败都能用 .bak 恢复。
            // 旧实现先 delete 再 rename，rename 失败时会短暂无状态，进程恰好被杀就丢任务。
            if (bak.exists()) bak.delete();
            boolean movedOld = !state.exists() || state.renameTo(bak);
            promoted = tmp.renameTo(state);
            if (!promoted) {
                // rename 不可用（个别 FUSE/外置存储）：直接写主状态，旧内容仍留在 .bak。
                FileOutputStream direct = null;
                try {
                    direct = new FileOutputStream(state);
                    direct.write(data);
                    direct.flush();
                    try { direct.getFD().sync(); } catch (Exception ignored) {}
                    promoted = true;
                } finally {
                    try { if (direct != null) direct.close(); } catch (Exception ignored) {}
                }
            }
            if (!promoted && movedOld && bak.exists()) {
                // 主状态没写成，至少把上一版还回去，避免任务从列表消失。
                if (state.exists()) state.delete();
                bak.renameTo(state);
            }
            if (promoted) {
                // .bak 必须跟随最新状态，而不是永远慢一代：发布成功后 uri 只写在最新状态里，
                // 若备份停留在上一代，主状态损坏恢复后会被误判为“未保存成品”而丢任务。
                try { copyFile(state, bak); } catch (Exception ignored) {}
            }
            t.savedAt = System.currentTimeMillis();
        } catch (Exception ignored) {
        } finally {
            try {
                if (out != null) out.close();
            } catch (Exception ignored) {
            }
            if (promoted && tmp.exists()) tmp.delete();
        }
    }

    /**
     * 只在状态改名成功、新状态还没来得及顶上时，目录里会留下孤零零的 .jfstate.bak。
     * 扫描一次把缺失的主状态补回来；正常有主状态时不动，避免旧备份覆盖新进度。
     */
    private void recoverBackupOnly() {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (!name.endsWith(SUFFIX + STATE_BACKUP)) continue;
            String stateName = name.substring(0, name.length() - STATE_BACKUP.length());
            File state = new File(dir, stateName);
            if (state.exists()) continue;
            try {
                copyFile(f, state);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 扫描目录里的状态文件：未完成的任务（可续传）+ 已完成的历史记录。
     * 历史记录按最后修改时间倒序，新的在前。
     */
    public List<Task> loadAll() {
        recoverBackupOnly();
        List<Task> list = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files == null) return list;
        for (File f : files) {
            if (!f.getName().endsWith(SUFFIX)) continue;
            try {
                Task t = parse(f);
                // BT 任务不做 HTTP 分段；失败任务可能在拿到长度前就报错（segments 为空），
                // 这两类别都要保留历史，其它协议的空分段才是坏记录。
                if (t == null || (t.segments.isEmpty() && !"bt".equals(t.kind)
                        && !"error".equals(t.status) && !"canceled".equals(t.status))) continue;
                // 3.30 及更早版本完成下载后会把分段临时件留在私有目录；升级后第一次扫描
                // 历史记录时顺手清掉，避免旧任务继续占一份与成品等大的磁盘。
                if ("done".equals(t.status)) deleteParts(t, t.filename);
                // 已完成但还没有发布 URI：可能是上传到相册/云匣失败，或进程恰好在发布中途被杀。
                // 只要成品还在，就保留为可重试保存的状态，不要静默丢掉整条记录。
                if ("done".equals(t.status) && (t.publicUri == null || t.publicUri.length() == 0)) {
                    File artifact = t.file();
                    if (!artifact.exists() || (!artifact.isDirectory() && artifact.length() == 0)) continue;
                    t.status = "error";
                    t.error = "成品已下载但尚未保存，点「继续」重试保存";
                    save(t);
                }
                // 保存过程中进程被杀：publicUri 已经写回就说明发布成功；没有写回则
                // 成品通常还在私有目录，转成“重试保存”而不是让任务永远停在 preparing。
                if ("preparing".equals(t.status)) {
                    if (t.publicUri != null && t.publicUri.length() > 0) {
                        t.status = "done";
                        t.error = "";
                        save(t);
                    } else {
                        File artifact = t.file();
                        if (artifact.exists() && (artifact.isDirectory() || artifact.length() > 0)) {
                            t.status = "error";
                            t.error = "成品已下载但尚未保存，点「继续」重试保存";
                        } else if (!t.segments.isEmpty()) {
                            // 初始化到一半被强杀：分段进度还在，转成 paused 让用户点继续，
                            // 不能永远停在 preparing（服务重启并不会自动 resume 这个状态）。
                            t.status = "paused";
                            t.error = "上次初始化中断，点「继续」可接着下载";
                        } else {
                            t.status = "error";
                            t.error = "上次初始化中断，请重新添加链接或点「继续」重试";
                        }
                        save(t);
                    }
                }
                list.add(t);
            } catch (Exception ignored) {
            }
        }
        java.util.Collections.sort(list, new java.util.Comparator<Task>() {
            public int compare(Task a, Task b) {
                if (a.savedAt == b.savedAt) return 0;
                return a.savedAt < b.savedAt ? 1 : -1;
            }
        });
        cleanupOrphanParts(list);
        return list;
    }

    /**
     * 没有对应任务的 .p 分段文件是历史残留（例如 3.30 发布成功后删了状态却留下分片），
     * 启动扫描时清掉；仍被 paused/running 任务引用的分片不能动。
     */
    private void cleanupOrphanParts(List<Task> tasks) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            int cut = name.lastIndexOf(".p");
            if (cut <= 0 || cut + 2 >= name.length()) continue;
            String tail = name.substring(cut + 2);
            if (!tail.matches("\\d+")) continue;
            String base = name.substring(0, cut);
            boolean known = false;
            for (Task t : tasks) {
                if (base.equals(t.filename)) { known = true; break; }
            }
            if (!known) {
                try {
                    f.delete();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 已完成历史只留最近 keep 条，更早的状态文件直接清掉（不动已保存的成品）。 */
    public void pruneDone(int keep) {
        File[] files = dir.listFiles();
        if (files == null || keep < 0) return;
        List<File> done = new ArrayList<>();
        for (File f : files) {
            if (!f.getName().endsWith(SUFFIX)) continue;
            try {
                Task t = parse(f);
                if (t != null && "done".equals(t.status)) {
                    deleteParts(t, t.filename);
                    done.add(f);
                }
            } catch (Exception ignored) {
            }
        }
        if (done.size() <= keep) return;
        java.util.Collections.sort(done, new java.util.Comparator<File>() {
            public int compare(File a, File b) {
                long x = a.lastModified(), y = b.lastModified();
                if (x == y) return 0;
                return x < y ? 1 : -1;
            }
        });
        for (int i = keep; i < done.size(); i++) {
            try {
                done.get(i).delete();
                new File(done.get(i).getAbsolutePath() + STATE_BACKUP).delete();
            } catch (Exception ignored) {
            }
        }
    }

    private Task parse(File f) throws Exception {
        File bak = new File(f.getAbsolutePath() + STATE_BACKUP);
        Exception first = null;
        try {
            Task t = parseOne(f);
            if (t != null) return t;
        } catch (Exception e) {
            first = e;
        }
        // 主状态截断/损坏（突然断电最常见）时，用上一版 .bak 兜底，并回写主状态，
        // 避免下一次 save 又把唯一可用的备份覆盖掉。
        if (bak.exists()) {
            Task t = parseOne(bak);
            if (t != null) {
                try {
                    copyFile(bak, f);
                } catch (Exception ignored) {
                }
                return t;
            }
        }
        if (first != null) throw first;
        return null;
    }

    private Task parseOne(File f) throws Exception {
        String text = readText(f);
        Task t = new Task();
        t.destDir = dir.getAbsolutePath();
        t.status = "paused";
        String[] lines = text.split("\n");
        for (String line : lines) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String k = line.substring(0, eq);
            String v = line.substring(eq + 1);
            if ("id".equals(k)) t.id = dec(v);
            else if ("url".equals(k)) t.url = dec(v);
            else if ("file".equals(k)) t.filename = dec(v);
            else if ("title".equals(k)) t.title = dec(v);
            else if ("total".equals(k)) t.total = Long.parseLong(v.trim());
            else if ("ranges".equals(k)) t.supportsRange = "1".equals(v.trim());
            else if ("etag".equals(k)) t.etag = dec(v);
            else if ("referer".equals(k)) t.referer = dec(v);
            else if ("cookie".equals(k)) t.cookie = dec(v);
            else if ("ua".equals(k)) {
                String ua = dec(v);
                if (ua.length() > 0) t.ua = ua;
            }
            else if ("limit".equals(k)) t.limit = Math.max(0, Long.parseLong(v.trim()));
            else if ("contentType".equals(k)) t.contentType = dec(v);
            else if ("ext".equals(k)) t.ext = dec(v);
            else if ("kind".equals(k)) t.kind = dec(v);
            else if ("uri".equals(k)) t.publicUri = dec(v);
            else if ("done".equals(k)) t.persistedDone = Long.parseLong(v.trim());
            else if ("when".equals(k)) t.finishedAt = Long.parseLong(v.trim());
            else if ("created".equals(k)) t.createdAt = Long.parseLong(v.trim());
            else if ("multi".equals(k)) t.btMulti = "1".equals(v.trim());
            else if ("status".equals(k)) {
                String st = dec(v);
                if (st.length() > 0) t.status = st;
            } else if ("err".equals(k)) t.error = dec(v);
            else if ("segs".equals(k)) {
                for (String part : v.split(";")) {
                    if (part.trim().length() == 0) continue;
                    String[] a = part.split(",");
                    if (a.length < 3) throw new Exception("分段状态字段不完整");
                    long start = Long.parseLong(a[0].trim());
                    long end = Long.parseLong(a[1].trim());
                    long done = Long.parseLong(a[2].trim());
                    long size = end < 0 ? -1 : end - start + 1;
                    if (start < 0 || (end >= 0 && end < start) || done < 0
                            || (size >= 0 && done > size)) {
                        throw new Exception("分段状态越界");
                    }
                    t.segments.add(new Segment(start, end, done));
                }
            }
        }
        if (t.filename == null || t.url == null) return null;
        if (t.segments.isEmpty() && !"bt".equals(t.kind)
                && !"error".equals(t.status) && !"canceled".equals(t.status)
                && !"preparing".equals(t.status)) return null;
        long sum = 0;
        for (Segment s : t.segments) sum += s.done;
        if (t.total > 0 && sum > t.total) return null;
        // BT 的进度不在 segments 里，而是靠整片 SHA1 校验后的 done 字段恢复；
        // 没有它，重启后只能从 idx=0 重新请求。
        if ("bt".equals(t.kind) && t.segments.isEmpty()) {
            t.downloaded = Math.max(0, Math.min(t.persistedDone,
                    t.total > 0 ? t.total : t.persistedDone));
        } else {
            t.downloaded = sum;
        }
        t.savedAt = f.lastModified();
        return t;
    }

    private static String readText(File f) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
            return new String(b, "UTF-8");
        } finally {
            in.close();
        }
    }

    /** 小状态文件整文件复制；用于 .bak 回写，不用于大文件。 */
    private static void copyFile(File src, File dst) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(src);
        java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            try { out.getFD().sync(); } catch (Exception ignored) {}
        } finally {
            try { in.close(); } catch (Exception ignored) {}
            try { out.close(); } catch (Exception ignored) {}
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return "";
        }
    }

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private void closeQuiet(Task t) {
        try {
            if (t.raf != null) t.raf.close();
        } catch (Exception ignored) {
        }
        t.raf = null;
    }

    private void fire(Task t) {
        if (cb != null) {
            try {
                cb.onUpdate(t);
            } catch (Exception ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- 错误分级
    static boolean fatalCode(int code) {
        return code == 403 || code == 404 || code == 410 || (code >= 400 && code < 500);
    }

    static String httpMessage(int code) {
        switch (code) {
            case 403: return "服务器拒绝访问（403）：可能被防盗链拦截，或需要登录/会员权限";
            case 404: return "链接不存在（404）：文件已被删除或分享链接已过期";
            case 410: return "链接已永久失效（410）";
            case 429: return "请求过于频繁（429），稍后重试";
            case 500: return "服务器内部错误（500），稍后重试";
            case 502: return "网关错误（502），稍后重试";
            case 503: return "服务暂不可用（503），稍后重试";
            case 504: return "网关超时（504），稍后重试";
            default: return "服务器返回错误（HTTP " + code + "）";
        }
    }

    private static boolean isFatalNetwork(Exception e) {
        String n = e.getClass().getName();
        return n.contains("UnknownHostException") || n.contains("MalformedURLException");
    }

    private static long backoff(int attempt) {
        // 断线后快速重试：首次 400ms，之后 800/1600/3200，封顶 3 秒，避免长时间 0 B/s 干等。
        long ms = 400L * (1L << Math.min(attempt, 3));
        return Math.min(ms, 3000L);
    }

    private static void sleepBackoff(int attempt) throws InterruptedException {
        Thread.sleep(backoff(attempt));
    }

    public static String friendly(Exception e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String low = m.toLowerCase();
        if (low.contains("unknownhost") || low.contains("getaddrinfo")) return "无法解析域名，检查网络后重试";
        if (low.contains("timeout") || low.contains("timed out")) return "连接超时，稍后重试";
        if (low.contains("403")) return httpMessage(403);
        if (low.contains("404")) return httpMessage(404);
        if (low.contains("410")) return httpMessage(410);
        if (low.contains("429")) return httpMessage(429);
        if (low.contains("500") || low.contains("502") || low.contains("503") || low.contains("504")) return httpMessage(503);
        if (low.contains("ssl") || low.contains("certificate")) return "HTTPS 证书校验失败";
        if (low.contains("space")) return "存储空间不足";
        return m;
    }

    static class HttpException extends IOException {
        final int code;
        final boolean retryable;

        HttpException(int code, String msg, boolean retryable) {
            super(msg);
            this.code = code;
            this.retryable = retryable;
        }
    }
}
