package com.jifeng.download;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URL;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内置网页嗅探器：用 WebView 真正执行页面 JS，监听网络请求和 DOM 里的媒体地址。
 * 解决“静态 HTML 抓不到抖音/B站等 JS 页面直链”的问题；抓到后把页面 URL 作为 Referer，
 * 连同 WebView 的 Cookie / UA 一起交给下载引擎。
 */
public class WebSniffActivity extends Activity {

    public static final String EXTRA_START_URL = "start_url";
    public static final String EXTRA_URLS = "sniff_urls";
    public static final String EXTRA_REFERERS = "sniff_referers";
    public static final String EXTRA_COOKIES = "sniff_cookies";
    public static final String EXTRA_UAS = "sniff_uas";
    public static final String EXTRA_NAMES = "sniff_names";

    private static final int MAX_HITS = 100;
    private static final java.util.HashSet<String> MEDIA_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("mp4", "m4v", "mov", "flv", "wmv", "webm", "mkv", "avi",
                    "3gp", "m3u8", "m3u", "mp3", "m4a", "aac", "flac", "wav", "ogg", "opus"));
    private static final java.util.HashSet<String> FILE_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("pdf", "zip", "rar", "7z", "tar", "gz", "apk", "exe", "msi",
                    "iso", "dmg", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
                    "txt", "csv", "bin"));

    private WebView web;
    private EditText webUrl;
    private ProgressBar progress;
    private TextView webEmpty;
    private TextView status;
    private TextView btnHits;
    private TextView btnStatic;
    private TextView btnRepair;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<String, Hit> hits = new LinkedHashMap<>();
    private final Set<String> probing = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private volatile int pageSeq;
    private volatile String pageUrl = "";
    private volatile String pageTitle = "";
    private volatile String pageCookie = "";
    private String userAgent = "";

    public static class Hit {
        public String url;
        public String kind;
        public String referer;
        public String cookie;
        public String ua;
        public String note;

        Hit(String url, String kind, String referer, String cookie, String ua, String note) {
            this.url = url;
            this.kind = kind;
            this.referer = referer == null ? "" : referer;
            this.cookie = cookie == null ? "" : cookie;
            this.ua = ua == null ? "" : ua;
            this.note = note == null ? "" : note;
        }

        String label() {
            String host = "";
            String path = "";
            String query = "";
            try {
                URL x = new URL(url);
                host = x.getHost();
                path = x.getPath();
                query = x.getQuery();
            } catch (Exception ignored) {
            }
            int slash = path == null ? -1 : path.lastIndexOf('/');
            String name = slash >= 0 ? path.substring(slash + 1) : path;
            if (name == null) name = "";
            if (query != null && query.length() > 0) {
                String q = query;
                try {
                    q = URLDecoder.decode(query, "UTF-8");
                } catch (Exception ignored) {
                }
                if (q.endsWith("\"") || q.endsWith("'")) q = q.substring(0, q.length() - 1);
                name += "?" + (q.length() > 26 ? q.substring(0, 26) + "…" : q);
            }
            return kind + " · " + (name.length() == 0 ? (host.length() == 0 ? "网页媒体" : host) : name)
                    + (note.length() == 0 ? "" : " · " + note);
        }
    }

    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_websniff);
        web = (WebView) findViewById(R.id.webView);
        webUrl = (EditText) findViewById(R.id.webUrl);
        progress = (ProgressBar) findViewById(R.id.webProgress);
        webEmpty = (TextView) findViewById(R.id.webEmpty);
        status = (TextView) findViewById(R.id.sniffStatus);
        btnHits = (TextView) findViewById(R.id.btnHits);
        btnStatic = (TextView) findViewById(R.id.btnStatic);
        btnRepair = (TextView) findViewById(R.id.btnRepair);

        findViewById(R.id.btnBack).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (web.canGoBack()) web.goBack();
                else finish();
            }
        });
        findViewById(R.id.btnReload).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (web.getUrl() != null) web.reload();
            }
        });
        Button btnGo = (Button) findViewById(R.id.btnGo);
        btnGo.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                loadFromInput();
            }
        });
        webUrl.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                    loadFromInput();
                    return true;
                }
                return false;
            }
        });
        btnStatic.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                grabStaticPage();
            }
        });
        btnRepair.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                openRepair();
            }
        });
        btnHits.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showHits();
            }
        });

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        try {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        } catch (Throwable ignored) {
        }
        userAgent = s.getUserAgentString();
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= 21) cm.setAcceptThirdPartyCookies(web, true);
        } catch (Throwable ignored) {
        }
        web.addJavascriptInterface(new Bridge(), "JfSniff");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());

        String start = getIntent() == null ? "" : getIntent().getStringExtra(EXTRA_START_URL);
        if (start == null) start = "";
        start = normalize(start);
        webUrl.setText(start);
        if (start.length() > 0) {
            load(start);
        } else {
            status.setText("输入网页地址后打开；页面里的视频、音频、m3u8 和文件会自动出现在下方");
            updateHitsButton();
        }
    }

    private void loadFromInput() {
        String u = normalize(webUrl.getText().toString());
        if (u.length() == 0) {
            toast("先输入网页地址");
            return;
        }
        load(u);
    }

    private void load(String u) {
        if (!(u.startsWith("http://") || u.startsWith("https://"))) {
            toast("浏览器只支持 http/https 网页地址");
            return;
        }
        webEmpty.setVisibility(View.GONE);
        webUrl.setText(u);
        webUrl.setSelection(u.length());
        status.setText("正在加载页面，监听视频 / 音频 / m3u8 / 文件…");
        web.loadUrl(u);
    }

    private static String normalize(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        if (u.length() == 0) return "";
        if (u.startsWith("//")) return "https:" + u;
        if (u.startsWith("http://") || u.startsWith("https://")) return u;
        // 从分享文案里取第一个链接；不是链接的内容不硬拼成 URL。
        String ex = Sniffer.extractUrl(u);
        if (ex.length() > 0) return normalize(ex);
        return "https://" + u;
    }

    private class Client extends WebViewClient {
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            pageUrl = url == null ? "" : url;
            pageTitle = "";
            pageCookie = cookieFor(pageUrl);
            pageSeq++;
            probing.clear();
            synchronized (hits) {
                hits.clear();
            }
            updateHitsButton();
            progress.setVisibility(View.VISIBLE);
            progress.setProgress(0);
            webEmpty.setVisibility(View.GONE);
            status.setText("正在加载页面，监听视频 / 音频 / m3u8 / 文件…");
        }

        public void onPageFinished(WebView view, String url) {
            pageUrl = url == null ? "" : url;
            pageCookie = cookieFor(pageUrl);
            progress.setVisibility(View.GONE);
            inject();
            int n;
            synchronized (hits) {
                n = hits.size();
            }
            status.setText(n == 0
                    ? "页面已打开；播放视频后会自动捕获，或点「抓本页静态链接」"
                    : "已捕获 " + n + " 个地址，点右下角加入下载");
            updateHitsButton();
        }

        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (url == null) return false;
            if (url.startsWith("intent://")) {
                // 不启动网页给出的任意 Intent，避免被恶意页面拉去安装/打开其他组件。
                toast("网页里的 Intent 跳转已被拦截；请复制真实 http 链接");
                return true;
            }
            if (!(url.startsWith("http://") || url.startsWith("https://"))) return true;
            String kind = kindOf(url);
            if (kind != null && !kind.equals("文件")) {
                // 直接点到的媒体链接先抓起来，不让 WebView 自己打开成空白页。
                addHit(url, kind, pageUrl, cookieFor(url), userAgent, "点击链接");
                toast("已捕获媒体地址，点右下角加入下载");
                return true;
            }
            return false;
        }

        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            try {
                if (request == null) return null;
                String u = request.getUrl() == null ? "" : request.getUrl().toString();
                if (u.length() == 0) return null;
                Map<String, String> h = request.getRequestHeaders();
                String ref = header(h, "Referer");
                if (ref.length() == 0) ref = pageUrl;
                String ck = header(h, "Cookie");
                if (ck.length() == 0) ck = cookieFor(u);
                String ua = header(h, "User-Agent");
                if (ua.length() == 0) ua = userAgent;
                String kind = kindOf(u);
                if (kind != null) {
                    String note = request.isForMainFrame() ? "页面" : "网络请求";
                    addHit(u, kind, ref, ck, ua, note);
                } else if (LinkRepair.looksDynamicMedia(u)) {
                    probeDynamic(u, ref, ck, ua,
                            request.isForMainFrame() ? "页面" : "动态媒体");
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
            progress.setVisibility(View.GONE);
            status.setText("页面加载失败：" + (description == null ? ("错误 " + errorCode) : description)
                    + "。仍可点「抓本页静态链接」试试");
        }
    }

    private class Chrome extends WebChromeClient {
        public void onProgressChanged(WebView view, int newProgress) {
            progress.setProgress(newProgress);
            if (newProgress >= 100) progress.setVisibility(View.GONE);
        }

        @Override
        public void onReceivedTitle(WebView view, String title) {
            String t = FileNameUtil.cleanTitle(title, pageUrl);
            if (t.length() > 0) pageTitle = t;
        }
    }

    /** JS 注入：拦截 fetch/XHR 的 JSON/文本，扫描 DOM 里的 video/audio/source，尽量覆盖 JS 动态页面。 */
    private void inject() {
        String js = "(function(){"
                + "if(window.__jfSniffInstalled)return;window.__jfSniffInstalled=true;"
                + "var re=/https?:\\/\\/[^\\s<>]+/g;"
                + "var ext=/\\.(mp4|m4v|mov|flv|wmv|webm|mkv|avi|3gp|m3u8|m3u|mp3|m4a|aac|flac|wav|ogg|opus|pdf|zip|rar|7z|tar|gz|apk|exe|msi|iso|dmg|epub|doc|docx|xls|xlsx|ppt|pptx|txt|csv|bin)([?#]|$)/i;"
                + "function push(u){try{if(!u)return;u=String(u);if(u.indexOf('blob:')===0||u.indexOf('data:')===0)return;"
                + "u=new URL(u,location.href).href;if(!/^https?:/i.test(u))return;if(!ext.test(u))return;JfSniff.push(u);}catch(e){}}"
                + "function scan(t){if(!t||t.length>3000000)return;try{t=t.split('\\\\/').join('/');}catch(e){}"
                + "var m=t.match(re);if(!m)return;for(var i=0;i<m.length;i++){var u=m[i];if(ext.test(u))push(u);}}"
                + "function dom(){try{var a=document.querySelectorAll('video,audio,source');for(var i=0;i<a.length;i++){var e=a[i];"
                + "push(e.currentSrc||e.src||e.getAttribute('src')||e.getAttribute('data-src'));}}catch(e){}}"
                + "if(window.fetch){var f=window.fetch;window.fetch=function(){var p=f.apply(this,arguments);try{p.then(function(r){"
                + "try{var ct=(r.headers&&r.headers.get('content-type'))||'';if(ct.indexOf('json')>=0||ct.indexOf('text')>=0){"
                + "r.clone().text().then(scan).catch(function(){});}}catch(e){}}).catch(function(){});}catch(e){}return p;};}"
                + "try{var os=XMLHttpRequest.prototype.send;XMLHttpRequest.prototype.send=function(){var x=this;try{x.addEventListener('load',function(){"
                + "try{var ct=x.getResponseHeader('content-type')||'';if(ct.indexOf('json')>=0||ct.indexOf('text')>=0)scan(x.responseText);}catch(e){}});}catch(e){}"
                + "return os.apply(this,arguments);};}catch(e){}"
                + "document.addEventListener('DOMContentLoaded',dom);window.addEventListener('load',dom);setInterval(dom,1200);dom();"
                + "})();";
        web.evaluateJavascript(js, null);
    }

    /** 静态 HTML 兜底：不跑 JS 也能把页面里的直链、m3u8、附件抓出来。 */
    private void grabStaticPage() {
        String u = pageUrl;
        if (u == null || u.length() == 0) u = normalize(webUrl.getText().toString());
        if (u.length() == 0) {
            toast("先打开一个网页");
            return;
        }
        final String page = u;
        status.setText("正在抓取本页静态链接…");
        btnStatic.setEnabled(false);
        new Thread(new Runnable() {
            public void run() {
                final Sniffer.PageResult pr = Sniffer.grabPage(page, 80);
                ui.post(new Runnable() {
                    public void run() {
                        btnStatic.setEnabled(true);
                        if (pr == null) {
                            status.setText("抓页没有返回结果");
                            return;
                        }
                        int n = 0;
                        if (pr.links != null) {
                            for (String link : pr.links) {
                                String kind = kindOf(link);
                                if (kind == null) continue;
                                if (addHit(link, kind, pr.pageUrl == null ? page : pr.pageUrl,
                                        pr.cookie == null ? cookieFor(page) : pr.cookie,
                                        userAgent, "静态抓取")) n++;
                            }
                        }
                        if (pr.error != null && pr.error.length() > 0 && n == 0) {
                            status.setText("抓页失败：" + pr.error);
                            toast(pr.error);
                        } else {
                            status.setText(n == 0
                                    ? "本页静态 HTML 里没有直链；试试播放视频让网络嗅探捕获"
                                    : "静态抓取新增 " + n + " 个地址");
                            updateHitsButton();
                        }
                    }
                });
            }
        }, "JfWebStatic").start();
    }

    private class Bridge {
        @JavascriptInterface
        public void push(String url) {
            if (url == null) return;
            final String u = url;
            ui.post(new Runnable() {
                public void run() {
                    String kind = kindOf(u);
                    if (kind != null) {
                        addHit(u, kind, pageUrl, cookieFor(u), userAgent, "JS 嗅探");
                    }
                }
            });
        }
    }

    private boolean addHit(String url, String kind, String referer, String cookie, String ua, String note) {
        String u = cleanUrl(url);
        if (u.length() == 0 || kind == null) return false;
        String key = stripFragment(u);
        synchronized (hits) {
            if (hits.containsKey(key)) {
                Hit old = hits.get(key);
                if (old != null) {
                    if ((old.referer == null || old.referer.length() == 0)
                            && referer != null && referer.length() > 0) old.referer = referer;
                    if ((old.cookie == null || old.cookie.length() == 0)
                            && cookie != null && cookie.length() > 0) old.cookie = cookie;
                    if ((old.ua == null || old.ua.length() == 0)
                            && ua != null && ua.length() > 0) old.ua = ua;
                }
                return false;
            }
            if (hits.size() >= MAX_HITS) {
                return false;
            }
            hits.put(key, new Hit(u, kind, referer, cookie, ua, note));
        }
        refreshHitUi();
        return true;
    }

    /** shouldInterceptRequest 可能在非 UI 线程回调，状态栏更新统一回主线程。 */
    private void refreshHitUi() {
        Runnable r = new Runnable() {
            public void run() {
                updateHitsButton();
                int n;
                synchronized (hits) {
                    n = hits.size();
                }
                if (n > 0) status.setText("已捕获 " + n + " 个地址，点右下角加入下载");
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else ui.post(r);
    }

    private void updateHitsButton() {
        int n;
        synchronized (hits) {
            n = hits.size();
        }
        btnHits.setText("查看 " + n + " 个");
        btnHits.setEnabled(n > 0);
        btnHits.setAlpha(n > 0 ? 1f : 0.45f);
    }

    /** 网络请求里没有扩展名、但很像媒体的地址：后台用 Content-Type 验证后再收。 */
    private void probeDynamic(final String url, final String referer, final String cookie,
                              final String ua, final String note) {
        final int seq = pageSeq;
        final String key = stripFragment(url);
        synchronized (hits) {
            if (hits.containsKey(key)) return;
        }
        if (probing.size() >= 24 || !probing.add(key)) return;
        new Thread(new Runnable() {
            public void run() {
                final LinkRepair.Probe p = LinkRepair.probe(url, referer, cookie, ua);
                ui.post(new Runnable() {
                    public void run() {
                        probing.remove(key);
                        if (seq != pageSeq) return;
                        if (p.ok && p.isMedia) {
                            String kind = LinkRepair.kindFor(p.finalUrl, p.contentType);
                            if (kind.length() == 0) kind = p.kind;
                            if (kind.length() == 0) kind = "视频";
                            addHit(p.finalUrl, kind, referer, cookie, ua, note + " · 已验证");
                        }
                    }
                });
            }
        }, "JfLinkProbe").start();
    }

    private void openRepair() {
        int n;
        synchronized (hits) {
            n = hits.size();
        }
        if (n == 0) {
            showRepairDialog();
            return;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("修复链接")
                .setMessage("已捕获 " + n + " 个地址。要检查并修复列表中的链接，还是粘贴一条新链接？")
                .setPositiveButton("修复全部", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        repairAllHits();
                    }
                })
                .setNeutralButton("粘贴新链接", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        showRepairDialog();
                    }
                })
                .setNegativeButton("取消", null);
        b.show();
    }

    private void showRepairDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(14);
        box.setPadding(p, dp(4), p, dp(2));

        final EditText bad = new EditText(this);
        bad.setHint("粘贴坏链接 / 网页视频链接");
        bad.setTextSize(13);
        bad.setTextColor(getResources().getColor(R.color.text));
        bad.setHintTextColor(getResources().getColor(R.color.dim2));
        bad.setSingleLine(false);
        bad.setMaxLines(4);
        bad.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_URI);
        String clip = clipboardText();
        if (clip.length() > 0 && (clip.startsWith("http://") || clip.startsWith("https://"))) {
            bad.setText(clip);
            bad.setSelection(clip.length());
        }
        box.addView(bad, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        final EditText page = new EditText(this);
        page.setHint("原网页地址（可选，失效链接会回这里重抓）");
        page.setTextSize(12);
        page.setTextColor(getResources().getColor(R.color.text));
        page.setHintTextColor(getResources().getColor(R.color.dim2));
        page.setSingleLine(true);
        page.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        String pg = pageUrl == null ? "" : pageUrl;
        page.setText(pg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        box.addView(page, lp);

        new AlertDialog.Builder(this)
                .setTitle("修复网页视频链接")
                .setView(box)
                .setPositiveButton("开始修复", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        String b = bad.getText() == null ? "" : bad.getText().toString().trim();
                        String p = page.getText() == null ? "" : page.getText().toString().trim();
                        if (b.length() == 0) {
                            toast("先粘贴要修复的链接");
                            return;
                        }
                        startManualRepair(b, p);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void startManualRepair(final String bad, final String pageHint) {
        status.setText("正在修复链接，探测状态并尝试回原页替换…");
        btnRepair.setEnabled(false);
        final String pg = pageHint == null ? "" : pageHint.trim();
        final String ck = pg.length() > 0 ? cookieFor(pg) : pageCookie;
        new Thread(new Runnable() {
            public void run() {
                final LinkRepair.Result r = LinkRepair.repair(bad, pg, ck, userAgent);
                ui.post(new Runnable() {
                    public void run() {
                        btnRepair.setEnabled(true);
                        showRepairResult(r, pg, ck);
                    }
                });
            }
        }, "JfManualRepair").start();
    }

    private void showRepairResult(final LinkRepair.Result r, final String pageHint, final String cookie) {
        StringBuilder sb = new StringBuilder();
        sb.append("原始：").append(shortUrl(r.original)).append("\n\n");
        if (r.fixed != null && r.fixed.length() > 0) {
            sb.append("修复后：").append(shortUrl(r.fixed)).append("\n\n");
        }
        if (r.probe != null) {
            sb.append("状态：").append(probeText(r.probe)).append("\n");
            if (r.probe.length > 0) sb.append("大小：").append(sizeText(r.probe.length)).append("\n");
        }
        sb.append("\n").append(r.note == null ? "" : r.note);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(r.ok ? "链接已修复" : "链接修复失败")
                .setMessage(sb.toString())
                .setNegativeButton("关闭", null);
        if (r.ok) {
            b.setPositiveButton("加入下载", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int which) {
                    String kind = LinkRepair.kindFor(r.fixed,
                            r.probe == null ? "" : r.probe.contentType);
                    if (kind.length() == 0 && r.probe != null) kind = r.probe.kind;
                    if (kind.length() == 0) kind = "文件";
                    Hit h = new Hit(r.fixed, kind,
                            pageHint == null || pageHint.length() == 0 ? pageUrl : pageHint,
                            cookie, userAgent, "链接修复");
                    returnHits(Collections.singletonList(h));
                }
            });
            b.setNeutralButton("复制链接", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int which) {
                    copyText(r.fixed);
                    toast("修复后的链接已复制");
                }
            });
        } else {
            b.setPositiveButton("重新粘贴", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int which) {
                    showRepairDialog();
                }
            });
        }
        b.show();
        status.setText(r.note == null ? "链接修复完成" : r.note);
    }

    private void repairAllHits() {
        final List<Hit> list = new ArrayList<>();
        synchronized (hits) {
            list.addAll(hits.values());
        }
        if (list.isEmpty()) {
            showRepairDialog();
            return;
        }
        final String page = pageUrl == null ? "" : pageUrl;
        final String ck = pageCookie;
        status.setText("正在检查 " + list.size() + " 个链接…");
        btnRepair.setEnabled(false);
        new Thread(new Runnable() {
            public void run() {
                int ok = 0;
                List<Hit> bad = new ArrayList<>();
                for (Hit h : list) {
                    LinkRepair.Probe p = LinkRepair.probe(h.url, h.referer, h.cookie, h.ua);
                    if (p.ok) {
                        h.url = p.finalUrl;
                        if (p.isMedia) {
                            String k = LinkRepair.kindFor(p.finalUrl, p.contentType);
                            if (k.length() > 0) h.kind = k;
                        }
                        h.note = withNote(h.note, "已校验");
                        ok++;
                    } else {
                        bad.add(h);
                    }
                }
                int replaced = 0;
                int failed = 0;
                if (!bad.isEmpty() && page.length() > 0) {
                    List<LinkRepair.ScanItem> cands = LinkRepair.scanPage(page, ck, userAgent);
                    List<LinkRepair.ScanItem> ranked;
                    for (Hit h : bad) {
                        boolean fixedOne = false;
                        ranked = LinkRepair.rankCandidates(h.url, cands);
                        for (LinkRepair.ScanItem it : ranked) {
                            if (it.url.equalsIgnoreCase(h.url)) continue;
                            if (!LinkRepair.isCompatible(h.url, it.url)) continue;
                            LinkRepair.Probe pp = LinkRepair.probe(it.url, page, it.cookie, it.ua);
                            if (pp.ok && pp.isMedia) {
                                h.url = pp.finalUrl;
                                h.kind = LinkRepair.kindFor(pp.finalUrl, pp.contentType);
                                h.referer = page;
                                h.cookie = it.cookie;
                                h.ua = it.ua;
                                h.note = withNote(h.note, "已替换");
                                replaced++;
                                fixedOne = true;
                                break;
                            }
                        }
                        if (!fixedOne) {
                            h.note = withNote(h.note, "修复失败");
                            failed++;
                        }
                    }
                } else {
                    failed = bad.size();
                    for (Hit h : bad) h.note = withNote(h.note, "修复失败");
                }
                rebuildHits(list);
                final int fOk = ok, fRep = replaced, fFail = failed, fTotal = list.size();
                ui.post(new Runnable() {
                    public void run() {
                        btnRepair.setEnabled(true);
                        updateHitsButton();
                        status.setText("链接检查完成：可用 " + fOk + "，替换 " + fRep + "，失败 " + fFail);
                        AlertDialog.Builder b = new AlertDialog.Builder(WebSniffActivity.this)
                                .setTitle("链接修复完成")
                                .setMessage("共 " + fTotal + " 个地址。\n可用 " + fOk + " 个，"
                                        + "从原页替换 " + fRep + " 个，未能修复 " + fFail + " 个。\n\n"
                                        + (fFail > 0 ? "若是 JS 播放页，请在本页重新播放视频，再点「修复链接」。" : ""))
                                .setPositiveButton("查看列表", new DialogInterface.OnClickListener() {
                                    public void onClick(DialogInterface d, int which) {
                                        showHits();
                                    }
                                })
                                .setNegativeButton("关闭", null);
                        b.show();
                    }
                });
            }
        }, "JfRepairAll").start();
    }

    private void rebuildHits(List<Hit> list) {
        synchronized (hits) {
            hits.clear();
            for (Hit h : list) {
                if (h.url == null || h.url.length() == 0) continue;
                hits.put(stripFragment(h.url), h);
            }
        }
    }

    private static String withNote(String old, String add) {
        if (old == null || old.length() == 0) return add;
        return old + " · " + add;
    }

    private static String probeText(LinkRepair.Probe p) {
        String s = p.status > 0 ? "HTTP " + p.status : "无响应";
        if (p.contentType != null && p.contentType.length() > 0) s += " · " + p.contentType;
        if (!p.isMedia && p.ok) s += " · 不是音视频";
        return s;
    }

    private static String sizeText(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", n / 1024.0);
        if (n < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", n / 1048576.0);
        return String.format(Locale.ROOT, "%.2f GB", n / 1073741824.0);
    }

    private static String shortUrl(String u) {
        if (u == null) return "";
        return u.length() > 96 ? u.substring(0, 96) + "…" : u;
    }

    private String clipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return "";
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return "";
            CharSequence t = clip.getItemAt(0).coerceToText(this);
            return t == null ? "" : t.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void copyText(String s) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("链接", s));
        } catch (Throwable ignored) {
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void showHits() {
        final List<Hit> list = new ArrayList<>();
        synchronized (hits) {
            list.addAll(hits.values());
        }
        if (list.isEmpty()) {
            toast("还没有捕获到媒体地址；先播放页面里的视频，或点「抓本页静态链接」");
            return;
        }
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) labels[i] = list.get(i).label();
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("已捕获 " + list.size() + " 个地址")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        returnHits(java.util.Collections.singletonList(list.get(which)));
                    }
                })
                .setNegativeButton("关闭", null);
        if (list.size() > 1) {
            b.setNeutralButton("全部加入", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int which) {
                    returnHits(list);
                }
            });
        }
        b.show();
    }

    private void returnHits(List<Hit> list) {
        ArrayList<String> urls = new ArrayList<>();
        ArrayList<String> refs = new ArrayList<>();
        ArrayList<String> cookies = new ArrayList<>();
        ArrayList<String> uas = new ArrayList<>();
        ArrayList<String> names = new ArrayList<>();
        for (Hit h : list) {
            urls.add(h.url);
            refs.add(h.referer);
            cookies.add(h.cookie);
            uas.add(h.ua);
            names.add(pageTitle);
        }
        Intent data = new Intent();
        data.putStringArrayListExtra(EXTRA_URLS, urls);
        data.putStringArrayListExtra(EXTRA_REFERERS, refs);
        data.putStringArrayListExtra(EXTRA_COOKIES, cookies);
        data.putStringArrayListExtra(EXTRA_UAS, uas);
        data.putStringArrayListExtra(EXTRA_NAMES, names);
        setResult(RESULT_OK, data);
        finish();
    }

    private String cookieFor(String url) {
        try {
            String c = CookieManager.getInstance().getCookie(url);
            return c == null ? "" : c;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String header(Map<String, String> h, String name) {
        if (h == null || h.isEmpty()) return "";
        for (Map.Entry<String, String> e : h.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                return e.getValue() == null ? "" : e.getValue();
            }
        }
        return "";
    }

    private String cleanUrl(String url) {
        if (url == null) return "";
        String u = url.trim();
        while (u.length() > 0) {
            char c = u.charAt(u.length() - 1);
            if (c == '"' || c == '\'' || c == ',' || c == '.' || c == ')' || c == ']'
                    || c == '}' || c == ';') {
                u = u.substring(0, u.length() - 1);
            } else {
                break;
            }
        }
        if (u.startsWith("//")) u = "https:" + u;
        if (!(u.startsWith("http://") || u.startsWith("https://"))) {
            try {
                u = new URL(new URL(pageUrlForBase()), u).toString();
            } catch (Exception ignored) {
            }
        }
        try {
            URL x = new URL(u);
            String p = x.getPath();
            if (p != null && p.length() > 0) {
                // URLDecoder 只用于把路径里的 %E4... 转成可读扩展名判断；
                // 原 URL 不动，避免把 %2F 之类参数改坏。
                URLDecoder.decode(p, "UTF-8");
            }
        } catch (Exception ignored) {
        }
        return u;
    }

    private String pageUrlForBase() {
        return pageUrl != null && pageUrl.length() > 0 ? pageUrl : "https://example.com/";
    }

    private static String stripFragment(String u) {
        int i = u.indexOf('#');
        return i >= 0 ? u.substring(0, i) : u;
    }

    /** 只把媒体 / 文档 / 安装包当候选，过滤图片、CSS、JS、接口等噪声。 */
    private static String kindOf(String url) {
        if (url == null) return null;
        String u = url.trim().toLowerCase(Locale.ROOT);
        if (u.startsWith("blob:") || u.startsWith("data:") || u.startsWith("javascript:")
                || u.startsWith("about:")) return null;
        String path;
        try {
            path = new URL(url).getPath();
        } catch (Exception e) {
            int q = url.indexOf('?');
            path = q >= 0 ? url.substring(0, q) : url;
        }
        if (path == null) path = "";
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            // 少数直链把 mime 放在查询串里，例如 ?mime=video/mp4
            String lower = url.toLowerCase(Locale.ROOT);
            if (lower.contains("mime=video") || lower.contains("format=mp4")) return "MP4";
            return null;
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        // .ts / .m4s 是 HLS/DASH 的分片，不单独入队；它们的清单 m3u8/mpd 才是入口。
        if ("ts".equals(ext) || "m4s".equals(ext)) return null;
        if (!MEDIA_EXT.contains(ext) && !FILE_EXT.contains(ext)) return null;
        if ("m3u8".equals(ext) || "m3u".equals(ext)) return "M3U8";
        if ("mp4".equals(ext) || "m4v".equals(ext)) return "MP4";
        if ("mov".equals(ext)) return "MOV";
        if ("flv".equals(ext)) return "FLV";
        if ("webm".equals(ext)) return "WEBM";
        if ("mkv".equals(ext)) return "MKV";
        if ("avi".equals(ext)) return "AVI";
        if ("3gp".equals(ext)) return "3GP";
        if ("mp3".equals(ext)) return "MP3";
        if ("m4a".equals(ext)) return "M4A";
        if ("aac".equals(ext)) return "AAC";
        if ("flac".equals(ext)) return "FLAC";
        if ("wav".equals(ext)) return "WAV";
        if ("ogg".equals(ext)) return "OGG";
        if ("opus".equals(ext)) return "OPUS";
        if ("wmv".equals(ext)) return "WMV";
        return "文件";
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    protected void onPause() {
        if (web != null) web.onPause();
        super.onPause();
    }

    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    protected void onDestroy() {
        try {
            if (web != null) {
                web.stopLoading();
                web.removeJavascriptInterface("JfSniff");
                web.destroy();
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }
}
