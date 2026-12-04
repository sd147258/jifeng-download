package com.jifeng.download;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 网页视频链接修复：
 * 1) 还原复制/网页里常见的畸形链接（转义、相对路径、百分号编码）；
 * 2) 用 HEAD/GET Range 探测链接是否还活着；
 * 3) 失效时回原网页重新抓候选，按同名文件 / 同后缀 / 媒体可信度替换；
 * 4) 识别无扩展名但返回 video/audio 响应的动态媒体地址。
 */
public class LinkRepair {

    public static class Probe {
        public String url = "";
        public String finalUrl = "";
        public int status;
        public String contentType = "";
        public long length = -1;
        public String error = "";
        public boolean ok;
        public boolean isMedia;
        public String kind = "";
    }

    public static class ScanItem {
        public String url = "";
        public String kind = "";
        public String note = "";
        public String referer = "";
        public String cookie = "";
        public String ua = "";

        ScanItem(String url, String kind, String note, String referer, String cookie, String ua) {
            this.url = url;
            this.kind = kind;
            this.note = note;
            this.referer = referer;
            this.cookie = cookie;
            this.ua = ua;
        }
    }

    public static class Result {
        public String original = "";
        public String fixed = "";
        public boolean ok;
        public boolean replaced;
        public String note = "";
        public Probe probe;
    }

    private static final Set<String> VIDEO_EXT = new HashSet<>(java.util.Arrays.asList(
            "mp4", "m4v", "mov", "flv", "webm", "mkv", "avi", "3gp", "wmv", "ts", "m4s"));
    private static final Set<String> AUDIO_EXT = new HashSet<>(java.util.Arrays.asList(
            "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus", "ape"));
    private static final Set<String> HLS_EXT = new HashSet<>(java.util.Arrays.asList("m3u8", "m3u"));

    public static String normalize(String raw, String base) {
        return Sniffer.repairUrl(raw, base);
    }

    /** 用于 WebView 网络请求：没有扩展名、但路径/参数很像媒体的地址，先探测再收。 */
    public static boolean looksDynamicMedia(String raw) {
        if (raw == null) return false;
        String u = raw.trim().toLowerCase(Locale.ROOT);
        if (!(u.startsWith("http://") || u.startsWith("https://"))) return false;
        String path;
        String query = "";
        try {
            URL x = new URL(raw);
            path = x.getPath() == null ? "" : x.getPath().toLowerCase(Locale.ROOT);
            query = x.getQuery() == null ? "" : x.getQuery().toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return false;
        }
        String ext = extOf(path);
        if (VIDEO_EXT.contains(ext) || AUDIO_EXT.contains(ext) || HLS_EXT.contains(ext)) return false;
        if (query.contains("mime=video") || query.contains("mime_type=video")
                || query.contains("mime=audio") || query.contains("mime_type=audio")
                || query.contains("format=mp4") || query.contains("format=m3u8")
                || query.contains("format=hls") || query.contains("type=video")
                || query.contains("type=hls") || query.contains("video_id=")) return true;
        return path.contains("/video/") || path.contains("/videos/") || path.contains("/play/")
                || path.contains("/stream/") || path.contains("/media/") || path.contains("/hls/")
                || path.contains("/vod/") || path.contains("/m3u8/") || path.contains("videoplayback");
    }

    public static String kindFor(String raw, String contentType) {
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("mpegurl") || ct.contains("x-mpegurl")) return "M3U8";
        if (ct.contains("video/mp4")) return "MP4";
        if (ct.contains("video/webm")) return "WEBM";
        if (ct.contains("video/quicktime")) return "MOV";
        if (ct.contains("video/x-flv") || ct.contains("video/flv")) return "FLV";
        if (ct.contains("video/x-matroska")) return "MKV";
        if (ct.contains("video/")) return "MP4";
        if (ct.contains("audio/mpeg")) return "MP3";
        if (ct.contains("audio/mp4")) return "M4A";
        if (ct.contains("audio/aac")) return "AAC";
        if (ct.contains("audio/flac")) return "FLAC";
        if (ct.contains("audio/wav") || ct.contains("audio/x-wav")) return "WAV";
        if (ct.contains("audio/ogg") || ct.contains("audio/opus")) return "OGG";
        if (ct.contains("audio/")) return "MP3";
        String ext = extOf(pathOf(raw));
        if (HLS_EXT.contains(ext)) return "M3U8";
        if (VIDEO_EXT.contains(ext)) {
            if ("m4v".equals(ext)) return "MP4";
            if ("3gp".equals(ext)) return "3GP";
            return ext.toUpperCase(Locale.ROOT);
        }
        if (AUDIO_EXT.contains(ext)) return ext.toUpperCase(Locale.ROOT);
        if ("pdf".equals(ext)) return "PDF";
        if ("zip".equals(ext) || "rar".equals(ext) || "7z".equals(ext)) return "文件";
        return "";
    }

    public static Probe probe(String raw, String referer, String cookie, String ua) {
        Probe p = new Probe();
        String fixed = Sniffer.repairUrl(raw, referer);
        if (fixed == null || fixed.length() == 0) {
            p.error = "链接格式无法还原";
            return p;
        }
        p.url = fixed;
        p.finalUrl = fixed;
        int code = -1;
        String ct = "";
        long len = -1;
        String err = "";
        HttpURLConnection c = null;
        try {
            c = open(fixed, referer, cookie, ua);
            c.setRequestMethod("HEAD");
            code = c.getResponseCode();
            ct = safe(c.getContentType());
            len = c.getContentLengthLong();
            p.finalUrl = c.getURL() == null ? fixed : c.getURL().toString();
        } catch (Exception e) {
            err = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : "：" + e.getMessage());
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
        }
        // 有些 CDN/防盗链只放行 GET；HEAD 失败时用 Range 取 0 字节再试一次
        if (code < 200 || code >= 300 || ct.length() == 0) {
            HttpURLConnection g = null;
            try {
                g = open(fixed, referer, cookie, ua);
                g.setRequestMethod("GET");
                g.setRequestProperty("Range", "bytes=0-0");
                code = g.getResponseCode();
                ct = safe(g.getContentType());
                len = g.getContentLengthLong();
                p.finalUrl = g.getURL() == null ? fixed : g.getURL().toString();
                if (code >= 200 && code < 400) {
                    InputStream in = g.getInputStream();
                    try { in.read(); } catch (Throwable ignored) {}
                    try { in.close(); } catch (Throwable ignored) {}
                }
            } catch (Exception e) {
                if (err.length() == 0) {
                    err = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : "：" + e.getMessage());
                }
            } finally {
                if (g != null) try { g.disconnect(); } catch (Throwable ignored) {}
            }
        }
        p.status = code;
        p.contentType = ct;
        p.length = len;
        p.error = err;
        p.kind = kindFor(p.finalUrl, ct);
        String lct = ct.toLowerCase(Locale.ROOT);
        p.isMedia = isMediaKind(p.kind) || lct.startsWith("video/") || lct.startsWith("audio/")
                || lct.contains("mpegurl");
        p.ok = code >= 200 && code < 300 && !lct.contains("text/html")
                && !lct.contains("application/json");
        return p;
    }

    private static HttpURLConnection open(String url, String referer, String cookie, String ua) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", ua == null || ua.length() == 0
                ? "Mozilla/5.0 (Linux; Android 13; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
                : ua);
        c.setRequestProperty("Accept", "video/*,audio/*,application/vnd.apple.mpegurl,*/*;q=0.8");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
        c.setRequestProperty("Accept-Encoding", "identity");
        if (referer != null && referer.length() > 0) c.setRequestProperty("Referer", referer);
        if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", cookie);
        return c;
    }

    /** 扫描原网页：先用 Sniffer.resolve 解析，再用静态 HTML 兜底，返回媒体候选。 */
    public static List<ScanItem> scanPage(String pageUrl, String cookie, String ua) {
        List<ScanItem> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (pageUrl == null || pageUrl.length() == 0) return out;
        try {
            Sniffer.Result r = Sniffer.resolve(pageUrl);
            if (r != null && r.hits != null) {
                for (Sniffer.Hit h : r.hits) {
                    String kind = h.kind == null ? "" : h.kind;
                    if (!isMediaKind(kind)) kind = kindFor(h.url, "");
                    if (!isMediaKind(kind)) continue;
                    addScan(out, seen, h.url, kind, "原页重新解析",
                            h.referer == null ? pageUrl : h.referer,
                            h.cookie == null ? cookie : h.cookie, ua);
                }
            }
        } catch (Throwable ignored) {
        }
        if (out.isEmpty()) {
            try {
                Sniffer.PageResult pr = Sniffer.grabPage(pageUrl, 80);
                if (pr != null && pr.links != null) {
                    for (String link : pr.links) {
                        String kind = kindFor(link, "");
                        if (!isMediaKind(kind)) continue;
                        addScan(out, seen, link, kind, "静态候选",
                                pr.pageUrl == null ? pageUrl : pr.pageUrl,
                                pr.cookie == null ? cookie : pr.cookie, ua);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static void addScan(List<ScanItem> out, Set<String> seen, String url, String kind,
                                String note, String referer, String cookie, String ua) {
        String fixed = Sniffer.repairUrl(url, referer);
        if (fixed == null || fixed.length() == 0) return;
        String key = strip(fixed).toLowerCase(Locale.ROOT);
        if (!seen.add(key)) return;
        out.add(new ScanItem(fixed, kind, note, referer, cookie == null ? "" : cookie, ua == null ? "" : ua));
    }

    /** 按同名文件 → 同后缀 → 媒体可信度给候选排序。 */
    public static List<ScanItem> rankCandidates(String oldUrl, List<ScanItem> items) {
        List<ScanItem> out = new ArrayList<>();
        if (items == null || items.isEmpty()) return out;
        for (ScanItem it : items) if (it != null) out.add(it);
        final String oldName = fileOf(oldUrl).toLowerCase(Locale.ROOT);
        final String oldExt = extOf(pathOf(oldUrl));
        Collections.sort(out, new Comparator<ScanItem>() {
            public int compare(ScanItem a, ScanItem b) {
                int sa = candidateScore(a, oldName, oldExt);
                int sb = candidateScore(b, oldName, oldExt);
                return sb - sa;
            }
        });
        return out;
    }

    private static int candidateScore(ScanItem it, String oldName, String oldExt) {
        String name = fileOf(it.url).toLowerCase(Locale.ROOT);
        String ext = extOf(pathOf(it.url));
        int s = 0;
        if (oldName.length() > 0 && name.equals(oldName)) s += 1000;
        if (oldExt.length() > 0 && ext.equals(oldExt)) s += 100;
        if ("M3U8".equals(it.kind)) s += 40;
        else if ("MP4".equals(it.kind) || "MOV".equals(it.kind)) s += 30;
        else if (isMediaKind(it.kind)) s += 10;
        String lower = it.url.toLowerCase(Locale.ROOT);
        if (lower.contains("1080") || lower.contains("2160") || lower.contains("4k")) s += 15;
        else if (lower.contains("720")) s += 8;
        if (lower.contains("/video/") || lower.contains("/play/") || lower.contains("/stream/")) s += 8;
        if (lower.contains("ad") || lower.contains("preview") || lower.contains("cover")
                || lower.contains("poster") || lower.contains("thumb")) s -= 60;
        return s;
    }

    /**
     * 修复单条链接。pageHint 是原网页；链接失效时会回该页重新找候选并探测。
     */
    public static Result repair(String raw, String pageHint, String cookie, String ua) {
        Result res = new Result();
        res.original = raw == null ? "" : raw;
        String base = pageHint != null && pageHint.length() > 0 ? pageHint : "";
        String fixed = Sniffer.repairUrl(raw, base);
        res.fixed = fixed == null ? "" : fixed;
        if (fixed == null || fixed.length() == 0) {
            res.note = "链接格式无法还原；相对路径需要先填原网页地址。";
            return res;
        }
        Probe p = probe(fixed, base, cookie, ua);
        res.probe = p;
        if (p.ok && p.isMedia) {
            res.ok = true;
            res.fixed = p.finalUrl;
            res.note = "链接可用" + (p.status > 0 ? "（HTTP " + p.status + "）" : "");
            return res;
        }
        String page = "";
        if (pageHint != null && pageHint.length() > 0) page = pageHint;
        else if (p.contentType != null && p.contentType.toLowerCase(Locale.ROOT).contains("text/html")) page = fixed;
        if (page.length() == 0) {
            res.note = failureNote(p, "没有原网页地址，无法重抓替换；请补填原网页后再试。");
            return res;
        }
        List<ScanItem> items = scanPage(page, cookie, ua);
        List<ScanItem> ranked = rankCandidates(fixed, items);
        boolean oldIsPage = p.contentType != null
                && p.contentType.toLowerCase(Locale.ROOT).contains("text/html");
        for (ScanItem it : ranked) {
            if (it.url.equalsIgnoreCase(fixed)) continue;
            if (!oldIsPage && !sameFileName(fixed, it.url) && !sameExtension(fixed, it.url)) continue;
            Probe pp = probe(it.url, page, it.cookie, it.ua);
            if (pp.ok && pp.isMedia) {
                res.ok = true;
                res.replaced = true;
                res.fixed = pp.finalUrl;
                res.probe = pp;
                res.note = "原链接失效，已从原页找到替换地址" + (pp.status > 0 ? "（HTTP " + pp.status + "）" : "");
                return res;
            }
        }
        res.note = failureNote(p, oldIsPage
                ? "这是网页但没有解析出可下载媒体；若是 JS 播放页，请在网页嗅探页播放视频后从捕获列表修复。"
                : "原页没有找到同名或同后缀的有效媒体；若是 JS 动态页，请重新播放视频刷新捕获。");
        return res;
    }

    private static String failureNote(Probe p, String tail) {
        String head = "链接不可用";
        if (p != null && p.status > 0) head += "（HTTP " + p.status + "）";
        if (p != null && p.error != null && p.error.length() > 0) head += "：" + p.error;
        return head + "。" + tail;
    }

    private static boolean sameFileName(String a, String b) {
        String na = fileOf(a).toLowerCase(Locale.ROOT);
        return na.length() > 0 && na.equals(fileOf(b).toLowerCase(Locale.ROOT));
    }

    private static boolean sameExtension(String a, String b) {
        String ea = extOf(pathOf(a));
        return ea.length() > 0 && ea.equals(extOf(pathOf(b)));
    }

    /** 旧链接与候选是否属于同一个文件（同名，或同后缀媒体）。 */
    public static boolean isCompatible(String oldUrl, String newUrl) {
        return sameFileName(oldUrl, newUrl) || sameExtension(oldUrl, newUrl);
    }

    public static boolean isMediaKind(String kind) {
        if (kind == null || kind.length() == 0) return false;
        String k = kind.toUpperCase(Locale.ROOT);
        return k.equals("M3U8") || k.equals("MP4") || k.equals("MOV") || k.equals("FLV")
                || k.equals("WEBM") || k.equals("MKV") || k.equals("AVI") || k.equals("3GP")
                || k.equals("WMV") || k.equals("MP3") || k.equals("M4A") || k.equals("AAC")
                || k.equals("FLAC") || k.equals("WAV") || k.equals("OGG") || k.equals("OPUS");
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String pathOf(String url) {
        try {
            String p = new URL(url).getPath();
            return p == null ? "" : p;
        } catch (Exception e) {
            return "";
        }
    }

    private static String fileOf(String url) {
        String p = pathOf(url);
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }

    private static String extOf(String path) {
        if (path == null) return "";
        String p = path.toLowerCase(Locale.ROOT);
        int slash = p.lastIndexOf('/');
        String name = slash >= 0 ? p.substring(slash + 1) : p;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1);
    }

    private static String strip(String u) {
        int i = u.indexOf('#');
        return i >= 0 ? u.substring(0, i) : u;
    }
}
