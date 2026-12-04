package com.jifeng.download;

import android.util.Base64;

import java.io.File;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 下载文件名统一入口。
 *
 * 目标：同一份文件在任务卡、云匣、系统下载目录里都得到同一个干净、可读、
 * 不会撞车的名字。解析优先级：Content-Disposition > URL 路径/查询参数 > 主机名。
 * 扩展名以服务器声明和文件头为准，网页/接口的 .php/.html 会被真实扩展名替换。
 */
public final class FileNameUtil {

    private static final int MAX_BYTES = 200;
    private static final Pattern COUNTER = Pattern.compile("^(.*) \\((\\d{1,3})\\)$");
    private static final Pattern EXT = Pattern.compile("[a-z0-9]{1,12}");

    private FileNameUtil() {
    }

    /** 通用清洗：Unicode 归一化、去控制字符、替换路径/非法字符、限长、避开 Windows 保留名。 */
    public static String clean(String raw) {
        if (raw == null) return "未命名文件";
        String s = raw;
        s = s.replace('\uFEFF', ' ');
        try {
            s = Normalizer.normalize(s, Normalizer.Form.NFKC);
        } catch (Throwable ignored) {
        }
        // 路径分隔符和 Windows/Android 都不适合出现在文件名里的字符统一换成下划线。
        s = s.replace('\\', '_').replace('/', '_')
                .replace(':', '_').replace('*', '_').replace('?', '_')
                .replace('"', '_').replace('<', '_').replace('>', '_')
                .replace('|', '_');
        // 控制字符、方向控制符、零宽字符。
        s = s.replaceAll("[\\p{Cntrl}\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F]", " ");
        s = s.replaceAll("\\s+", " ").trim();
        while (s.startsWith(".")) s = s.substring(1);
        while (s.endsWith(".") || s.endsWith(" ")) s = s.substring(0, s.length() - 1);
        if (s.length() == 0) return "未命名文件";
        if (".".equals(s) || "..".equals(s)) return "未命名文件";

        String ext = extOf(s);
        String stem = ext.length() == 0 ? s : s.substring(0, s.length() - ext.length() - 1);
        if (isReservedStem(stem)) stem = "_" + stem;
        s = ext.length() == 0 ? stem : stem + "." + ext;
        return limitBytes(s);
    }

    /**
     * 网页标题转文件名。只接受像“节目名”的标题；站点名、播放器名、通用标题一律返回空，
     * 交给 URL / Content-Disposition 兜底，避免把“视频播放 - 某某网”当成片名。
     */
    public static String cleanTitle(String raw, String pageUrl) {
        if (raw == null) return "";
        String s = raw.replaceAll("(?is)<script.*?</script>", " ")
                .replaceAll("(?is)<style.*?</style>", " ")
                .replaceAll("(?s)<[^>]+>", " ");
        s = decodeEntities(s).replace('\u00A0', ' ');
        s = clean(s);
        if (s.length() == 0 || "未命名文件".equals(s)) return "";
        s = stripSiteSuffix(s, pageUrl);
        s = s.replaceAll("(?i)\\s*(在线观看|在线播放|免费观看|高清观看|手机观看|视频在线观看)$", "").trim();
        s = s.replaceAll("^[\\[【(（]?(?:高清|超清|蓝光|4K|1080P|720P|HD)[\\]】)）]?\\s*", "").trim();
        s = s.replaceAll("\\s{2,}", " ").trim();
        if (s.length() < 2 || s.length() > 90) return "";
        String low = s.toLowerCase(Locale.US);
        if (low.equals("视频") || low.equals("在线视频") || low.equals("视频播放")
                || low.equals("播放") || low.equals("下载") || low.equals("文件下载")
                || low.equals("untitled") || low.equals("无标题") || low.equals("首页")
                || low.equals("loading") || low.equals("404") || low.contains("not found")
                || low.equals("腾讯视频") || low.equals("爱奇艺") || low.equals("优酷")
                || low.equals("哔哩哔哩") || low.equals("bilibili") || low.equals("抖音")
                || low.equals("快手") || low.equals("西瓜视频") || low.equals("百度一下，你就知道")) {
            return "";
        }
        if (s.matches("^[-_\\s\\d.]+$")) return "";
        return clean(s);
    }

    private static String stripSiteSuffix(String s, String pageUrl) {
        int cut = -1;
        String[] seps = {" - ", " – ", " — ", " | ", " _ ", "·"};
        for (String sep : seps) {
            int i = s.lastIndexOf(sep);
            if (i > 0 && i > cut) cut = i;
        }
        if (cut <= 0) return s;
        String head = s.substring(0, cut).trim();
        String tail = s.substring(cut).trim();
        if (head.length() < 2 || tail.length() > 24) return s;
        String host = "";
        try {
            if (pageUrl != null) host = new URL(pageUrl).getHost();
        } catch (Throwable ignored) {
        }
        host = host == null ? "" : host.toLowerCase(Locale.US).replace("www.", "");
        String low = tail.toLowerCase(Locale.US);
        boolean siteLike = low.matches(".*(视频|影视|影院|电影|电视剧|网站|在线|播放|频道|直播|tv|app|官网|首页|下载|资源|网盘).*");
        boolean hostLike = host.length() > 0 && (low.contains(host) || host.contains(low.replace(" ", "")));
        if (siteLike || hostLike) return head;
        return s;
    }

    /** URL 里的文件名：优先路径最后一段；路径是 download.php/getfile 这类接口时，改看查询参数。 */
    public static String fromUrl(String url) {        if (url == null) return "未命名文件";
        String low = url.toLowerCase(Locale.US);
        if (low.startsWith("magnet:")) return fromMagnet(url);
        try {
            URL u = new URL(url);
            String path = u.getPath() == null ? "" : u.getPath();
            List<String> segs = pathSegments(path);
            String last = segs.isEmpty() ? "" : segs.get(segs.size() - 1);
            if (last.length() > 0) {
                last = stripPathParams(last);
                if (last.length() > 0) last = decodePath(last);
            }
            String queryName = queryName(u.getQuery());
            String base;
            if (last.length() == 0) {
                base = queryName.length() > 0 ? queryName : hostBase(u);
            } else if (isGenericStem(stemOf(last)) && queryName.length() > 0) {
                base = queryName;
            } else if (isGenericStem(stemOf(last))) {
                String parent = previousMeaningful(segs, segs.size() - 2);
                base = parent.length() > 0 ? parent + "_" + last : hostBase(u) + "_" + last;
            } else {
                base = last;
            }
            base = unquote(base);
            return clean(repairMojibake(base));
        } catch (Throwable e) {
            String fallback = url;
            int q = fallback.indexOf('?');
            if (q >= 0) fallback = fallback.substring(0, q);
            int slash = Math.max(fallback.lastIndexOf('/'), fallback.lastIndexOf('\\'));
            if (slash >= 0) fallback = fallback.substring(slash + 1);
            return clean(repairMojibake(fallback));
        }
    }

    /** Content-Disposition：完整支持 filename*、引号、转义、RFC2047 与常见的 UTF-8 乱码修复。 */
    public static String fromDisposition(String cd) {
        if (cd == null || cd.trim().length() == 0) return "";
        List<String> parts = splitParams(cd);
        String star = null;
        String plain = null;
        for (int i = 0; i < parts.size(); i++) {
            String p = parts.get(i);
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String key = p.substring(0, eq).trim().toLowerCase(Locale.US);
            String val = p.substring(eq + 1).trim();
            if ("filename*".equals(key)) star = val;
            else if ("filename".equals(key)) plain = val;
        }
        String out = "";
        if (star != null && star.length() > 0) {
            out = decodeExtValue(star);
        }
        if (out.length() == 0 && plain != null && plain.length() > 0) {
            String v = unquote(plain);
            v = repairMojibake(v);
            v = decodeRfc2047(v);
            v = percentDecode(v, false);
            out = v;
        }
        if (out.length() == 0) return "";
        out = basename(out);
        return clean(repairMojibake(out));
    }

    /** 磁力链接：优先 dn 参数，其次 btih 前 8 位。 */
    public static String fromMagnet(String url) {
        String query = "";
        int q = url == null ? -1 : url.indexOf('?');
        if (q >= 0) query = url.substring(q + 1);
        String dn = "";
        String hash = "";
        for (String p : query.split("&")) {
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String k = p.substring(0, eq).toLowerCase(Locale.US);
            String v = p.substring(eq + 1);
            if ("dn".equals(k) && dn.length() == 0) dn = percentDecode(v, true);
            if ("xt".equals(k) && hash.length() == 0) {
                int bt = v.toLowerCase(Locale.US).indexOf("btih:");
                if (bt >= 0) hash = v.substring(bt + 5);
            }
        }
        if (dn.length() > 0) return clean(repairMojibake(dn));
        if (hash.length() > 8) return "磁力_" + hash.substring(0, 8).toUpperCase(Locale.US);
        return "磁力任务";
    }

    /** HLS：index.m3u8 这种通用入口名改用上一级目录，避免一堆任务都叫 index.ts/index.mp4。 */
    public static String playlistName(String url) {
        try {
            URL u = new URL(url);
            String path = u.getPath() == null ? "" : u.getPath();
            List<String> segs = pathSegments(path);
            if (segs.isEmpty()) return hostBase(u);
            String last = stripPathParams(segs.get(segs.size() - 1));
            last = decodePath(last);
            String stem = stemOf(last);
            if (!isGenericStem(stem)) return clean(stem);
            String nearest = "";
            for (int i = segs.size() - 2; i >= 0; i--) {
                String s = stemOf(decodePath(stripPathParams(segs.get(i))));
                if (s.length() == 0 || isGenericStem(s) || isQuality(s)) continue;
                nearest = s;
                break;
            }
            // 1080p 这类清晰度目录放在后面；再往前找一个有意义的节目名更可读。
            String quality = "";
            for (int i = segs.size() - 2; i >= 0; i--) {
                String s = stemOf(decodePath(stripPathParams(segs.get(i))));
                if (isQuality(s)) {
                    quality = s;
                    break;
                }
                if (s.length() > 0 && !isGenericStem(s)) break;
            }
            if (nearest.length() == 0) nearest = hostBase(u);
            String base = nearest;
            if (quality.length() > 0 && !nearest.equals(quality)) base = nearest + "_" + quality;
            return clean(base);
        } catch (Throwable e) {
            return fromUrl(url);
        }
    }

    /** 追加/纠正扩展名。空扩展名直接补；.php/.html 这类接口壳换成真实扩展名。 */
    public static String withExt(String name, String ext) {
        return withExt(name, ext, true);
    }

    public static String withExt(String name, String ext, boolean replaceJunk) {
        String n = clean(name);
        String e = normalizeExt(ext);
        if (e.length() == 0) return n;
        String cur = extOf(n);
        if (cur.equals(e)) return n;
        if (cur.length() == 0) return limitBytes(n + "." + e);
        if (replaceJunk && isJunkExt(cur)) {
            String stem = n.substring(0, n.length() - cur.length() - 1);
            return limitBytes(stem + "." + e);
        }
        return n;
    }

    public static String applyExt(String name, String ext) {
        return withExt(name, ext, false);
    }

    public static String ensureExt(String name, String ext) {
        return withExt(name, ext, true);
    }

    public static String extOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot >= name.length() - 1) return "";
        String e = name.substring(dot + 1).toLowerCase(Locale.US);
        if (!EXT.matcher(e).matches() || !e.matches(".*[a-z].*")) return "";
        return e;
    }

    public static String stemOf(String name) {
        if (name == null) return "";
        String ext = extOf(name);
        return ext.length() == 0 ? name : name.substring(0, name.length() - ext.length() - 1);
    }

    /** 同名文件从 “文件名 (1).扩展名” 开始；已有 (1) 时接着 (2)，不会叠成 (1) (1)。 */
    public static String unique(File dir, String name) {
        return unique(dir, name, null, ".jfstate");
    }

    public static String unique(File dir, String name, File ownState, String stateSuffix) {
        String wanted = clean(name);
        if (!conflict(dir, wanted, ownState, stateSuffix)) return wanted;
        String ext = renameExt(wanted);
        String stem = ext.length() == 0 ? wanted : wanted.substring(0, wanted.length() - ext.length());
        int start = 1;
        Matcher m = COUNTER.matcher(stem);
        if (m.matches()) {
            stem = m.group(1);
            try {
                start = Integer.parseInt(m.group(2)) + 1;
            } catch (Throwable ignored) {
            }
        }
        for (int i = start; i < 10000; i++) {
            String candidate = stem + " (" + i + ")" + ext;
            if (!conflict(dir, candidate, ownState, stateSuffix)) return candidate;
        }
        return limitBytes(stem + " (" + System.currentTimeMillis() + ")" + ext);
    }

    /** 把 URL 查询串里像文件名的参数取出来（filename/name/file/download/fname）。 */
    private static String queryName(String rawQuery) {
        if (rawQuery == null || rawQuery.length() == 0) return "";
        String best = "";
        for (String p : rawQuery.split("&")) {
            int eq = p.indexOf('=');
            if (eq <= 0) continue;
            String k = p.substring(0, eq).toLowerCase(Locale.US);
            boolean wanted = "filename".equals(k) || "file".equals(k) || "name".equals(k)
                    || "download".equals(k) || "fname".equals(k);
            if (!wanted) continue;
            String v = percentDecode(p.substring(eq + 1), true);
            v = unquote(repairMojibake(v));
            int slash = Math.max(v.lastIndexOf('/'), v.lastIndexOf('\\'));
            if (slash >= 0) v = v.substring(slash + 1);
            v = clean(v);
            if (v.length() > 0 && !"未命名文件".equals(v)) {
                if (best.length() == 0 || extOf(v).length() > extOf(best).length()) best = v;
            }
        }
        return best;
    }

    private static String hostBase(URL u) {
        String host = u == null ? "" : u.getHost();
        if (host == null) host = "";
        host = host.replace(':', '_');
        if (host.startsWith("www.")) host = host.substring(4);
        return host.length() == 0 ? "未命名文件" : clean(host);
    }

    private static List<String> pathSegments(String path) {
        List<String> out = new ArrayList<String>();
        if (path == null) return out;
        for (String s : path.replace('\\', '/').split("/")) {
            if (s.length() > 0) out.add(s);
        }
        return out;
    }

    private static String previousMeaningful(List<String> segs, int from) {
        for (int i = from; i >= 0; i--) {
            String s = stemOf(decodePath(stripPathParams(segs.get(i))));
            if (s.length() == 0 || isGenericStem(s) || isQuality(s)) continue;
            return clean(s);
        }
        return "";
    }

    private static String stripPathParams(String s) {
        if (s == null) return "";
        int semi = s.indexOf(';');
        return semi >= 0 ? s.substring(0, semi) : s;
    }

    private static boolean isGenericStem(String stem) {
        if (stem == null) return true;
        String s = stem.toLowerCase(Locale.US);
        return s.length() == 0 || s.equals("index") || s.equals("default") || s.equals("playlist")
                || s.equals("play_list") || s.equals("master") || s.equals("main")
                || s.equals("media") || s.equals("chunklist") || s.equals("prog_index")
                || s.equals("init") || s.equals("stream") || s.equals("play")
                || s.equals("download") || s.equals("downloadfile") || s.equals("file")
                || s.equals("getfile") || s.equals("get") || s.equals("dl")
                || s.equals("attachment") || s.equals("proxy") || s.equals("redirect")
                || s.equals("go") || s.equals("out") || s.equals("open") || s.equals("fetch")
                || s.equals("untitled") || s.equals("temp") || s.equals("tmp");
    }

    private static boolean isQuality(String s) {
        if (s == null) return false;
        String q = s.toLowerCase(Locale.US).replace("p", "").replace("i", "");
        return q.matches("\\d{3,4}") || q.equals("hd") || q.equals("sd") || q.equals("fhd")
                || q.equals("uhd") || q.equals("4k") || q.equals("8k") || q.equals("hdr");
    }

    static boolean isJunkExt(String ext) {
        String e = ext == null ? "" : ext.toLowerCase(Locale.US);
        return e.equals("php") || e.equals("php3") || e.equals("php4") || e.equals("php5")
                || e.equals("phtml") || e.equals("html") || e.equals("htm") || e.equals("jsp")
                || e.equals("jspx") || e.equals("asp") || e.equals("aspx") || e.equals("cgi")
                || e.equals("do") || e.equals("action") || e.equals("ashx")
                || e.equals("download") || e.equals("bin") || e.equals("txt");
    }

    private static boolean isReservedStem(String stem) {
        if (stem == null) return false;
        String s = stem.trim().toUpperCase(Locale.US);
        if (s.equals("CON") || s.equals("PRN") || s.equals("AUX") || s.equals("NUL")) return true;
        if (s.matches("COM[1-9]") || s.matches("LPT[1-9]")) return true;
        return false;
    }

    private static String normalizeExt(String ext) {
        if (ext == null) return "";
        String e = ext.trim().toLowerCase(Locale.US);
        while (e.startsWith(".")) e = e.substring(1);
        if (!EXT.matcher(e).matches() || !e.matches(".*[a-z].*")) return "";
        return e;
    }

    private static String renameExt(String name) {
        String ext = extOf(name);
        if (ext.length() == 0) return "";
        String stem = name.substring(0, name.length() - ext.length() - 1);
        if (ext.equals("gz") || ext.equals("bz2") || ext.equals("xz")) {
            if (stem.toLowerCase(Locale.US).endsWith(".tar")) return ".tar." + ext;
        }
        return "." + ext;
    }

    private static boolean conflict(File dir, String name, File ownState, String stateSuffix) {
        File f = new File(dir, name);
        if (f.exists()) return true;
        String suffix = stateSuffix == null ? "" : stateSuffix;
        File state = new File(dir, name + suffix);
        if (state.exists() && (ownState == null || !state.equals(ownState))) return true;
        // 主状态可能刚好在改名窗口消失，只留下 .jfstate.bak；它同样属于旧任务，不能复用名字。
        File backup = new File(dir, name + suffix + ".bak");
        if (backup.exists()) {
            File ownBackup = ownState == null ? null
                    : new File(ownState.getAbsolutePath() + ".bak");
            if (ownBackup == null || !backup.equals(ownBackup)) return true;
        }
        // 有残留分片但没有主文件，也算占用，否则断点件会被新任务踩掉。
        File part = new File(dir, name + ".part");
        if (part.exists()) return true;
        File p0 = new File(dir, name + ".p0");
        if (p0.exists()) return true;
        return false;
    }

    private static String limitBytes(String name) {
        if (name == null) return "未命名文件";
        String ext = renameExt(name);
        String stem = ext.length() == 0 ? name : name.substring(0, name.length() - ext.length());
        int budget = MAX_BYTES - utf8(ext);
        if (budget < 32) budget = 32;
        if (utf8(stem) > budget) stem = truncateUtf8(stem, budget);
        if (stem.length() == 0) stem = "未命名文件";
        return stem + ext;
    }

    private static int utf8(String s) {
        try {
            return s.getBytes("UTF-8").length;
        } catch (Throwable e) {
            return s.length();
        }
    }

    private static String truncateUtf8(String s, int maxBytes) {
        if (maxBytes <= 0) return "";
        int bytes = 0;
        int end = 0;
        while (end < s.length()) {
            int cp = s.codePointAt(end);
            int n = cp <= 0x7F ? 1 : cp <= 0x7FF ? 2 : cp <= 0xFFFF ? 3 : 4;
            if (bytes + n > maxBytes) break;
            bytes += n;
            end += Character.charCount(cp);
        }
        return s.substring(0, end);
    }

    private static String basename(String s) {
        if (s == null) return "";
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return slash >= 0 ? s.substring(slash + 1) : s;
    }

    private static String unquote(String v) {
        if (v == null) return "";
        String s = v.trim();
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        s = s.replace("\\\"", "\"").replace("\\\\", "\\");
        return s.trim();
    }

    private static List<String> splitParams(String cd) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean quote = false;
        for (int i = 0; i < cd.length(); i++) {
            char c = cd.charAt(i);
            if (c == '"' && (i == 0 || cd.charAt(i - 1) != '\\')) quote = !quote;
            if (c == ';' && !quote) {
                out.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString().trim());
        return out;
    }

    private static String decodeExtValue(String raw) {
        String v = unquote(raw);
        String charset = "UTF-8";
        int q1 = v.indexOf('\'');
        if (q1 >= 0) {
            int q2 = v.indexOf('\'', q1 + 1);
            if (q2 > q1) {
                String cs = v.substring(0, q1).trim();
                if (cs.length() > 0) charset = cs;
                v = v.substring(q2 + 1);
            }
        }
        String out = percentDecode(v, false, charset);
        out = decodeRfc2047(repairMojibake(out));
        return out;
    }

    private static String decodeRfc2047(String s) {
        if (s == null || !s.startsWith("=?") || !s.endsWith("?=")) return s;
        try {
            int q1 = s.indexOf('?', 2);
            int q2 = s.indexOf('?', q1 + 1);
            if (q1 < 0 || q2 < 0) return s;
            String charset = s.substring(2, q1);
            String enc = s.substring(q1 + 1, q2).toUpperCase(Locale.US);
            String data = s.substring(q2 + 1, s.length() - 2);
            byte[] bytes;
            if ("B".equals(enc)) {
                bytes = Base64.decode(data, Base64.DEFAULT);
            } else if ("Q".equals(enc)) {
                data = data.replace('_', ' ');
                bytes = quotedPrintable(data);
            } else {
                return s;
            }
            return new String(bytes, charset);
        } catch (Throwable e) {
            return s;
        }
    }

    private static byte[] quotedPrintable(String s) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=' && i + 2 < s.length()) {
                try {
                    out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                } catch (Throwable e) {
                    out.write(c);
                }
            } else {
                out.write(c);
            }
        }
        return out.toByteArray();
    }

    /** ISO-8859-1 头里的 UTF-8 原文还原；只在能明确解出中文/非拉丁字符时采用。 */
    private static String repairMojibake(String s) {
        if (s == null || s.length() == 0) return s;
        boolean latinHigh = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x0080 && c <= 0x00FF) {
                latinHigh = true;
                break;
            }
        }
        if (!latinHigh) return s;
        try {
            byte[] b = s.getBytes("ISO-8859-1");
            String u = new String(b, "UTF-8");
            if (u.indexOf('\uFFFD') < 0 && containsNonLatin(u)) return u;
        } catch (Throwable ignored) {
        }
        return s;
    }

    private static boolean containsNonLatin(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x2E80 && c <= 0x9FFF) return true;
            if (c >= 0xAC00 && c <= 0xD7AF) return true;
            if (c >= 0x3040 && c <= 0x30FF) return true;
        }
        return false;
    }

    private static String decodeEntities(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&#x27;", "'")
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&#x2f;", "/").replace("&#x2F;", "/")
                .replace("&#47;", "/").replace("&nbsp;", " ");
    }

    private static String decodePath(String s) {
        return percentDecode(s, false);
    }

    private static String percentDecode(String s, boolean plusAsSpace) {
        return percentDecode(s, plusAsSpace, "UTF-8");
    }

    private static String percentDecode(String s, boolean plusAsSpace, String charset) {
        if (s == null) return "";
        String once = decodeOnce(s, plusAsSpace, charset);
        if (once.indexOf('%') >= 0 && s.toLowerCase(Locale.US).indexOf("%25") >= 0) {
            String twice = decodeOnce(once, plusAsSpace, charset);
            if (!twice.equals(once)) return twice;
        }
        return once;
    }

    private static String decodeOnce(String s, boolean plusAsSpace, String charset) {
        try {
            String v = plusAsSpace ? s.replace('+', ' ') : s.replace("+", "%2B");
            return URLDecoder.decode(v, charset);
        } catch (Throwable e) {
            try {
                return URLDecoder.decode(s, Charset.forName(charset).name());
            } catch (Throwable ignored) {
                return s;
            }
        }
    }

    private static String stripTrailing(String s) {
        if (s == null) return "";
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (c == '.' || c == ' ') end--;
            else break;
        }
        return s.substring(0, end);
    }
}
