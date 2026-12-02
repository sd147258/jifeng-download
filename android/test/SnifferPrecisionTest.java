import com.jifeng.download.Sniffer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/** 超级解码精准性回归：封面/预览/广告/推荐视频/图片 url_list 不能盖过主视频。 */
public class SnifferPrecisionTest {
    static int pass = 0, fail = 0;
    static int port = 18900;

    static void check(String name, boolean cond, String detail) {
        if (cond) {
            pass++;
            System.out.println("PASS " + name);
        } else {
            fail++;
            System.out.println("FAIL " + name + " :: " + detail);
        }
    }

    static String pageUrl(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    static void page(HttpServer s, String path, String body) {
        s.createContext(path, new HttpHandler() {
            public void handle(HttpExchange x) throws java.io.IOException {
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                x.sendResponseHeaders(200, b.length);
                OutputStream o = x.getResponseBody();
                o.write(b);
                o.close();
            }
        });
    }

    static boolean hasUrl(Sniffer.Result r, String suffix) {
        for (Sniffer.Hit h : r.hits) if (h.url.contains(suffix)) return true;
        return false;
    }

    static String dump(Sniffer.Result r) {
        StringBuilder sb = new StringBuilder();
        for (Sniffer.Hit h : r.hits) sb.append(h.kind).append(" ").append(h.url).append(" rank=").append(h.rank).append("\n");
        sb.append("m3u8=").append(r.m3u8Url).append(" rank=").append(r.m3u8Rank).append(" fail=").append(r.failReason);
        return sb.toString();
    }

    public static void main(String[] a) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress(port), 0);

        // 主视频 + 封面 + 预览片 + 广告片 + 推荐视频 + 图片 url_list + 带签名 query
        page(s, "/precision", """
                <html><head>
                <meta property="og:video" content="https://cdn.example.com/main.mp4?token=a&amp;b=1">
                <link rel="preload" as="video" href="https://cdn.example.com/preload.mp4">
                </head><body>
                <video poster="https://cdn.example.com/poster.jpg" src="/preview.mp4"></video>
                <img src="https://cdn.example.com/cover.jpg">
                <script>
                var data = {
                  "play_addr":{"url_list":["https://cdn.example.com/main.mp4?token=a&b=1",
                                            "https://cdn.example.com/thumb.jpg"]},
                  "backupUrl":["https://cdn.example.com/backup.mp4", "https://cdn.example.com/avatar.png"],
                  "photoUrl":"https://cdn.example.com/photo.jpg",
                  "url_list":["https://cdn.example.com/list_video.mp4",
                              "https://cdn.example.com/list_image.jpg"]
                };
                var ad = "https://ads.example.com/ad.mp4";
                </script>
                </body></html>
                """);

        // 只有图片、头像、封面：不应产生任何可下载视频候选
        page(s, "/onlyimages", """
                <html><head><meta property="og:image" content="https://cdn.example.com/cover.jpg"></head>
                <body><img src="/avatar.png"><script>
                var x={"url_list":["https://cdn.example.com/a.jpg","https://cdn.example.com/b.webp"],
                "photoUrl":"https://cdn.example.com/c.jpg"};
                </script></body></html>
                """);

        // B站 backupUrl 数组
        page(s, "/bili", """
                <html><body><script>
                var p={"baseUrl":"https://cdn.example.com/base.m4s?token=1",
                "backupUrl":["https://cdn.example.com/backup.m4s?token=2","https://cdn.example.com/cover.jpg"]};
                </script></body></html>
                """);

        // 多条 m3u8：广告 m3u8、低清预览 m3u8、主播放列表
        page(s, "/m3u8multi", """
                <html><body><script>
                var ad="https://ads.example.com/preroll.m3u8";
                var preview="https://cdn.example.com/preview_360.m3u8";
                var main="https://cdn.example.com/master/index.m3u8?token=xyz&amp;exp=1";
                </script></body></html>
                """);

        // 有 MP4 主视频，也有广告 m3u8：MP4 应胜出
        page(s, "/m3u8plus", """
                <html><head><meta property="og:video" content="https://cdn.example.com/main.mp4"></head>
                <body><script>var ad="https://ads.example.com/ad.m3u8";</script></body></html>
                """);

        // JSON-LD VideoObject（相对路径也要能还原）
        page(s, "/jsonld", """
                <html><head><script type="application/ld+json">
                {"@type":"VideoObject","name":"x","contentUrl":"/ld.mp4?token=ld"}
                </script></head><body></body></html>
                """);

        // HTML 实体 + 协议相对地址
        page(s, "/entity", """
                <html><head><meta property="og:video" content="//cdn.example.com/entity.mp4?x=1&amp;y=2"></head>
                <body></body></html>
                """);

        // 长页面：播放地址在 400KB 之后
        StringBuilder longBody = new StringBuilder("<html><body>");
        for (int i = 0; i < 10000; i++) longBody.append("<!-- padding padding padding padding padding -->");
        longBody.append("<video src=\"https://cdn.example.com/deep.mp4?token=deep\"></video></body></html>");
        page(s, "/long", longBody.toString());

        // 只有低可信 m3u8（预览/广告）：不应自动下载
        page(s, "/m3u8weak", """
                <html><body><script>
                var a="https://ads.example.com/preroll.m3u8";
                var b="https://cdn.example.com/preview_360.m3u8";
                </script></body></html>
                """);

        // 只有广告片和预览片：宁可不返回，也不把广告当目标视频
        page(s, "/adonly", """
                <html><body><script>
                var a="https://ads.example.com/ad.mp4";
                var b="https://cdn.example.com/preview_sample.mp4";
                </script></body></html>
                """);

        s.start();

        Sniffer.Result r = Sniffer.resolve(pageUrl("/precision"));
        Sniffer.Hit best = Sniffer.bestOverall(r);
        check("带签名 query 的 og:video 完整保留",
                best != null && best.url.equals("https://cdn.example.com/main.mp4?token=a&b=1"), dump(r));
        check("backupUrl 数组里的视频进入候选", hasUrl(r, "backup.mp4"), dump(r));
        check("url_list 里的视频进入候选", hasUrl(r, "list_video.mp4"), dump(r));
        check("图片/封面不进入候选",
                !hasUrl(r, ".jpg") && !hasUrl(r, ".png") && !hasUrl(r, ".webp"), dump(r));
        check("广告片没有被选为主视频", best != null && !best.url.contains("ads.example.com"), dump(r));

        Sniffer.Result only = Sniffer.resolve(pageUrl("/onlyimages"));
        check("纯图片页面不产生视频候选",
                only.hits.isEmpty() && Sniffer.bestOverall(only) == null, dump(only));

        Sniffer.Result bili = Sniffer.resolve(pageUrl("/bili"));
        check("B站 backupUrl 数组被解析", hasUrl(bili, "backup.m4s") && hasUrl(bili, "base.m4s"), dump(bili));
        check("B站图片 backup 被过滤", !hasUrl(bili, "cover.jpg"), dump(bili));

        Sniffer.Result m3 = Sniffer.resolve(pageUrl("/m3u8multi"));
        check("多条 m3u8 选主播放列表",
                m3.m3u8Url.contains("master/index.m3u8") && m3.m3u8Url.contains("token=xyz"),
                dump(m3));
        Sniffer.Hit m3best = Sniffer.bestOverall(m3);
        check("m3u8 单独命中时可作为最终地址",
                m3best != null && m3best.kind.equals("M3U8") && m3best.url.equals(m3.m3u8Url), dump(m3));

        Sniffer.Result plus = Sniffer.resolve(pageUrl("/m3u8plus"));
        Sniffer.Hit plusBest = Sniffer.bestOverall(plus);
        check("主 MP4 优先于广告 m3u8",
                plusBest != null && plusBest.url.equals("https://cdn.example.com/main.mp4"), dump(plus));

        Sniffer.Result ld = Sniffer.resolve(pageUrl("/jsonld"));
        Sniffer.Hit ldBest = Sniffer.bestOverall(ld);
        check("JSON-LD contentUrl 被解析",
                ldBest != null && ldBest.url.startsWith("http://127.0.0.1:" + port + "/ld.mp4?token=ld"), dump(ld));

        Sniffer.Result ent = Sniffer.resolve(pageUrl("/entity"));
        Sniffer.Hit entBest = Sniffer.bestOverall(ent);
        check("HTML 实体与协议相对地址被还原",
                entBest != null && entBest.url.equals("https://cdn.example.com/entity.mp4?x=1&y=2"), dump(ent));

        Sniffer.Result deep = Sniffer.resolve(pageUrl("/long"));
        check("长页面 400KB 之后的播放地址仍能解析",
                deep.bodyLen > 400 * 1024 && hasUrl(deep, "deep.mp4?token=deep"), dump(deep));

        Sniffer.Result weak = Sniffer.resolve(pageUrl("/m3u8weak"));
        check("只有广告/预览 m3u8 时不自动下载",
                Sniffer.bestOverall(weak) == null && Sniffer.REASON_M3U8_WEAK.equals(weak.failReason), dump(weak));

        Sniffer.Result ad = Sniffer.resolve(pageUrl("/adonly"));
        check("只有广告/预览时不返回低可信候选",
                Sniffer.bestOverall(ad) == null, dump(ad));

        s.stop(0);
        System.out.println("SnifferPrecisionTest PASS=" + pass + " FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }
}
