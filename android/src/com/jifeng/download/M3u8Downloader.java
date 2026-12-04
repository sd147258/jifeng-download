package com.jifeng.download;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * m3u8 下载器（纯 Java，不依赖 android.*）：
 *  - 解析 master playlist，选 BANDWIDTH 最高的一路；
 *  - 分片 8 路并发，单片最多重试 6 次（403/404/410 不重试）；
 *  - 已完成分片保留为 .part.segN，失败/重试只补缺失分片，不再清空全部进度；
 *  - fMP4（含 #EXT-X-MAP 或 .m4s/.mp4 分片）：init 分片 + 媒体分片直接拼接为 .mp4；
 *  - TS 分片：先拼接为 .ts，转封装 MP4 由 Android 侧 {@link AndroidM3u8Post} 完成。
 *
 * 桌面 JVM 只验证「解析 / 下载 / 拼接字节正确」这部分；MediaExtractor/MediaMuxer 转封装
 * 必须在真机/模拟器上验证。
 */
public class M3u8Downloader {

    public interface Listener {
        void onProgress(DownloadEngine.Task t);

        void onDone(DownloadEngine.Task t);

        void onError(DownloadEngine.Task t, String msg);
    }

    static class Variant {
        int bandwidth;
        String url;
    }

    /** 一个分片（或 init 分片）的 URL 与字节区间；start<0 表示整文件。 */
    static class Seg {
        String url;
        long start = -1;
        long end = -1;
        /** AES-128 密钥地址；空表示该分片未加密。 */
        String keyUri = "";
        /** 播放列表显式 IV；null 表示按 media sequence 推导。 */
        byte[] iv;
        /** 该分片在媒体序列中的序号，用于推导默认 IV。 */
        long sequence;
    }

    static class MediaPlaylist {
        String initMapUrl;
        long initStart = -1;
        long initEnd = -1;
        final List<Seg> segments = new ArrayList<>();
        boolean fmp4;
    }

    private static final Pattern BANDWIDTH_RE = Pattern.compile("BANDWIDTH=(\\d+)");
    private static final Pattern MAP_URI_RE = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern MAP_BR_RE = Pattern.compile("BYTERANGE=\"(\\d+)(?:@(\\d+))?\"");
    private static final Pattern SEG_BR_RE = Pattern.compile("^#EXT-X-BYTERANGE:(\\d+)(?:@(\\d+))?");
    private static final Pattern KEY_URI_RE = Pattern.compile("URI=\"([^\"]*)\"");
    private static final Pattern KEY_IV_RE = Pattern.compile("IV=(0x[0-9A-Fa-f]+)");
    private static final Pattern KEY_METHOD_RE = Pattern.compile("METHOD=([A-Za-z0-9-]+)");
    private static final Pattern MEDIA_SEQ_RE = Pattern.compile("^#EXT-X-MEDIA-SEQUENCE:(\\d+)");
    private static final int CONCURRENCY = 8;
    private static final int MAX_RETRY = 6;

    private final DownloadEngine.Fetcher fetcher;
    private final File dir;
    private final DownloadEngine.Task task;
    private final Listener listener;

    public M3u8Downloader(DownloadEngine.Fetcher fetcher, File dir,
                           DownloadEngine.Task task, Listener listener) {
        this.fetcher = fetcher;
        this.dir = dir;
        this.task = task;
        this.listener = listener;
    }

    public void run() {
        try {
            String playlistUrl = task.url;
            String body = fetcher.getText(playlistUrl, task.referer, task.cookie, task.ua);
            if (isMaster(body)) {
                List<Variant> variants = parseMaster(body, playlistUrl);
                if (variants.isEmpty()) throw new IllegalStateException("播放列表里没有可用清晰度");
                Variant best = pickBest(variants);
                playlistUrl = best.url;
                body = fetcher.getText(playlistUrl, task.referer, task.cookie, task.ua);
            }
            MediaPlaylist pl = parseMedia(body, playlistUrl);
            if (pl.segments.isEmpty()) throw new IllegalStateException("播放列表里没有分片地址");

            String ext = pl.fmp4 ? "mp4" : "ts";
            task.ext = ext;
            String base = task.title != null && task.title.length() > 0
                    ? task.title : FileNameUtil.playlistName(playlistUrl);
            String oldName = task.filename == null ? "" : task.filename;
            String low = oldName.toLowerCase();
            // 续传必须沿用上次落盘的文件名，否则分片临时件会换一套名字，等于从头下载。
            // 新任务若带网页原标题，第一次就按标题命名；旧任务仍沿用原来的 URL 名。
            if (low.length() == 0 || low.endsWith(".m3u8") || !low.endsWith("." + ext)) {
                task.filename = DownloadEngine.freeName(dir,
                        FileNameUtil.withExt(DownloadEngine.safe(base), ext, true));
            }

            File out = task.file();
            List<File> parts = new ArrayList<>();
            long total = 0;
            Map<String, byte[]> keyCache = Collections.synchronizedMap(new HashMap<String, byte[]>());

            // init 分片（fMP4）：已完成就复用，不再重复请求。
            File initPart = null;
            if (pl.initMapUrl != null) {
                initPart = partFile(out, "init");
                if (!initPart.exists() || initPart.length() == 0) {
                    byte[] init = fetchWithRetry(pl.initMapUrl, pl.initStart, pl.initEnd);
                    writeBytes(initPart, init);
                }
                parts.add(initPart);
                total += initPart.length();
            }

            // 先盘点本地已完成分片，只把缺失的分片交给线程池。
            List<File> segParts = Collections.synchronizedList(new ArrayList<File>());
            List<Integer> missing = new ArrayList<>();
            long haveBytes = total;
            synchronized (task.lock) {
                task.segments.clear();
            }
            for (int k = 0; k < pl.segments.size(); k++) {
                File part = partFile(out, "seg" + k);
                long len = part.exists() ? part.length() : 0;
                if (len > 0) {
                    segParts.add(part);
                    haveBytes += len;
                    synchronized (task.lock) {
                        task.segments.add(new DownloadEngine.Segment(k, k, len));
                    }
                } else {
                    missing.add(k);
                }
            }
            task.downloaded = haveBytes;
            listener.onProgress(task);

            AtomicLong doneBytes = new AtomicLong(haveBytes);
            List<String> failures = Collections.synchronizedList(new ArrayList<String>());
            CountDownLatch latch = new CountDownLatch(missing.size());
            if (!missing.isEmpty()) {
                ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
                for (final int i : missing) {
                    final Seg seg = pl.segments.get(i);
                    pool.submit(new Runnable() {
                        public void run() {
                            try {
                                File part = partFile(out, "seg" + i);
                                if (!part.exists() || part.length() == 0) {
                                    byte[] bytes = fetchWithRetry(seg.url, seg.start, seg.end);
                                    bytes = decrypt(bytes, seg, keyCache);
                                    writeBytes(part, bytes);
                                }
                                long len = part.length();
                                segParts.add(part);
                                doneBytes.addAndGet(len);
                                task.downloaded = doneBytes.get();
                                synchronized (task.lock) {
                                    task.segments.add(new DownloadEngine.Segment(i, i, len));
                                }
                                listener.onProgress(task);
                            } catch (Exception e) {
                                failures.add("分片 " + i + "：" + DownloadEngine.friendly(e));
                            } finally {
                                latch.countDown();
                            }
                        }
                    });
                }
                latch.await();
                pool.shutdown();
            }

            if (!failures.isEmpty()) {
                // 关键修复：失败时保留所有已完成分片，点「重试」只补缺，不再从头下。
                task.downloaded = doneBytes.get();
                throw new IllegalStateException(failures.get(0));
            }

            // 按顺序拼接：init（如有）+ seg0..segN
            Collections.sort(segParts, new java.util.Comparator<File>() {
                public int compare(File a, File b) {
                    return partIndex(a) - partIndex(b);
                }
            });
            parts.addAll(segParts);
            concat(out, parts);
            cleanupParts(out, initPart, segParts);

            task.total = out.length();
            task.downloaded = out.length();
            listener.onDone(task);
        } catch (Exception e) {
            listener.onError(task, DownloadEngine.friendly(e));
        }
    }

    // ---------------------------------------------------------------- 解析
    static boolean isMaster(String body) {
        return body != null && body.contains("#EXT-X-STREAM-INF");
    }

    static List<Variant> parseMaster(String body, String baseUrl) {
        List<Variant> variants = new ArrayList<>();
        String[] lines = body.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue;
            Matcher m = BANDWIDTH_RE.matcher(line);
            int bw = 0;
            if (m.find()) {
                try { bw = Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
            }
            for (int j = i + 1; j < lines.length; j++) {
                String u = lines[j].trim();
                if (u.length() == 0) continue;
                if (u.startsWith("#")) continue;
                Variant v = new Variant();
                v.bandwidth = bw;
                v.url = resolve(baseUrl, u);
                variants.add(v);
                break;
            }
        }
        return variants;
    }

    static Variant pickBest(List<Variant> variants) {
        Variant best = variants.get(0);
        for (Variant v : variants) {
            if (v.bandwidth > best.bandwidth) best = v;
        }
        return best;
    }

    static MediaPlaylist parseMedia(String body, String baseUrl) {
        MediaPlaylist pl = new MediaPlaylist();
        String[] lines = body.split("\\r?\\n");
        // BYTERANGE 续接游标：未显式给 @offset 时，紧接上一个分片末尾。
        long cursor = 0;
        long pendingLen = -1;
        long pendingStart = -1;
        long mediaSeq = 0;
        String currentKey = "";
        byte[] currentIv = null;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.length() == 0) continue;
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE")) {
                Matcher ms = MEDIA_SEQ_RE.matcher(line);
                if (ms.find()) {
                    try { mediaSeq = Long.parseLong(ms.group(1)); } catch (Exception ignored) {}
                }
                continue;
            }
            if (line.startsWith("#EXT-X-KEY")) {
                Matcher mm = KEY_METHOD_RE.matcher(line);
                String method = mm.find() ? mm.group(1).toUpperCase(java.util.Locale.US) : "";
                if ("NONE".equals(method)) {
                    currentKey = "";
                    currentIv = null;
                } else if ("AES-128".equals(method)) {
                    Matcher mu = KEY_URI_RE.matcher(line);
                    if (!mu.find() || mu.group(1).trim().length() == 0) {
                        throw new IllegalArgumentException("HLS AES-128 密钥缺少 URI");
                    }
                    currentKey = resolve(baseUrl, mu.group(1).trim());
                    Matcher mi = KEY_IV_RE.matcher(line);
                    currentIv = mi.find() ? parseIv(mi.group(1)) : null;
                } else {
                    // SAMPLE-AES 等需要按样本解密，当前纯 Java 播放链路不支持；
                    // 明确报错比把加密字节当 TS 拼出一个坏文件更安全。
                    throw new IllegalArgumentException("不支持的 HLS 加密方式：" + method);
                }
                continue;
            }
            if (line.startsWith("#EXT-X-MAP")) {
                Matcher mu = MAP_URI_RE.matcher(line);
                if (mu.find()) pl.initMapUrl = resolve(baseUrl, mu.group(1));
                Matcher mb = MAP_BR_RE.matcher(line);
                if (mb.find()) {
                    long len = Long.parseLong(mb.group(1));
                    long off = mb.group(2) != null ? Long.parseLong(mb.group(2)) : 0;
                    pl.initStart = off;
                    pl.initEnd = off + len - 1;
                }
                continue;
            }
            if (line.startsWith("#EXT-X-BYTERANGE")) {
                Matcher m = SEG_BR_RE.matcher(line);
                if (m.find()) {
                    pendingLen = Long.parseLong(m.group(1));
                    pendingStart = m.group(2) != null ? Long.parseLong(m.group(2)) : cursor;
                }
                continue;
            }
            if (line.startsWith("#")) continue;
            Seg seg = new Seg();
            seg.url = resolve(baseUrl, line);
            seg.keyUri = currentKey;
            seg.iv = currentIv;
            seg.sequence = mediaSeq + pl.segments.size();
            if (pendingLen >= 0) {
                seg.start = pendingStart;
                seg.end = pendingStart + pendingLen - 1;
                cursor = seg.end + 1;
                pendingLen = -1;
                pendingStart = -1;
            }
            pl.segments.add(seg);
            String low = seg.url.toLowerCase();
            if (low.endsWith(".m4s") || low.endsWith(".mp4") || low.endsWith(".m4a")) pl.fmp4 = true;
        }
        if (pl.initMapUrl != null) pl.fmp4 = true;
        return pl;
    }

    private static String resolve(String base, String uri) {
        try {
            return new URL(new URL(base), uri).toString();
        } catch (Exception e) {
            return uri;
        }
    }

    /** #EXT-X-KEY 的 IV=0x... 固定为 16 字节。 */
    static byte[] parseIv(String text) {
        String hex = text == null ? "" : text.trim();
        if (hex.startsWith("0x") || hex.startsWith("0X")) hex = hex.substring(2);
        if (hex.length() != 32) throw new IllegalArgumentException("HLS IV 不是 16 字节");
        byte[] iv = new byte[16];
        for (int i = 0; i < 16; i++) {
            iv[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return iv;
    }

    /** 未显式给 IV 时，HLS 用媒体序列号作为 128-bit IV（高 8 字节 0）。 */
    static byte[] sequenceIv(long sequence) {
        byte[] iv = new byte[16];
        long v = sequence;
        for (int i = 15; i >= 8; i--) {
            iv[i] = (byte) (v & 0xff);
            v >>>= 8;
        }
        return iv;
    }

    // ---------------------------------------------------------------- 下载 / 拼接
    /** AES-128 分片解密；未加密分片原样返回。 */
    private byte[] decrypt(byte[] data, Seg seg, Map<String, byte[]> keyCache) throws Exception {
        if (seg.keyUri == null || seg.keyUri.length() == 0) return data;
        if (data == null || data.length == 0) throw new IOException("HLS 加密分片为空");
        if (data.length % 16 != 0) throw new IOException("HLS 加密分片长度不是 16 的倍数");
        byte[] key = keyCache.get(seg.keyUri);
        if (key == null) {
            key = fetchWithRetry(seg.keyUri, -1, -1);
            if (key == null || key.length != 16) {
                throw new IOException("HLS AES-128 密钥长度不是 16 字节");
            }
            keyCache.put(seg.keyUri, key);
        }
        byte[] iv = seg.iv != null ? seg.iv : sequenceIv(seg.sequence);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        try {
            return cipher.doFinal(data);
        } catch (Exception e) {
            throw new IOException("HLS 分片解密失败：" + e.getMessage());
        }
    }

    private byte[] fetchWithRetry(String url, long start, long end) throws Exception {        int attempts = 0;
        while (true) {
            try {
                return fetcher.getBytes(url, task.referer, task.cookie, task.ua, start, end);
            } catch (DownloadEngine.HttpException e) {
                if (!e.retryable) throw e;
                attempts++;
                if (attempts > MAX_RETRY) throw e;
                Thread.sleep(Math.min(2500L, 400L * (1L << Math.min(attempts, 3))));
            } catch (Exception e) {
                attempts++;
                if (attempts > MAX_RETRY) throw e;
                Thread.sleep(Math.min(2500L, 400L * (1L << Math.min(attempts, 3))));
            }
        }
    }

    private static File partFile(File out, String tag) {
        return new File(out.getParentFile(), out.getName() + ".part." + tag);
    }

    private static void writeBytes(File part, byte[] bytes) throws Exception {
        // 先写 .tmp，完整落盘后再改名；断线/被杀不会留下被当作“已完成”的半截分片。
        File tmp = new File(part.getParentFile(), part.getName() + ".tmp");
        FileOutputStream o = new FileOutputStream(tmp);
        try {
            o.write(bytes);
            o.flush();
        } finally {
            o.close();
        }
        if (part.exists()) part.delete();
        if (!tmp.renameTo(part)) {
            if (part.exists()) part.delete();
            throw new IOException("分片落盘失败：" + part.getName());
        }
    }

    private static void concat(File out, List<File> parts) throws Exception {
        if (out.exists()) out.delete();
        RandomAccessFile raf = new RandomAccessFile(out, "rw");
        try {
            byte[] buf = new byte[64 * 1024];
            for (File part : parts) {
                if (!part.exists()) continue;
                RandomAccessFile in = new RandomAccessFile(part, "r");
                try {
                    int n;
                    while ((n = in.read(buf)) > 0) raf.write(buf, 0, n);
                } finally {
                    in.close();
                }
            }
        } finally {
            raf.close();
        }
    }

    private static void cleanupParts(File out, File initPart, List<File> segParts) {
        if (initPart != null && initPart.exists()) initPart.delete();
        for (File p : segParts) {
            if (p != null && p.exists()) p.delete();
        }
        File[] all = out.getParentFile().listFiles();
        if (all != null) {
            for (File f : all) {
                if (f.getName().startsWith(out.getName() + ".part.")) f.delete();
            }
        }
    }

    private static int partIndex(File f) {
        String n = f.getName();
        int i = n.lastIndexOf("seg");
        if (i < 0) return -1;
        try {
            return Integer.parseInt(n.substring(i + 3));
        } catch (Exception e) {
            return -1;
        }
    }
}
