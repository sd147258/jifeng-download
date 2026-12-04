package com.jifeng.download;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 超级解码：把网页/分享链接解析成可以直接下载的文件地址。
 * 不依赖 Android，桌面 JVM 也能跑。抓到的播放地址会带上所属页面 URL 作为 Referer，
 * 页面 Set-Cookie 收集后一并交给下载器，应对 CDN 防盗链。
 */
public class Sniffer {

    // ---- 失败分类（可执行中文提示） ----
    public static final String REASON_NO_LINK = "没有在文本里找到链接：请复制完整的分享文案或直链再试。";
    public static final String REASON_EMPTY = "输入是空的：先粘贴分享文案、直链或磁力链，或者从浏览器用「分享」发过来。";
    public static final String REASON_KOU_LING = "这段是平台口令/分享文案，里面没有网址：抖音、快手口令无法直接解析成直链，"
            + "请在 App 内「保存本地」，或者粘贴带 http(s) 的链接、磁力链（magnet:?xt=...）。";
    public static final String REASON_NO_MEDIA = "这是网页，但里面没有可直接下载的媒体地址：可能需要登录/会员，或该平台不提供直链。可以复制页面里的直链再试。";
    public static final String REASON_M3U8_ONLY = "只找到 m3u8 播放列表，会走分片合并下载。";
    public static final String REASON_M3U8_WEAK = "找到的 m3u8 都是广告/预览或可信度太低，未自动下载。";
    public static final String REASON_FORBIDDEN = "返回 403：可能缺少 Referer/Cookie，或被防盗链、登录验证拦截。";
    public static final String REASON_REDIRECT = "短链跳转失败或链接已失效，请检查链接是否完整、是否过期。";
    public static final String REASON_JSON = "链接返回的是接口数据，不是文件：可能需要登录、链接已失效或被防盗链拦截。";
    public static final String REASON_LOGIN_SIGN = "该平台需要登录或签名校验，无法直连下载。";
    // ---- 平台级原因（线上实测：静态 HTML 不吐直链，需签名/登录态） ----
    public static final String REASON_DOUYIN = "抖音分享页已不再在网页里输出直链（播放接口需要签名）：请在抖音内用「保存本地」，或粘贴可直连的 mp4/m3u8 链接。";
    public static final String REASON_KUAISHOU = "快手分享页需要登录/签名才给播放地址：请在快手内保存本地，或粘贴可直连的 mp4/m3u8 链接。";
    public static final String REASON_WEIBO = "微博视频页需要登录态才给直链：请在微博内保存，或粘贴可直连的 mp4/m3u8 链接。";
    public static final String REASON_BILIBILI = "B站需要登录态才能取播放地址：请粘贴带 baseUrl 的直链。";
    public static final String REASON_SIGN = "该平台接口需要签名或登录态，网页里拿不到直链：请在 App 内保存本地，或粘贴可直连的 mp4/m3u8 链接。";

    public static class Hit {
        public final String url;
        public final String kind;   // MP4 / M4A / MP3 / MOV / FLV / 文件
        public final String note;   // 域名或来源
        public final String referer; // 所属页面 URL，下载时作为 Referer 带上
        public final String cookie;  // 页面收集到的 Cookie，能拿到就带上
        public final int rank;       // 上下文可信度 + URL 质量分，bestHit 用

        public Hit(String url, String kind, String note, String referer, String cookie) {
            this(url, kind, note, referer, cookie, 0);
        }

        public Hit(String url, String kind, String note, String referer, String cookie, int rank) {
            this.url = url;
            this.kind = kind;
            this.note = note;
            this.referer = referer == null ? "" : referer;
            this.cookie = cookie == null ? "" : cookie;
            this.rank = rank;
        }

        public String label() {
            String host = "";
            try {
                host = new URL(url).getHost();
            } catch (Exception ignored) {
            }
            return kind + " · " + (host.length() > 0 ? host : note);
        }
    }

    public static class Result {
        public final List<Hit> hits = new ArrayList<>();
        public boolean sawHtml;
        public boolean sawM3u8;
        public boolean sawShell;          // 命中平台 SSR 空壳（_ROUTER_DATA/loaderData/INITIAL_STATE 但无详情字段）
        public String failReason = "";   // 分类后的中文原因，命中失败时填
        public String cookie = "";        // 页面收集到的 Cookie
        public String m3u8Url = "";       // 页面里最可信的 m3u8 地址（只有切片时直接下载合并）
        public int m3u8Rank;              // m3u8 候选可信度，用于和 MP4 候选比较
        public String seedUrl = "";       // 原始输入链接
        public String finalUrl = "";      // 跳转落地后的最终 URL
        public String pageTitle = "";     // 页面原标题，用于给下载文件起名
        public int bodyLen;               // 落地页正文长度（字符）
        public final List<String> hops = new ArrayList<>(); // 跳转链路，便于定位环节
    }

    private static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 6) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final Pattern URL_RE = Pattern.compile("https?://[^\\s\"'<>\\u4e00-\\u9fa5]+");
    /** 磁力链：整段文案里夹着也能捞出来。 */
    private static final Pattern MAGNET_RE = Pattern.compile(
            "magnet:\\?[^\\s\"\'<>\\u4e00-\\u9fa5]+", Pattern.CASE_INSENSITIVE);
    /** 迅雷专用链。 */
    private static final Pattern THUNDER_RE = Pattern.compile(
            "thunder://[^\\s\"\'<>\\u4e00-\\u9fa5]+", Pattern.CASE_INSENSITIVE);
    /** 没有 scheme 的裸链接，如 v.douyin.com/xxx、host.com/a.mp4 */
    private static final Pattern BARE_URL_RE = Pattern.compile(
            "((?:[a-z0-9][a-z0-9\\-]*\\.)+(?:com|cn|net|org|tv|io|me|xyz|top|cc|app|so|info)"
                    + "[^\\s\"'<>\\u4e00-\\u9fa5]*/(?:[^\\s\"'<>\\u4e00-\\u9fa5]*))",
            Pattern.CASE_INSENSITIVE);
    /** 视频/音频/切片后缀：只认这些，避免把缩略图、封面、字幕、网页当视频。 */
    private static final java.util.HashSet<String> VIDEO_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("mp4", "m4v", "mov", "flv", "wmv", "webm", "mkv", "avi", "3gp", "ts", "m4s"));
    private static final java.util.HashSet<String> AUDIO_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("m4a", "mp3", "aac", "flac", "wav", "ogg", "opus"));
    private static final java.util.HashSet<String> HLS_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("m3u8", "m3u"));

    /** 任意属性的媒体地址：src/data-src/data-url/file/video_url 等，常见于播放器初始化参数。 */
    private static final Pattern ATTR_SRC_RE = Pattern.compile(
            "(?:src|data-src|data-url|data-video|data-original|file|video_url|videoUrl|play_url|playUrl"
                    + "|srcNoMark|stream_url)\\s*=\\s*[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE);

    /** m3u8 地址，允许相对路径（//host/x.m3u8、/path/x.m3u8）和带签名的查询串。 */
    private static final Pattern M3U8_ANY_RE = Pattern.compile(
            "((?:https?:)?//[^\"'\\s<>]*\\.m3u8(?:[?#][^\"'\\s<>]*)?"
                    + "|/[^\"'\\s<>]*\\.m3u8(?:[?#][^\"'\\s<>]*)?)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern OG_VIDEO_RE = Pattern.compile(
            "<meta[^>]+(?:property|name)=[\"'](?:og:video(?::url|:secure_url)?|twitter:player:stream)[\"'][^>]+content=[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PAGE_TITLE_RE = Pattern.compile(
            "<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern OG_TITLE_RE = Pattern.compile(
            "<meta[^>]+(?:property|name)=[\"'](?:og:title|twitter:title)[\"'][^>]+content=[\"']([^\"']*)[\"']",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern OG_TITLE_REV_RE = Pattern.compile(
            "<meta[^>]+content=[\"']([^\"']*)[\"'][^>]+(?:property|name)=[\"'](?:og:title|twitter:title)[\"']",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern VIDEO_TAG_RE = Pattern.compile(
            "<(?:video|source)[^>]+(?:src|data-src|data-url)\\s*=\\s*[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE);

    /** 结构化 JSON 里常见的播放/下载字段；不再单独写平台正则，统一按媒体后缀和上下文打分。 */
    private static final Pattern JSON_MEDIA_RE = Pattern.compile(
            "\"(?:contentUrl|content_url|videoUrl|video_url|playUrl|play_url|playAddr|play_addr"
                    + "|downloadAddr|download_addr|masterUrl|master_url|hlsUrl|hls_url|srcNoMark"
                    + "|stream_url|baseUrl|base_url|backupUrl|backup_url|url_list)\"\\s*:\\s*\"([^\"]+)\"",
            Pattern.CASE_INSENSITIVE);
    /** 数组字段：url_list / backupUrl，里面可能同时混着图片、缩略图和视频，逐个过滤后再打分。 */
    private static final Pattern URL_LIST_BLOCK_RE = Pattern.compile(
            "\"(?:url_list|backupUrl|backup_url)\"\\s*:\\s*\\[([^\\]]*)\\]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern QUOTED_RE = Pattern.compile("\"([^\"]+)\"");

    // 抖音：video_id 拼 aweme.snssdk.com 播放地址
    private static final Pattern DOUYIN_VIDEO_ID_RE = Pattern.compile(
            "\"video_id\"\\s*:\\s*\"([A-Za-z0-9_\\-]+)\"");
    /** 封面、缩略图、预览、广告、统计像素等特征词；按 token 边界匹配，避免误伤 discover 之类。 */
    private static final Pattern BAD_TOKEN_RE = Pattern.compile(
            "(?:^|[^a-z0-9])(?:thumb|thumbnail|cover|poster|avatar|logo|icon|sprite|preview"
                    + "|sample|trailer|teaser|preroll|vast|banner|advert|doubleclick"
                    + "|googlesyndication|adservice)(?:[^a-z0-9]|$)",
            Pattern.CASE_INSENSITIVE);
    /** 分享文案里常见的平台口令特征（这类文本本身不含网址）。 */
    private static boolean looksLikeKouLing(String text) {
        if (text == null) return false;
        String t = text.replace(" ", "");
        return t.contains("复制打开抖音") || t.contains("复制此链接")
                || t.contains("打开快手") || t.contains("打开小红书")
                || t.contains("打开微博") || t.contains("口令")
                || t.contains("复制本条信息") || t.contains("长按复制");
    }

    /** 从任意整段分享文案里抽出第一个 http/https 链接，并去掉尾部中文与标点。 */
    /**
     * 从一段文本里拆出所有链接（磁力 / 迅雷 / http(s)），按它们在文本里的先后顺序排列并去重。
     * 用于「一次粘一串链接」的批量下载。
     */
    public static List<String> splitLinks(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null || text.trim().length() == 0) return out;
        java.util.TreeMap<Integer, String> seen = new java.util.TreeMap<Integer, String>();
        Matcher mg = MAGNET_RE.matcher(text);
        while (mg.find()) seen.put(mg.start(), mg.group());
        Matcher mt = THUNDER_RE.matcher(text);
        while (mt.find()) seen.put(mt.start(), mt.group());
        Matcher mu = URL_RE.matcher(text);
        while (mu.find()) {
            int st = mu.start();
            if (seen.containsKey(st)) continue;
            String u = clean(mu.group());
            if (u.length() == 0) continue;
            seen.put(st, u);
        }
        for (String u : seen.values()) {
            boolean dup = false;
            for (String x : out) {
                if (x.equalsIgnoreCase(u)) {
                    dup = true;
                    break;
                }
            }
            if (!dup) out.add(u);
        }
        return out;
    }

    public static String extractUrl(String text) {
        if (text == null) return "";
        Matcher m = URL_RE.matcher(text);
        if (!m.find()) return "";
        return clean(m.group());
    }

    /** 从任意文本（含分享文案）里解析出候选直链。 */
    public static Result resolve(String text) {
        Result r = new Result();
        String body = text == null ? "" : text.trim();
        if (body.isEmpty()) {
            r.failReason = REASON_EMPTY;
            return r;
        }
        // 磁力链：不用抓页面，直接当成一条 BT 候选
        Matcher mg = MAGNET_RE.matcher(body);
        if (mg.find()) {
            String mag = clean(mg.group());
            r.seedUrl = mag;
            r.hits.add(new Hit(mag, "磁力", "BT", "", ""));
            return r;
        }
        // 迅雷专用链：先还原真实地址再走后续流程
        Matcher th = THUNDER_RE.matcher(body);
        if (th.find()) {
            String real = Thunder.decode(clean(th.group()));
            if (real != null && real.length() > 0) {
                if (Thunder.isMagnet(real)) {
                    r.seedUrl = real;
                    r.hits.add(new Hit(real, "磁力", "BT", "", ""));
                    return r;
                }
                body = real;
            }
        }
        String seed = extractUrl(body);
        if (seed.isEmpty()) {
            Matcher bare = BARE_URL_RE.matcher(body);
            if (bare.find()) seed = "https://" + clean(bare.group());
        }
        if (seed.isEmpty()) {
            r.failReason = looksLikeKouLing(body) ? REASON_KOU_LING : REASON_NO_LINK;
            return r;
        }
        r.seedUrl = seed;
        try {
            fetch(seed, r);
        } catch (Exception e) {
            // 不吞异常：环节定位写进失败原因与跳转链路
            r.failReason = REASON_REDIRECT + "（" + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : "：" + e.getMessage()) + "）";
        }
        if (r.hits.isEmpty()) classifyEmpty(r, seed);
        return r;
    }

    private static void fetch(String seed, Result r) throws Exception {
        String url = seed;
        StringBuilder cookieJar = new StringBuilder();
        boolean jsonBody = false;

        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(9000);
            c.setReadTimeout(9000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
            c.setRequestProperty("Accept-Encoding", "identity");
            if (cookieJar.length() > 0) {
                c.setRequestProperty("Cookie", cookieJar.toString());
            }
            collectCookies(c, cookieJar);

            int code = c.getResponseCode();
            String type = c.getContentType() == null ? "" : c.getContentType().toLowerCase();

            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.trim().length() == 0) {
                    r.failReason = REASON_REDIRECT;
                    return;
                }
                String next = resolveUrl(url, loc.trim());
                r.hops.add(url + " -> " + next);
                url = next;
                continue;
            }

            if (code == 401 || code == 403) {
                r.failReason = REASON_FORBIDDEN;
                c.disconnect();
                return;
            }
            if (code == 400 || code == 404 || code == 410) {
                r.failReason = REASON_REDIRECT;
                c.disconnect();
                return;
            }
            if (code >= 500) {
                r.failReason = REASON_REDIRECT + "（服务器 " + code + "）";
                c.disconnect();
                return;
            }

            r.cookie = cookieJar.toString();
            r.finalUrl = url;

            if (!type.startsWith("text/html") && !type.contains("json") && !type.contains("javascript")) {
                // 本身就是文件，所属页面即它自己的来源
                addHit(r, url, seed, cookieJar.toString(), 95);  // 直链文件本身可信度最高
                c.disconnect();
                return;
            }

            r.sawHtml = true;
            jsonBody = type.contains("json");
            String body = readBody(c);
            c.disconnect();
            r.bodyLen = body.length();
            body = unescape(body);
            parseBody(body, url, cookieJar.toString(), r);
            return;
        }
        r.failReason = REASON_REDIRECT;
    }

    private static void classifyEmpty(Result r, String seed) {
        if (r.failReason.length() > 0) return;
        if (r.sawM3u8) {
            r.failReason = bestOverall(r) == null ? REASON_M3U8_WEAK : REASON_M3U8_ONLY;
            return;
        }
        String probe = r.finalUrl.length() > 0 ? r.finalUrl : seed;
        String platform = platformOf(probe);
        if ("xhs".equals(platform)) {
            r.failReason = REASON_LOGIN_SIGN;
            return;
        }
        if ("douyin".equals(platform)) {
            r.failReason = REASON_DOUYIN;
            return;
        }
        if ("kuaishou".equals(platform)) {
            r.failReason = REASON_KUAISHOU;
            return;
        }
        if ("weibo".equals(platform)) {
            r.failReason = REASON_WEIBO;
            return;
        }
        if ("bilibili".equals(platform)) {
            r.failReason = REASON_BILIBILI;
            return;
        }
        if (r.sawShell) {
            r.failReason = REASON_SIGN;
            return;
        }
        if (r.sawHtml) {
            r.failReason = REASON_NO_MEDIA;
        }
    }

    /** 按 host 识别平台；识别不到返回空串。 */
    private static String platformOf(String url) {
        String h = "";
        try {
            h = new URL(url).getHost().toLowerCase();
        } catch (Exception ignored) {
        }
        if (h.contains("douyin") || h.contains("iesdouyin")) return "douyin";
        if (h.contains("kuaishou") || h.contains("gifshow") || h.contains("kwai")) return "kuaishou";
        if (h.contains("xiaohongshu") || h.contains("xhslink")) return "xhs";
        if (h.contains("weibo") || h.equals("t.cn")) return "weibo";
        if (h.contains("bilibili") || h.contains("b23.tv")) return "bilibili";
        return "";
    }

    /** 候选集合：同一个地址保留最高可信度；只存绝对 URL，输出顺序按首次出现。 */
    private static class CandidateSet {
        final LinkedHashMap<String, String> bases = new LinkedHashMap<String, String>();
        final LinkedHashMap<String, Integer> ranks = new LinkedHashMap<String, Integer>();

        void add(String url, String base, int rank) {
            Integer old = ranks.get(url);
            if (old == null) {
                bases.put(url, base);
                ranks.put(url, rank);
            } else if (rank > old.intValue()) {
                bases.put(url, base);
                ranks.put(url, rank);
            }
        }

        int size() {
            return bases.size();
        }

        String bestUrl() {
            String best = null;
            int bestRank = Integer.MIN_VALUE;
            for (Map.Entry<String, Integer> e : ranks.entrySet()) {
                if (e.getValue().intValue() > bestRank) {
                    bestRank = e.getValue().intValue();
                    best = e.getKey();
                }
            }
            return best == null ? "" : best;
        }

        int bestRank() {
            int best = Integer.MIN_VALUE;
            for (Integer v : ranks.values()) {
                if (v.intValue() > best) best = v.intValue();
            }
            return best == Integer.MIN_VALUE ? 0 : best;
        }
    }

    /**
     * 网页内视频候选解析。
     *
     * 精度策略：结构化字段优先（og:video / <video> / JSON 播放字段），
     * 再用品类、分辨率、广告/预览/缩略图特征做加权；普通正文里的裸链接只作低分兜底。
     * 图片、封面、字幕、网页地址一律不进候选；m3u8 单独收集并和 MP4 比较可信度。
     */
    private static String extractPageTitle(String body, String pageUrl) {
        if (body == null || body.length() == 0) return "";
        Matcher og = OG_TITLE_RE.matcher(body);
        if (og.find()) {
            String t = FileNameUtil.cleanTitle(decodeEntities(og.group(1)), pageUrl);
            if (t.length() > 0) return t;
        }
        Matcher ogr = OG_TITLE_REV_RE.matcher(body);
        if (ogr.find()) {
            String t = FileNameUtil.cleanTitle(decodeEntities(ogr.group(1)), pageUrl);
            if (t.length() > 0) return t;
        }
        Matcher mt = PAGE_TITLE_RE.matcher(body);
        if (mt.find()) return FileNameUtil.cleanTitle(decodeEntities(mt.group(1)), pageUrl);
        return "";
    }

    private static void parseBody(String body, String pageUrl, String cookie, Result r) {
        if (r.pageTitle.length() == 0) r.pageTitle = extractPageTitle(body, pageUrl);
        CandidateSet media = new CandidateSet();
        CandidateSet hls = new CandidateSet();

        collect(body, OG_VIDEO_RE, media, hls, pageUrl, 100);
        collect(body, VIDEO_TAG_RE, media, hls, pageUrl, 95);
        collect(body, JSON_MEDIA_RE, media, hls, pageUrl, 80);
        collectUrlList(body, media, hls, pageUrl, 75);
        collect(body, ATTR_SRC_RE, media, hls, pageUrl, 55);
        if (looksLikeDouyin(body, pageUrl)) {
            collectVideoId(body, media, hls, pageUrl, 70);
        }
        collectUrl(body, media, hls, pageUrl, 20);
        collect(body, M3U8_ANY_RE, media, hls, pageUrl, 30);

        if (hls.size() > 0) {
            r.sawM3u8 = true;
            r.m3u8Url = hls.bestUrl();
            r.m3u8Rank = hls.bestRank();
        }

        if (media.size() == 0) {
            boolean looksJson = body.trim().startsWith("{") || body.trim().startsWith("[");
            if (looksJson) {
                r.failReason = REASON_JSON;
                return;
            }
            // 平台 SSR 空壳：页面只挂了 _ROUTER_DATA / loaderData / RENDER_DATA / __INITIAL_STATE__，
            // 没有 video 详情字段，直链由前端 JS 带签名请求，静态 HTML 抽不到。
            if (body.contains("_ROUTER_DATA") || body.contains("loaderData")
                    || body.contains("RENDER_DATA") || body.contains("__INITIAL_STATE__")) {
                r.sawShell = true;
            }
            return;
        }
        for (Map.Entry<String, String> e : media.bases.entrySet()) {
            Integer rank = media.ranks.get(e.getKey());
            addHit(r, e.getKey(), e.getValue(), cookie, rank == null ? 0 : rank.intValue());
        }
    }

    private static void addHit(Result r, String url, String referer, String cookie) {
        addHit(r, url, referer, cookie, 0);
    }

    private static void addHit(Result r, String url, String referer, String cookie, int rank) {
        for (int i = 0; i < r.hits.size(); i++) {
            Hit h = r.hits.get(i);
            if (h.url.equals(url)) {
                if (rank > h.rank) {
                    r.hits.set(i, new Hit(url, kindOf(url), "网页解析", referer, cookie, rank));
                }
                return;
            }
        }
        r.hits.add(new Hit(url, kindOf(url), "网页解析", referer, cookie, rank));
    }

    private static void collect(String body, Pattern p, CandidateSet media, CandidateSet hls,
                                String base, int weight) {
        Matcher m = p.matcher(body);
        int seen = 0;
        while (m.find() && seen < 80) {
            addCandidate(m.group(1), base, weight, media, hls);
            seen++;
        }
    }

    /** 无捕获组正则：整段匹配作为候选。 */
    private static void collectUrl(String body, CandidateSet media, CandidateSet hls,
                                   String base, int weight) {
        Matcher m = URL_RE.matcher(body);
        int seen = 0;
        while (m.find() && seen < 80) {
            addCandidate(m.group(), base, weight, media, hls);
            seen++;
        }
    }

    /** url_list / backupUrl 数组里逐个字符串过滤，避免把图片、头像混进候选。 */
    private static void collectUrlList(String body, CandidateSet media, CandidateSet hls,
                                       String base, int weight) {
        Matcher m = URL_LIST_BLOCK_RE.matcher(body);
        int blocks = 0;
        while (m.find() && blocks < 12) {
            Matcher q = QUOTED_RE.matcher(m.group(1));
            int seen = 0;
            while (q.find() && seen < 40) {
                addCandidate(q.group(1), base, weight, media, hls);
                seen++;
            }
            blocks++;
        }
    }

    /** 抖音 video_id：拼 aweme.snssdk.com 播放地址。只在抖音落地页里使用，避免误抓广告位 id。 */
    private static void collectVideoId(String body, CandidateSet media, CandidateSet hls,
                                       String base, int weight) {
        Matcher m = DOUYIN_VIDEO_ID_RE.matcher(body);
        int seen = 0;
        while (m.find() && seen < 12) {
            String vid = clean(m.group(1));
            if (vid.length() > 0) {
                addCandidate("https://aweme.snssdk.com/aweme/v1/play/?video_id=" + vid,
                        base, weight, media, hls);
            }
            seen++;
        }
    }

    private static void addCandidate(String raw, String base, int weight,
                                     CandidateSet media, CandidateSet hls) {
        if (raw == null || raw.trim().length() == 0) return;
        String u = normalize(clean(decodeEntities(raw)), base);
        if (u == null) return;
        int quality = weight + urlQuality(u);
        if (isM3U8Url(u)) {
            hls.add(u, base, quality);
            return;
        }
        if (!isMediaUrl(u)) return;
        media.add(u, base, quality);
    }

    /** 是否是视频/音频文件（不是图片、网页、字幕、JSON）。 */
    private static boolean isMediaUrl(String url) {
        try {
            URL u = new URL(url);
            String scheme = u.getProtocol();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
            String ext = extOf(u.getPath());
            if (VIDEO_EXT.contains(ext) || AUDIO_EXT.contains(ext)) return true;
            String q = u.getQuery() == null ? "" : u.getQuery().toLowerCase();
            if (q.contains("mime=video") || q.contains("mime_type=video")
                    || q.contains("mime=audio") || q.contains("mime_type=audio")
                    || q.contains("format=mp4") || q.contains("format=m4a")
                    || q.contains("format=webm") || q.contains("type=video")
                    || q.contains("video_id=")) {
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isM3U8Url(String url) {
        try {
            URL u = new URL(url);
            String path = u.getPath() == null ? "" : u.getPath().toLowerCase();
            String ext = extOf(path);
            if (HLS_EXT.contains(ext)) return true;
            String q = u.getQuery() == null ? "" : u.getQuery().toLowerCase();
            return q.contains("m3u8") || q.contains("format=hls") || q.contains("type=hls");
        } catch (Exception e) {
            return false;
        }
    }

    private static String extOf(String path) {
        if (path == null) return "";
        String p = path.toLowerCase();
        int slash = p.lastIndexOf('/');
        String name = slash >= 0 ? p.substring(slash + 1) : p;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1);
    }

    /** URL 质量分：干净的主视频加分；广告、预览、封面、低清、水印降分。 */
    private static int urlQuality(String url) {
        String lower = url.toLowerCase();
        int q = 0;
        String ext = extOf(pathOf(url));
        if ("mp4".equals(ext) || "m4v".equals(ext) || "mov".equals(ext)
                || "webm".equals(ext) || "mkv".equals(ext)) q += 8;
        if (HLS_EXT.contains(ext)) q += 5;
        if (BAD_TOKEN_RE.matcher(lower).find()) q -= 50;
        if (lower.contains("playwm")) q -= 50;
        if (lower.contains("_1.mp4")) q -= 40;
        if (lower.contains("/ad/") || lower.contains("/ads/") || lower.contains("/ad.mp4")
                || lower.contains("/ads.mp4") || lower.contains("preroll")) q -= 60;
        if (lower.contains("doubleclick") || lower.contains("googlesyndication")
                || lower.contains("adservice") || lower.contains("vast")) q -= 70;
        if (lower.contains("1080") || lower.contains("2160") || lower.contains("4k")) q += 10;
        else if (lower.contains("720")) q += 6;
        else if (lower.contains("480")) q -= 2;
        else if (lower.contains("360") || lower.contains("240")) q -= 8;
        String path = pathOf(url);
        if (path.contains("video") || path.contains("play") || path.contains("stream")
                || path.contains("media") || path.contains("hls") || path.contains("dash")) q += 4;
        return q;
    }

    private static String pathOf(String url) {
        try {
            String p = new URL(url).getPath();
            return p == null ? "" : p.toLowerCase();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean looksLikeDouyin(String body, String pageUrl) {
        String b = body == null ? "" : body.toLowerCase();
        String p = pageUrl == null ? "" : pageUrl.toLowerCase();
        return b.contains("aweme") || b.contains("douyin") || p.contains("douyin") || p.contains("iesdouyin");
    }

    private static String decodeEntities(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#34;", "\"").replace("&#x22;", "\"")
                .replace("&#39;", "'").replace("&#x27;", "'")
                .replace("&#x2f;", "/").replace("&#x2F;", "/")
                .replace("&#47;", "/")
                .replace("\\u0026", "&").replace("\\u002F", "/").replace("\\u002f", "/");
    }

    /**
     * 链接修复入口：处理复制/网页里常见的畸形链接。
     * 只做“还原”，不猜被截断后丢掉的参数；丢参数的链接只能重抓原页。
     */
    public static String repairUrl(String raw, String base) {
        if (raw == null) return null;
        String u = raw;
        u = u.replace("\uFEFF", "").replace("\u200B", "").replace("\u200C", "")
                .replace("\u200D", "").replace("\r", "").replace("\n", "")
                .replace("\t", "");
        u = u.trim();
        // 复制时常把整条 URL 包在引号/反引号里
        while (u.length() >= 2) {
            char a = u.charAt(0), z = u.charAt(u.length() - 1);
            if ((a == '"' && z == '"') || (a == '\'' && z == '\'')
                    || (a == '`' && z == '`') || (a == '“' && z == '”')) {
                u = u.substring(1, u.length() - 1).trim();
            } else break;
        }
        u = clean(decodeEntities(unescape(u)));
        u = u.replace("&#58;", ":").replace("&#x3a;", ":").replace("&#x3A;", ":")
                .replace("&#38;", "&").replace("&#x26;", "&");
        // 有些页面把整条 URL 做了 2~3 层 URL 编码
        for (int i = 0; i < 3; i++) {
            String low = u.toLowerCase();
            if (!(low.startsWith("http%3a%2f%2f") || low.startsWith("https%3a%2f%2f"))) break;
            try {
                String d = java.net.URLDecoder.decode(u, "UTF-8");
                if (d.equals(u)) break;
                u = d;
            } catch (Exception ignored) {
                break;
            }
        }
        // 行内空格通常是复制折行留下的；只在 URL 里转义，不破坏查询参数
        if (u.indexOf(' ') >= 0) u = u.replace(" ", "%20");
        if (u.startsWith("www.")) u = "https://" + u;
        if (u.length() > 1 && u.startsWith("/") && !u.startsWith("//")) {
            // /path 这种没有域名的相对路径交给 normalize 按页面地址补全
            if (base == null || base.length() == 0) return null;
        }
        return normalize(u, base);
    }

    private static String normalize(String u, String base) {
        if (u == null) return null;
        u = u.trim().replace("\\/", "/");
        if (u.startsWith("//")) u = "https:" + u;
        // 少数播放器把整条 URL 做了 URL 编码（https%3A%2F%2F...），只还原 scheme 部分。
        if (u.regionMatches(true, 0, "https%3A%2F%2F", 0, 15)
                || u.regionMatches(true, 0, "http%3A%2F%2F", 0, 14)) {
            try {
                u = java.net.URLDecoder.decode(u, "UTF-8");
            } catch (Exception ignored) {
            }
        }
        if (!u.regionMatches(true, 0, "http", 0, 4)) {
            try {
                u = new URL(new URL(base), u).toString();
            } catch (Exception ignored) {
                return null;
            }
        }
        // 回指页面自身的相对地址不是媒体候选，跳过。
        try {
            URL baseUrl = new URL(base);
            URL cand = new URL(u);
            if (cand.getHost().equals(baseUrl.getHost())
                    && cand.getPath().equals(baseUrl.getPath())) {
                return null;
            }
        } catch (Exception ignored) {
        }
        // 去掉锚点，避免同一个文件因 #fragment 重复；锚点不会发给服务器。
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        // 抖音 playwm 是带水印预览版，只有抖音域名才替换；其他站点不能盲改路径。
        String lower = u.toLowerCase();
        if (lower.contains("douyin") || lower.contains("iesdouyin") || lower.contains("amemv")) {
            u = u.replace("/playwm/", "/play/");
        }
        return u;
    }

    private static void collectCookies(HttpURLConnection c, StringBuilder jar) {
        Map<String, List<String>> headers = c.getHeaderFields();
        if (headers == null) return;
        List<String> setCookies = null;
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie")) {
                setCookies = e.getValue();
                break;
            }
        }
        if (setCookies == null) return;
        for (String sc : setCookies) {
            if (sc == null) continue;
            String pair = sc.split(";")[0].trim();
            if (pair.length() == 0 || !pair.contains("=")) continue;
            if (jar.length() > 0) jar.append("; ");
            jar.append(pair);
        }
    }

    private static String readBody(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            total += n;
            if (total > 2 * 1024 * 1024) break;  // 长页面播放地址常在 400KB 之后，放大到 2MB
        }
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static String unescape(String s) {
        return s.replace("\\u002F", "/").replace("\\u002f", "/")
                .replace("\\/", "/").replace("&amp;", "&")
                .replace("\\u0026", "&");
    }

    private static String clean(String s) {
        if (s == null) return "";
        String u = s.trim();
        String tail = ",;:\"'，。！？、；：…）】」』》”’";
        while (u.length() > 0 && tail.indexOf(u.charAt(u.length() - 1)) >= 0) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    private static String resolveUrl(String base, String loc) throws Exception {
        return new URL(new URL(base), loc).toString();
    }

    // ---------------------------------------------------------------- 整页抓取
    public static class PageResult {
        public final java.util.List<String> links = new java.util.ArrayList<>();
        public String pageUrl = "";
        public String pageTitle = "";
        public String cookie = "";
        public String error = "";
        public boolean sawHtml;
    }

    private static final Pattern LINK_ATTR_RE = Pattern.compile(
            "(?:href|src|data-src|data-original|data-url|data-href)\\s*=\\s*[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_IN_TEXT_RE = Pattern.compile("https?://[^\\s\"'<>\\\\]+");

    /** 可下载后缀白名单：图片/音视频/压缩包/文档/安装包/种子。 */
    private static final java.util.HashSet<String> DL_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList(
                    "mp4", "mkv", "avi", "mov", "flv", "wmv", "webm", "m4v", "ts", "m3u8",
                    "mp3", "m4a", "aac", "flac", "wav", "ape", "ogg",
                    "zip", "rar", "7z", "tar", "gz", "bz2", "xz", "torrent",
                    "apk", "exe", "msi", "dmg", "iso", "img",
                    "pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv",
                    "bin", "dat", "img", "raw",
                    "jpg", "jpeg", "png", "gif", "webp", "bmp", "svg"));

    /** 地址是否以可下载的后缀结尾（忽略查询串/锚点）。 */
    public static boolean looksDownloadable(String url) {
        try {
            java.net.URL u = new java.net.URL(url);
            String scheme = u.getProtocol();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) return false;
            String path = u.getPath() == null ? "" : u.getPath();
            String name = path.substring(path.lastIndexOf('/') + 1);
            int dot = name.lastIndexOf('.');
            if (dot < 0 || dot == name.length() - 1) return false;
            return DL_EXT.contains(name.substring(dot + 1).toLowerCase());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 整页抓取：把一个页面里所有看起来能下的链接捞出来（html / json 都认）。
     * 只做静态 HTML 抽取，不跑 JS；返回按出现顺序去重的绝对地址，最多 limit 条。
     */
    public static PageResult grabPage(String seed, int limit) {
        PageResult pr = new PageResult();
        if (seed == null || seed.trim().length() == 0) {
            pr.error = REASON_EMPTY;
            return pr;
        }
        String url = seed.trim();
        if (!(url.startsWith("http://") || url.startsWith("https://"))) url = "https://" + url;
        if (limit <= 0) limit = 80;
        StringBuilder jar = new StringBuilder();
        String body = null;
        String type = "";
        try {
            for (int hop = 0; hop < 6; hop++) {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(9000);
                c.setReadTimeout(9000);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept", "*/*");
                c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
                c.setRequestProperty("Accept-Encoding", "identity");
                if (jar.length() > 0) c.setRequestProperty("Cookie", jar.toString());
                collectCookies(c, jar);
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    if (loc == null || loc.trim().length() == 0) {
                        pr.error = "页面跳转缺少目标地址";
                        return pr;
                    }
                    url = resolveUrl(url, loc.trim());
                    continue;
                }
                if (code == 401 || code == 403) {
                    c.disconnect();
                    pr.error = "这个页面需要登录或拒绝访问（HTTP " + code + "）";
                    return pr;
                }
                if (code != 200) {
                    c.disconnect();
                    pr.error = "页面打不开（HTTP " + code + "）";
                    return pr;
                }
                type = c.getContentType() == null ? "" : c.getContentType().toLowerCase();
                if (!type.startsWith("text/html") && !type.contains("json")
                        && !type.contains("javascript")) {
                    // 本身就是个文件：直接把地址返回，由调用方决定下不下
                    c.disconnect();
                    pr.pageUrl = url;
                    pr.links.add(url);
                    return pr;
                }
                body = readBody(c);
                c.disconnect();
                break;
            }
        } catch (Exception e) {
            pr.error = "抓页面失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return pr;
        }
        if (body == null) {
            pr.error = "页面读不出内容";
            return pr;
        }
        pr.pageUrl = url;
        pr.cookie = jar.toString();
        pr.sawHtml = true;
        body = unescape(body);
        pr.pageTitle = extractPageTitle(body, url);
        java.util.LinkedHashMap<String, Boolean> found = new java.util.LinkedHashMap<>();
        Matcher m = LINK_ATTR_RE.matcher(body);
        while (m.find() && found.size() < limit * 4) {
            String u = normalize(clean(m.group(1)), url);
            if (u != null && looksDownloadable(u)) found.put(u, Boolean.TRUE);
        }
        Matcher m2 = URL_IN_TEXT_RE.matcher(body);
        while (m2.find() && found.size() < limit * 4) {
            String u = clean(m2.group());
            if (looksDownloadable(u)) found.put(u, Boolean.TRUE);
        }
        for (String u : found.keySet()) {
            if (pr.links.size() >= limit) break;
            pr.links.add(u);
        }
        return pr;
    }

    private static String kindOf(String url) {
        String ext = extOf(pathOf(url));
        if ("mp4".equals(ext)) return "MP4";
        if ("m4v".equals(ext)) return "M4V";
        if ("mov".equals(ext)) return "MOV";
        if ("flv".equals(ext)) return "FLV";
        if ("wmv".equals(ext)) return "WMV";
        if ("webm".equals(ext)) return "WEBM";
        if ("mkv".equals(ext)) return "MKV";
        if ("avi".equals(ext)) return "AVI";
        if ("3gp".equals(ext)) return "3GP";
        if ("ts".equals(ext)) return "TS";
        if ("m4s".equals(ext)) return "M4S";
        if ("m3u8".equals(ext) || "m3u".equals(ext)) return "M3U8";
        if ("m4a".equals(ext)) return "M4A";
        if ("mp3".equals(ext)) return "MP3";
        if ("aac".equals(ext)) return "AAC";
        if ("flac".equals(ext)) return "FLAC";
        if ("wav".equals(ext)) return "WAV";
        if ("ogg".equals(ext)) return "OGG";
        if ("opus".equals(ext)) return "OPUS";
        return "文件";
    }

    /**
     * 多候选择优：按「上下文来源 + URL 质量」综合分排序，而不是只看后缀。
     * 普通正文里的低分兜底、封面图、广告片、预览片会被过滤或降权；没有可信候选时返回 null，
     * 让上层显示解析失败，而不是把封面图当视频下下来。
     */
    public static Hit bestHit(List<Hit> hits) {
        if (hits == null || hits.isEmpty()) return null;
        Hit best = null;
        int bestScore = Integer.MIN_VALUE;
        for (Hit h : hits) {
            if (h == null || h.url == null || h.url.length() == 0) continue;
            if ("图片".equals(h.kind)) continue;
            int score = scoreOf(h);
            if (score < 90) continue;  // 来源和 URL 质量都太弱的候选，宁可不返回
            if (score > bestScore) {
                bestScore = score;
                best = h;
            }
        }
        return best;
    }

    /** 同时考虑普通媒体命中和 m3u8 命中：m3u8 可信度更高时返回切片地址。 */
    public static Hit bestOverall(Result r) {
        if (r == null) return null;
        Hit best = bestHit(r.hits);
        int bestScore = best == null ? Integer.MIN_VALUE : scoreOf(best);
        int m3u8Score = r.m3u8Rank + kindScore("M3U8");
        if (r.m3u8Url != null && r.m3u8Url.length() > 0
                && m3u8Score >= 90 && m3u8Score > bestScore) {
            return new Hit(r.m3u8Url, "M3U8", "网页解析", r.finalUrl, r.cookie, r.m3u8Rank);
        }
        return best;
    }

    public static int scoreOf(Hit h) {
        if (h == null) return Integer.MIN_VALUE;
        return kindScore(h.kind) + h.rank;
    }

    private static int kindScore(String kind) {
        if ("M3U8".equals(kind)) return 95;
        if ("M4S".equals(kind)) return 90;
        if ("MP4".equals(kind) || "M4V".equals(kind) || "MOV".equals(kind)
                || "WEBM".equals(kind) || "MKV".equals(kind)) return 100;
        if ("FLV".equals(kind) || "WMV".equals(kind) || "AVI".equals(kind) || "3GP".equals(kind)
                || "TS".equals(kind)) return 90;
        if ("M4A".equals(kind) || "MP3".equals(kind) || "AAC".equals(kind)
                || "FLAC".equals(kind) || "WAV".equals(kind) || "OGG".equals(kind)
                || "OPUS".equals(kind)) return 80;
        if ("图片".equals(kind)) return -100;
        return 50;
    }
}
