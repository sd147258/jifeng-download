package com.jifeng.download;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/** 主界面：粘贴/分享链接加任务，列表展示进度。 */
public class MainActivity extends Activity implements TaskAdapter.Actions {

    private static final Pattern FILE_RE = Pattern.compile(
            "\\.(zip|rar|7z|tar|gz|exe|apk|ipa|pdf|epub|mp4|mkv|avi|mov|mp3|flac|wav|docx?|xlsx?|pptx?|txt|csv|iso|bin)(\\?|#|$)",
            Pattern.CASE_INSENSITIVE);

    private EditText input;
    private TextView tip;
    private TextView speed;
    private TextView queueInfo;
    private TextView empty;
    private ListView list;
    private TaskAdapter adapter;
    private View selBar;
    private TextView selCount;
    private TextView tabActive;
    private TextView tabDone;
    private TextView tabOther;
    private TextView btnPauseAll;
    private TextView btnSort;
    private TextView btnClearDone;
    private TextView btnSelectAll;
    private TextView btnBatchResume;
    private View cloudLink;
    private TextView cloudLinkTitle;
    private TextView cloudLinkSub;
    private TextView cloudLinkAction;
    /** 0=进行中，1=已完成，2=失败/取消。 */
    private int group;
    /** 首次进入且“进行中”为空时，自动跳到有任务的分组；用户手动切过页签后不再抢焦点。 */
    private boolean autoGroup = true;
    private int errorCount;
    private int pauseableCount;
    /** 0=最近添加，1=文件名，2=文件大小，3=状态。 */
    private int sortMode;
    private int activeCount;
    private int resumableCount;
    private int doneCount;
    private Handler handler;
    private boolean clipChecked;
    private boolean askedOnce;
    /** 网页嗅探 Activity 返回码。 */
    private static final int REQ_WEB_SNIFF = 1201;
    /** 服务被系统回收后，列表会短暂为空；限频重新拉起一次，避免任务“消失”。 */
    private long lastServiceKick;

    private final Runnable tick = new Runnable() {
        public void run() {
            refresh();
            handler.postDelayed(this, 700);
        }
    };

    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        input = (EditText) findViewById(R.id.urlInput);
        tip = (TextView) findViewById(R.id.tip);
        speed = (TextView) findViewById(R.id.speed);
        queueInfo = (TextView) findViewById(R.id.queueInfo);
        empty = (TextView) findViewById(R.id.empty);
        list = (ListView) findViewById(R.id.list);
        Button btnAdd = (Button) findViewById(R.id.btnAdd);
        Button btnPaste = (Button) findViewById(R.id.btnPaste);
        TextView btnGrab = (TextView) findViewById(R.id.btnGrabPage);
        TextView btnSettings = (TextView) findViewById(R.id.btnSettings);
        TextView btnReport = (TextView) findViewById(R.id.btnReport);
        TextView subtitle = (TextView) findViewById(R.id.subtitle);
        cloudLink = findViewById(R.id.cloudLink);
        cloudLinkTitle = (TextView) findViewById(R.id.cloudLinkTitle);
        cloudLinkSub = (TextView) findViewById(R.id.cloudLinkSub);
        cloudLinkAction = (TextView) findViewById(R.id.cloudLinkAction);
        View.OnClickListener cloudClick = new View.OnClickListener() {
            public void onClick(View v) {
                onCloudLink();
            }
        };
        cloudLink.setOnClickListener(cloudClick);
        cloudLinkAction.setOnClickListener(cloudClick);
        btnPauseAll = (TextView) findViewById(R.id.btnPauseAll);
        btnSort = (TextView) findViewById(R.id.btnSort);
        btnClearDone = (TextView) findViewById(R.id.btnClearDone);
        btnSelectAll = (TextView) findViewById(R.id.btnSelectAll);
        TextView btnMulti = (TextView) findViewById(R.id.btnMulti);
        sortMode = getSharedPreferences("cfg", MODE_PRIVATE).getInt("sortMode", 0);
        updateSortLabel();
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            subtitle.setText("v" + pi.versionName + " · 原名下载 · 云匣容错 · 分析报告");
        } catch (Exception ignored) {
        }
        refreshCloudLink();

        adapter = new TaskAdapter(this, this);
        list.setAdapter(adapter);
        handler = new Handler();

        selBar = findViewById(R.id.selBar);
        selCount = (TextView) findViewById(R.id.selCount);
        tabActive = (TextView) findViewById(R.id.tabActive);
        tabDone = (TextView) findViewById(R.id.tabDone);
        tabOther = (TextView) findViewById(R.id.tabOther);
        tabActive.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                switchGroup(0);
            }
        });
        tabDone.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                switchGroup(1);
            }
        });
        tabOther.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                switchGroup(2);
            }
        });
        Button btnBatchPause = (Button) findViewById(R.id.btnBatchPause);
        Button btnBatchResume = (Button) findViewById(R.id.btnBatchResume);
        Button btnBatchDelete = (Button) findViewById(R.id.btnBatchDelete);
        Button btnExitSel = (Button) findViewById(R.id.btnExitSel);
        this.btnBatchResume = btnBatchResume;
        btnBatchResume.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                onBatchResume(adapter.selectedIds());
            }
        });
        btnBatchPause.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                onBatchPause(adapter.selectedIds());
            }
        });
        btnBatchDelete.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                onBatchDelete(adapter.selectedIds());
            }
        });
        btnExitSel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                adapter.clearSelection();
                selBar.setVisibility(View.GONE);
            }
        });
        btnSelectAll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (adapter.isAllSelected()) adapter.clearSelection();
                else adapter.selectAll();
                if (adapter.selectedIds().isEmpty()) selBar.setVisibility(View.GONE);
            }
        });
        btnPauseAll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (pauseableCount > 0) {
                    startService(new Intent(MainActivity.this, DownloadService.class)
                            .setAction(DownloadService.ACTION_PAUSE_ALL));
                    setTip("已暂停全部任务");
                } else if (resumableCount > 0) {
                    startService(new Intent(MainActivity.this, DownloadService.class)
                            .setAction(DownloadService.ACTION_RESUME_ALL));
                    setTip("已继续全部任务");
                } else {
                    toast("当前没有可暂停或继续的任务");
                }
                refresh();
            }
        });
        btnMulti.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (adapter.getCount() == 0) {
                    toast("当前列表没有任务");
                    return;
                }
                adapter.selectAll();
                setTip("已进入多选，点任务卡可取消选中");
            }
        });
        btnSort.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                PopupMenu pm = new PopupMenu(MainActivity.this, btnSort);
                pm.getMenu().add(0, 0, 0, "智能排序（进行中、队列优先）");
                pm.getMenu().add(0, 1, 1, "文件名");
                pm.getMenu().add(0, 2, 2, "文件大小");
                pm.getMenu().add(0, 3, 3, "任务状态");
                pm.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
                    public boolean onMenuItemClick(MenuItem item) {
                        sortMode = item.getItemId();
                        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                                .putInt("sortMode", sortMode).apply();
                        updateSortLabel();
                        refresh();
                        return true;
                    }
                });
                pm.show();
            }
        });
        btnClearDone.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (group == 2) {
                    retryAllFailed();
                    return;
                }
                if (doneCount <= 0) {
                    toast("还没有已完成的任务");
                    return;
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("清理已完成")
                        .setMessage("将移除 " + doneCount + " 条已完成记录；已下载的文件会保留。")
                        .setPositiveButton("清理记录", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                startService(new Intent(MainActivity.this, DownloadService.class)
                                        .setAction(DownloadService.ACTION_CLEAR_DONE));
                                setTip("正在清理已完成记录…");
                                refresh();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });

        btnAdd.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                submit();
            }
        });
        Button btnDecode = (Button) findViewById(R.id.btnDecode);
        btnDecode.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                decode();
            }
        });
        btnGrab.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                openWebSniff();
            }
        });
        btnGrab.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                grabPageFlow(false);
                toast("快速抓页：只读静态 HTML，不执行网页 JS");
                return true;
            }
        });
        btnPaste.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pasteFromClipboard(true);
            }
        });
        btnSettings.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showSettings();
            }
        });
        btnReport.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new android.content.Intent(MainActivity.this, ReportActivity.class));
            }
        });
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent e) {
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    submit();
                    return true;
                }
                return false;
            }
        });

        startService(new Intent(this, DownloadService.class).setAction(DownloadService.ACTION_SYNC));
        askPermissions();
        handleShare(getIntent());
        handlePlay(getIntent());
    }

    /** 调试/自检入口：带 play_uri 启动时直接进播放器，便于无触摸环境下验证。 */
    /** 调试：把本进程所有线程的栈打到 logcat（TAG JfDump）。 */
    private void dumpStacks() {
        new Thread(new Runnable() {
            public void run() {
                StringBuilder sb = new StringBuilder();
                java.util.Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
                for (java.util.Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
                    Thread th = e.getKey();
                    sb.append("TH ").append(th.getName()).append(" | ").append(th.getState()).append("\n");
                    int n = 0;
                    for (StackTraceElement st : e.getValue()) {
                        if (st.getClassName().startsWith("java.lang.Thread")) continue;
                        sb.append("    ").append(st.getClassName()).append(".")
                                .append(st.getMethodName()).append(":")
                                .append(st.getLineNumber()).append("\n");
                        if (++n >= 8) break;
                    }
                }
                String all2 = sb.toString();
                int step = 900;
                for (int i = 0; i < all2.length(); i += step) {
                    android.util.Log.i("JfDump", all2.substring(i, Math.min(all2.length(), i + step)));
                }
                android.util.Log.i("JfDump", "END total=" + all.size());
            }
        }, "JfDumpT").start();
    }

    private void handlePlay(Intent intent) {
        if (intent == null) return;
        // 自检开关按本次 Intent 重置：上一次自检留下的状态不能影响正常下载
        BtDownloader.forceDht = false;
        BtDownloader.metaProbeOnly = false;
        BtDownloader.dhtProbeOnly = false;
        BtDownloader.dhtEnabled = true;
        BtDownloader.dhtBudgetMs = 12000;
        Dht.DEBUG = false;
        synchronized (Dht.EXTRA) {
            Dht.EXTRA.clear();
        }
        DownloadEngine.assistEnabled = true;
        FtpDownloader.DEBUG = intent.getBooleanExtra("ftp_debug", false);
        if (intent.getBooleanExtra("dump", false)) dumpStacks();
        String th = intent.getStringExtra("thunder");
        if (th != null && th.length() > 0) {
            String real = Thunder.decode(th);
            input.setText(real == null ? "（未能还原）" : real);
            toast(real == null ? "不是有效的迅雷专用链" : "已还原为真实地址");
            return;
        }
        String net = intent.getStringExtra("nettest");
        if (net != null && net.length() > 0) {
            if ("pause".equals(net)) {
                DownloadService.debugNetPause();
                toast("已模拟断网：正在跑的任务应自动暂停");
            } else {
                DownloadService.debugNetResume();
                toast("已模拟网络恢复：应自动续传");
            }
            return;
        }
        int limitKb = intent.getIntExtra("limit_kb", -1);
        if (limitKb >= 0) {
            DownloadEngine.speedLimit = limitKb * 1024L;
            getSharedPreferences("cfg", MODE_PRIVATE).edit().putLong("speedKb", limitKb).apply();
        }
        if (intent.hasExtra("noassist")) {
            DownloadEngine.assistEnabled = !intent.getBooleanExtra("noassist", true);
        }
        String batch = intent.getStringExtra("batch_text");
        if (batch != null && batch.length() > 0) {
            input.setText(batch);
            submit();
            return;
        }
        String dhtNode = intent.getStringExtra("dht_node");
        if (dhtNode != null && dhtNode.length() > 0) {
            for (String one : dhtNode.split(",")) {
                String a = one.trim();
                if (a.length() > 0) Dht.EXTRA.add(a);
            }
        }
        String noDht = intent.getStringExtra("no_dht");
        if (noDht != null) BtDownloader.dhtEnabled = !"1".equals(noDht) && !"true".equals(noDht);
        if (intent.getBooleanExtra("force_dht", false)) BtDownloader.forceDht = true;
        if (intent.hasExtra("cloud_box")) {
            getSharedPreferences("cfg", MODE_PRIVATE).edit()
                    .putBoolean("cloudBoxOn", intent.getBooleanExtra("cloud_box", true)).apply();
        }
        if (intent.getBooleanExtra("auto_open", false)) {
            autoOpen = true;
            autoOpenArmed = true;
            autoOpenPrimed = false;
            autoOpenSeen.clear();
        }
        if (intent.getBooleanExtra("meta_only", false)) BtDownloader.metaProbeOnly = true;
        if (intent.getBooleanExtra("dht_debug", false)) Dht.DEBUG = true;
        if (intent.getBooleanExtra("dht_only", false)) BtDownloader.dhtProbeOnly = true;
        String dhtBudget = intent.getStringExtra("dht_ms");
        if (dhtBudget != null) {
            try {
                BtDownloader.dhtBudgetMs = Long.parseLong(dhtBudget.trim());
            } catch (Exception ignored) {
            }
        }
        String gp = intent.getStringExtra("grab_page");
        if (gp != null && gp.length() > 0) {
            input.setText(gp);
            grabPageFlow(!intent.getBooleanExtra("grab_ui", false));
            return;
        }
        String start = intent.getStringExtra("start_url");
        if (start != null && start.length() > 0) {
            addToQueue(start, "", "");
            input.setText(start);
            return;
        }
        if (intent.getBooleanExtra("pause_all", false)) {
            DownloadService.debugPauseAll();
            toast("已暂停全部任务（自检）");
            return;
        }
        if (intent.getBooleanExtra("stream_first", false)) {
            for (DownloadEngine.Task t : DownloadService.snapshot()) {
                if (!"done".equals(t.status) && !t.btMulti && isMedia(t.filename)) {
                    onOpen(t);
                    return;
                }
            }
            toast("没有可边下边播的单流任务");
            return;
        }
        String d = intent.getStringExtra("decode_url");
        if (d != null && d.length() > 0) {
            input.setText(d);
            decode();
            return;
        }
        String u = intent.getStringExtra("play_uri");
        if (u == null || u.length() == 0) return;
        Intent p = new Intent(this, PlayerActivity.class)
                .putExtra(PlayerActivity.EXTRA_URI, u)
                .putExtra(PlayerActivity.EXTRA_NAME, "测试视频 mov_bbb.mp4")
                .putExtra(PlayerActivity.EXTRA_MIME, "video/mp4");
        startActivity(p);
    }

    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShare(intent);
        handlePlay(intent);
    }

    protected void onResume() {
        super.onResume();
        refreshCloudLink();
        handler.removeCallbacks(tick);
        handler.post(tick);
        if (!clipChecked) {
            clipChecked = true;
            pasteFromClipboard(false);
        }
    }

    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(tick);
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        return super.dispatchTouchEvent(ev);
    }

    // ------------------------------------------------------------ 交互
    /** 超级解码：把网页/分享链接解析成可直接下载的文件地址。 */
    private void decode() {
        String raw = input.getText().toString().trim();
        if (raw.length() == 0) {
            raw = clipText();
        }
        if (raw.length() == 0) {
            toast("先粘贴网页链接或分享文案");
            return;
        }
        final String text = raw;
        setTip("超级解码中，正在抓取页面…");
        new Thread(new Runnable() {
            public void run() {
                final Sniffer.Result r = Sniffer.resolve(text);
                handler.post(new Runnable() {
                    public void run() {
                        Sniffer.Hit best = Sniffer.bestOverall(r);
                        if (best == null) {
                            setTip("");
                            String reason = r.failReason == null || r.failReason.length() == 0
                                    ? "没解析到可下载的地址（候选是封面、预览或广告时不会自动下载）"
                                    : r.failReason;
                            showDecodeFailed(reason, r.seedUrl, r);
                            return;
                        }
                        if ("M3U8".equals(best.kind)) {
                            // 页面只有切片：直接下 m3u8，由引擎合并成可播放的 mp4
                            setTip("识别到 m3u8 切片，开始下载并合并");
                        } else if ("磁力".equals(best.kind)) {
                            setTip("识别到磁力链接，开始下载种子");
                        } else {
                            setTip("解码成功，开始下载");
                        }
                        addToQueue(best.url, best.referer, best.cookie, "", r.pageTitle);
                        input.setText("");
                        toast("M3U8".equals(best.kind)
                                ? "m3u8 已解析，开始下载"
                                : ("磁力".equals(best.kind) ? "磁力链接已加入队列，正在找源"
                                        : (best.kind + " 已解析，开始下载")));
                    }
                });
            }
        }, "sniffer").start();
    }

    /** 解码失败弹窗：给出原因，并提供「用浏览器打开」兜底入口。 */
    private void showDecodeFailed(String reason, String pageUrl) {
        showDecodeFailed(reason, pageUrl, null);
    }

    /** 带诊断细节的失败弹窗，方便把现场反馈回来。 */
    private void showDecodeFailed(String reason, String pageUrl, final Sniffer.Result r) {
        String msg = reason;
        if (r != null && (r.finalUrl.length() > 0 || r.seedUrl.length() > 0)) {
            msg = reason
                    + "\n\n落地地址：" + (r.finalUrl.length() > 0 ? r.finalUrl : r.seedUrl)
                    + "\n正文长度：" + r.bodyLen + " 字符"
                    + "\n命中的候选：" + r.hits.size() + " 条"
                    + (r.sawM3u8 ? "\n检测到 m3u8 切片" : "")
                    + (r.hops.isEmpty() ? "" : "\n跳转：" + r.hops.size() + " 次");
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("未能解码")
                .setMessage(msg);
        final String copy = msg;
        b.setNeutralButton("复制详情", new DialogInterface.OnClickListener() {
            public void onClick(DialogInterface d, int w) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("decode", copy));
                toast("详情已复制，可发给我定位");
            }
        });
        if (pageUrl != null && pageUrl.startsWith("http")) {
            final String url = pageUrl;
            b.setPositiveButton("用浏览器打开", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) {
                    openInBrowser(url);
                }
            });
        }
        b.setNegativeButton("关闭", null).show();
    }

    /** 入队：前台服务被系统拒绝启动时做一次降级重试，并给出明确提示。 */
    // ---------------------------------------------------------------- 整页抓取
    /** 抓当前输入框里那一页的所有可下载文件；autoAll=true 时直接全部入队（自检/无触摸环境用）。 */
    /**
     * 打开内置网页嗅探器。它和“抓本页链接”的区别是真正执行页面 JS：
     * 抖音/B站这类静态 HTML 不给直链的页面，靠 WebView 的网络请求和 DOM 扫描来捕获。
     */
    private void openWebSniff() {
        String raw = input.getText().toString().trim();
        if (raw.length() == 0) raw = clipText();
        String url = Sniffer.extractUrl(raw);
        if (url.length() == 0) {
            toast("先输入网页地址，或从浏览器分享一个网页链接");
            return;
        }
        if (!(url.startsWith("http://") || url.startsWith("https://"))) {
            toast("网页嗅探只支持 http/https 网页；磁力/FTP 请直接下载");
            return;
        }
        Intent i = new Intent(this, WebSniffActivity.class);
        i.putExtra(WebSniffActivity.EXTRA_START_URL, url);
        startActivityForResult(i, REQ_WEB_SNIFF);
    }

    /** 网页嗅探返回多个地址：逐个带各自的 Referer/Cookie/UA 入队。 */
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_WEB_SNIFF || resultCode != RESULT_OK || data == null) return;
        ArrayList<String> urls = data.getStringArrayListExtra(WebSniffActivity.EXTRA_URLS);
        ArrayList<String> refs = data.getStringArrayListExtra(WebSniffActivity.EXTRA_REFERERS);
        ArrayList<String> cookies = data.getStringArrayListExtra(WebSniffActivity.EXTRA_COOKIES);
        ArrayList<String> uas = data.getStringArrayListExtra(WebSniffActivity.EXTRA_UAS);
        ArrayList<String> names = data.getStringArrayListExtra(WebSniffActivity.EXTRA_NAMES);
        if (urls == null || urls.isEmpty()) return;
        int added = 0;
        for (int i = 0; i < urls.size(); i++) {
            String ref = refs != null && i < refs.size() ? refs.get(i) : "";
            String ck = cookies != null && i < cookies.size() ? cookies.get(i) : "";
            String ua = uas != null && i < uas.size() ? uas.get(i) : "";
            String nm = names != null && i < names.size() ? names.get(i) : "";
            if (addToQueue(urls.get(i), ref, ck, ua, nm)) added++;
        }
        if (added > 0) {
            input.setText("");
            setTip("已从网页嗅探加入 " + added + " 个任务");
            toast("已加入 " + added + " 个下载任务");
        } else {
            setTip("没有新增任务（可能都已在队列中）");
        }
    }

    private void grabPageFlow(final boolean autoAll) {
        final String text = input.getText().toString().trim();
        if (text.length() == 0) {
            toast("先粘贴网页地址");
            return;
        }
        if (text.toLowerCase().startsWith("magnet:")) {
            toast("磁力链不用抓页面，直接点「下载」");
            return;
        }
        setTip("正在抓这一页的下载链接…");
        new Thread(new Runnable() {
            public void run() {
                final Sniffer.PageResult pr = Sniffer.grabPage(text, 80);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (pr.error.length() > 0) {
                            setTip("");
                            toast(pr.error);
                            return;
                        }
                        if (pr.links.isEmpty()) {
                            setTip("");
                            toast("这一页没找到可下载的文件（图片 / 视频 / 压缩包 / 文档都算）");
                            return;
                        }
                        setTip("这一页找到 " + pr.links.size() + " 个可下载文件");
                        if (autoAll) {
                            enqueueGrab(pr, null);
                            return;
                        }
                        showGrabDialog(pr);
                    }
                });
            }
        }, "jf-grab").start();
    }

    /** 勾选弹窗：默认全选，取消勾就只下剩下的。 */
    private void showGrabDialog(final Sniffer.PageResult pr) {
        final int n = pr.links.size();
        final String[] items = new String[n];
        final boolean[] checked = new boolean[n];
        for (int i = 0; i < n; i++) {
            items[i] = labelOfLink(pr.links.get(i));
            checked[i] = true;
        }
        new AlertDialog.Builder(this)
                .setTitle("这一页有 " + n + " 个可下载文件")
                .setMultiChoiceItems(items, checked, new DialogInterface.OnMultiChoiceClickListener() {
                    public void onClick(DialogInterface d, int which, boolean isChecked) {
                        checked[which] = isChecked;
                    }
                })
                .setPositiveButton("下载选中的", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        enqueueGrab(pr, checked);
                    }
                })
                .setNeutralButton("全选", null)
                .setNegativeButton("取消", null)
                .show();
    }

    /** checked=null 表示全下；referer/cookie 一并带给引擎，防盗链页面也能过。 */
    private void enqueueGrab(Sniffer.PageResult pr, boolean[] checked) {
        int added = 0;
        for (int i = 0; i < pr.links.size(); i++) {
            if (checked != null && !checked[i]) continue;
            if (addToQueue(pr.links.get(i), pr.pageUrl, pr.cookie, "", pr.pageTitle)) added++;
        }
        if (added == 0) {
            toast("一个都没勾");
            setTip("");
            return;
        }
        setTip("已从这一页加入 " + added + " 个任务");
        toast("已加入 " + added + " 个下载任务");
    }

    private String labelOfLink(String u) {
        try {
            java.net.URL x = new java.net.URL(u);
            String p = x.getPath() == null ? "" : x.getPath();
            String name = p.substring(p.lastIndexOf('/') + 1);
            if (name.length() == 0) name = x.getHost();
            return name + "  ·  " + x.getHost();
        } catch (Exception e) {
            return u;
        }
    }

    private boolean addToQueue(String url, String referer, String cookie) {
        return addToQueue(url, referer, cookie, "");
    }

    private boolean addToQueue(String url, String referer, String cookie, String ua) {
        return addToQueue(url, referer, cookie, ua, "");
    }

    private boolean addToQueue(String url, String referer, String cookie, String ua, String title) {
        if (url != null && url.startsWith("thunder://")) {
            String real = Thunder.decode(url);
            if (real != null && real.length() > 0) url = real;
        }
        if (isAlreadyQueued(url)) {
            setTip("这个链接已经在队列中，没有重复添加");
            toast("已在队列中");
            return false;
        }
        // 新任务入队后自动切到「进行中」，否则停在「已完成」页签会以为没加进去
        group = 0;
        autoGroup = false;
        adapter.clearSelection();
        selBar.setVisibility(View.GONE);
        Intent i = new Intent(this, DownloadService.class)
                .setAction(DownloadService.ACTION_ADD)
                .putExtra(DownloadService.EXTRA_URL, url);
        if (title != null && title.length() > 0) i.putExtra(DownloadService.EXTRA_NAME, title);        if (referer != null && referer.length() > 0) i.putExtra(DownloadService.EXTRA_REFERER, referer);
        if (cookie != null && cookie.length() > 0) i.putExtra(DownloadService.EXTRA_COOKIE, cookie);
        if (ua != null && ua.length() > 0) i.putExtra(DownloadService.EXTRA_UA, ua);
        try {
            startService(i);
            return true;
        } catch (Exception e) {
            try {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                else throw e;
                return true;
            } catch (Exception e2) {
                toast("系统拦住了后台启动下载，请回到 App 界面再点一次");
                return false;
            }
        }
    }

    private boolean isAlreadyQueued(String url) {
        if (url == null || url.length() == 0) return false;
        for (DownloadEngine.Task t : DownloadService.snapshot()) {
            if (url.equals(t.url)
                    && ("pending".equals(t.status) || "preparing".equals(t.status)
                    || "running".equals(t.status) || "paused".equals(t.status))) {
                return true;
            }
        }
        return false;
    }

    private void openInBrowser(String url) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(i);
        } catch (Exception e) {
            toast("没有可以打开该链接的浏览器");
        }
    }

    private String clipText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) return "";
        ClipData cd = cm.getPrimaryClip();
        if (cd == null || cd.getItemCount() == 0) return "";
        CharSequence t = cd.getItemAt(0).coerceToText(this);
        return t == null ? "" : t.toString().trim();
    }

    private void submit() {
        String raw = input.getText().toString().trim();
        List<String> many = Sniffer.splitLinks(raw);
        if (many.size() > 1) {
            submitBatch(many);
            return;
        }
        if (Magnet.looksLike(raw)) {
            Magnet m = Magnet.parse(raw);
            if (m == null || !m.valid()) {
                toast(m == null ? "磁力链格式不对：应以 magnet:? 开头" : m.errorHint());
                return;
            }
            if (!addToQueue(raw, "", "")) return;
            input.setText("");
            setTip(m.trackers.isEmpty()
                    ? "已加入队列，但这条磁力链没有 tracker，可能找不到下载源"
                    : ("已加入队列：磁力下载（" + m.hashHex.substring(0, 8) + "…）"));
            askNotification();
            return;
        }
        if (Thunder.isEd2k(raw)) {
            toast("ed2k 电驴链接暂不支持，请用 http 直链");
            return;
        }
        if (raw.toLowerCase().startsWith("ftp://")) {
            if (!addToQueue(raw, "", "")) return;
            input.setText("");
            setTip("已加入队列：FTP 下载（单连接，支持断点续传）");
            askNotification();
            return;
        }
        String th = Thunder.decode(raw);
        String url = th != null ? th : Sniffer.extractUrl(raw);
        if (url.length() == 0) {
            toast("只支持 http / https 链接");
            return;
        }
        if (th != null) {
            input.setText(th);
            toast("已识别迅雷专用链，还原为真实地址");
        }
        // 「下载」按钮走智能路由：明确是文件直链才直接下，其余一律先超级解码再自动下载。
        if (!FILE_RE.matcher(url).find() && !url.toLowerCase().contains(".m3u8")) {
            decode();
            return;
        }
        boolean ok = addToQueue(url, "", "");
        input.setText("");
        if (ok) setTip("已加入队列，正在解析链接…");
        askNotification();
    }

    /**
     * 批量下载：一次贴进来多条链接，逐条解析（磁力/迅雷直入，网页取最佳直链），
     * 能下的全部入队，最后报一句「成功几个、失败几个」。最多一次 10 条，多出来的留在输入框。
     */
    private void submitBatch(final List<String> links) {
        final int max = Math.min(links.size(), 10);
        final StringBuilder tail = new StringBuilder();
        for (int i = max; i < links.size(); i++) {
            if (tail.length() > 0) tail.append('\n');
            tail.append(links.get(i));
        }
        setTip("批量解析中：共 " + max + " 条链接…");
        new Thread(new Runnable() {
            public void run() {
                final List<String[]> jobs = new ArrayList<String[]>();
                final List<String> fails = new ArrayList<String>();
                for (int i = 0; i < max; i++) {
                    String link = links.get(i);
                    if (Magnet.looksLike(link)) {
                        Magnet m = Magnet.parse(link);
                        if (m == null || !m.valid()) {
                            fails.add(m != null && m.v2Only() ? "v2(btmh) 磁力暂不支持" : "磁力链缺 btih");
                        } else {
                            jobs.add(new String[]{link, "", "", ""});
                        }
                        continue;
                    }
                    String th = Thunder.decode(link);
                    if (th != null) link = th;
                    Sniffer.Result r = Sniffer.resolve(link);
                    Sniffer.Hit best = Sniffer.bestOverall(r);
                    if (best != null && best.url.length() > 0) {
                        jobs.add(new String[]{best.url,
                                best.referer == null ? "" : best.referer,
                                best.cookie == null ? "" : best.cookie,
                                r.pageTitle == null ? "" : r.pageTitle});
                        continue;
                    }
                    fails.add(r.failReason == null || r.failReason.length() == 0
                            ? "没解析到可下载地址" : r.failReason);
                }
                handler.post(new Runnable() {
                    public void run() {
                        java.util.HashSet<String> seen = new java.util.HashSet<String>();
                        int added = 0;
                        for (String[] j : jobs) {
                            if (j[0] == null || !seen.add(j[0])) continue;
                            if (addToQueue(j[0], j[1], j[2], "", j.length > 3 ? j[3] : "")) added++;
                        }
                        input.setText(tail.toString());
                        setTip("批量加入 " + added + " 个任务"
                                + (fails.isEmpty() ? "" : ("，" + fails.size() + " 条没解析成功")));
                        if (!fails.isEmpty()) toast("没解析成功：" + fails.get(0));
                        askNotification();
                    }
                });
            }
        }, "batch-decode").start();
    }

    private void pasteFromClipboard(boolean manual) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip()) {
            if (manual) toast("剪贴板是空的");
            return;
        }
        ClipData cd = cm.getPrimaryClip();
        if (cd == null || cd.getItemCount() == 0) return;
        CharSequence text = cd.getItemAt(0).coerceToText(this);
        if (text == null) return;
        String s = text.toString().trim();
        String url = Sniffer.extractUrl(s);
        if (url.length() == 0) {
            if (manual) toast("剪贴板里没有链接");
            return;
        }
        if (!manual && !FILE_RE.matcher(url).find()) return;
        input.setText(url);
        input.setSelection(url.length());
        setTip("已从剪贴板取到链接，点「下载」开始");
    }

    private void handleShare(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text == null) return;
        String url = Sniffer.extractUrl(text.toString());
        if (url.length() == 0) return;
        input.setText(url);
        submit();
        setTip("已接收分享链接");
    }

    /** HH:mm 校验；定时设置只接受 00:00–23:59。 */
    private boolean validClock(String s) {
        if (s == null || !s.matches("[0-2][0-9]:[0-5][0-9]")) return false;
        int h = Integer.parseInt(s.substring(0, 2));
        return h <= 23;
    }

    private void showSettings() {
        int dp = (int) (getResources().getDisplayMetrics().density * 20);
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp, dp / 3, dp, dp / 2);

        TextView perf = new TextView(this);
        perf.setText("下载性能");
        perf.setTextSize(12);
        perf.setTextColor(getColor(R.color.teal_light));
        perf.setTypeface(null, Typeface.BOLD);
        box.addView(perf);

        TextView segLabel = new TextView(this);
        segLabel.setText("分段并发（1–16；极速模式默认 16 段，服务器支持 Range 才会拆分）");
        segLabel.setTextSize(13);
        segLabel.setPadding(0, dp / 3, 0, 0);
        box.addView(segLabel);

        final EditText num = new EditText(this);
        num.setInputType(InputType.TYPE_CLASS_NUMBER);
        num.setText(String.valueOf(getSharedPreferences("cfg", MODE_PRIVATE).getInt("segments", 8)));
        box.addView(num);

        final android.widget.CheckBox fastMode = new android.widget.CheckBox(this);
        fastMode.setText("极速模式：固定 16 段并发，优先跑满带宽");
        fastMode.setTextSize(13);
        fastMode.setChecked(getSharedPreferences("cfg", MODE_PRIVATE)
                .getBoolean("fastMode", true));
        box.addView(fastMode);

        TextView parallelLabel = new TextView(this);
        parallelLabel.setText("同时下载任务（1–4，默认 2；多出的任务自动排队）");
        parallelLabel.setTextSize(13);
        parallelLabel.setPadding(0, dp / 3, 0, 0);
        box.addView(parallelLabel);

        final EditText parallelInput = new EditText(this);
        parallelInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        parallelInput.setText(String.valueOf(getSharedPreferences("cfg", MODE_PRIVATE).getInt("parallel", 2)));
        box.addView(parallelInput);

        TextView speedLabel = new TextView(this);
        speedLabel.setText("全局限速（KB/s，0 = 不限）");
        speedLabel.setTextSize(13);
        speedLabel.setPadding(0, dp / 3, 0, 0);
        box.addView(speedLabel);

        final EditText speedInput = new EditText(this);
        speedInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        speedInput.setText(String.valueOf(getSharedPreferences("cfg", MODE_PRIVATE)
                .getLong("speedKb", 0)));
        box.addView(speedInput);

        TextView retryLabel = new TextView(this);
        retryLabel.setText("失败自动重试（0–3 次；只重试网络类错误，403/404 不重试）");
        retryLabel.setTextSize(13);
        retryLabel.setPadding(0, dp / 3, 0, 0);
        box.addView(retryLabel);

        final EditText retryInput = new EditText(this);
        retryInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        retryInput.setText(String.valueOf(getSharedPreferences("cfg", MODE_PRIVATE)
                .getInt("autoRetry", 1)));
        box.addView(retryInput);

        final android.widget.CheckBox wifiOnly = new android.widget.CheckBox(this);
        wifiOnly.setText("仅 Wi-Fi / 以太网下载（移动流量下自动暂停，回到 Wi-Fi 自动续传）");
        wifiOnly.setTextSize(13);
        wifiOnly.setPadding(0, dp / 4, 0, 0);
        wifiOnly.setChecked(getSharedPreferences("cfg", MODE_PRIVATE)
                .getBoolean("wifiOnly", false));
        box.addView(wifiOnly);

        TextView scheduleLabel = new TextView(this);
        scheduleLabel.setText("定时下载 / 闲时计划");
        scheduleLabel.setTextSize(12);
        scheduleLabel.setTextColor(getColor(R.color.teal_light));
        scheduleLabel.setTypeface(null, Typeface.BOLD);
        scheduleLabel.setPadding(0, dp / 2, 0, 0);
        box.addView(scheduleLabel);

        final android.widget.CheckBox scheduleOn = new android.widget.CheckBox(this);
        scheduleOn.setText("只在设定时间段内下载（窗口外自动暂停，到点自动续传）");
        scheduleOn.setTextSize(13);
        scheduleOn.setChecked(getSharedPreferences("cfg", MODE_PRIVATE)
                .getBoolean("scheduleOn", false));
        box.addView(scheduleOn);

        final EditText scheduleStart = new EditText(this);
        scheduleStart.setSingleLine(true);
        scheduleStart.setHint("开始时间 HH:mm，例如 00:00");
        scheduleStart.setText(getSharedPreferences("cfg", MODE_PRIVATE)
                .getString("scheduleStart", "00:00"));
        box.addView(scheduleStart);

        final EditText scheduleEnd = new EditText(this);
        scheduleEnd.setSingleLine(true);
        scheduleEnd.setHint("结束时间 HH:mm，例如 07:00");
        scheduleEnd.setText(getSharedPreferences("cfg", MODE_PRIVATE)
                .getString("scheduleEnd", "07:00"));
        box.addView(scheduleEnd);

        TextView scheduleHint = new TextView(this);
        scheduleHint.setText("支持跨午夜：例如 23:00–07:00。开始和结束相同表示全天放行；窗口外点「继续」只会排队，不会偷跑流量。");
        scheduleHint.setTextSize(12);
        scheduleHint.setTextColor(getColor(R.color.dim));
        scheduleHint.setPadding(0, dp / 6, 0, 0);
        box.addView(scheduleHint);

        TextView naming = new TextView(this);
        naming.setText("文件命名");
        naming.setTextSize(12);
        naming.setTextColor(getColor(R.color.teal_light));
        naming.setTypeface(null, Typeface.BOLD);
        naming.setPadding(0, dp / 2, 0, 0);
        box.addView(naming);

        TextView namingHint = new TextView(this);
        namingHint.setText("优先采用服务器建议的文件名；从链接取名字时去掉参数，补全真实扩展名，清理 : * ? 等非法字符；重名自动编号为「文件名 (1).扩展名」。");
        namingHint.setTextSize(12);
        namingHint.setTextColor(getColor(R.color.dim));
        namingHint.setPadding(0, dp / 5, 0, 0);
        box.addView(namingHint);

        TextView done = new TextView(this);
        done.setText("完成与保存");
        done.setTextSize(12);
        done.setTextColor(getColor(R.color.teal_light));
        done.setTypeface(null, Typeface.BOLD);
        done.setPadding(0, dp / 2, 0, 0);
        box.addView(done);

        final android.widget.CheckBox sound = new android.widget.CheckBox(this);
        sound.setText("下载完成时响铃 + 震动提醒");
        sound.setTextSize(13);
        sound.setPadding(0, dp / 5, 0, 0);
        sound.setChecked(getSharedPreferences("cfg", MODE_PRIVATE)
                .getBoolean("soundOn", true));
        box.addView(sound);

        final android.widget.CheckBox cloudBox = new android.widget.CheckBox(this);
        cloudBox.setText("下载完直接存入云匣（不进相册，需安装云匣）");
        cloudBox.setTextSize(13);
        cloudBox.setChecked(getSharedPreferences("cfg", MODE_PRIVATE)
                .getBoolean("cloudBoxOn", true));
        box.addView(cloudBox);

        final android.widget.CheckBox playerBox = new android.widget.CheckBox(this);
        playerBox.setText("用疾风播放器打开云匣视频（需安装播放器）");
        playerBox.setTextSize(13);
        playerBox.setChecked(getSharedPreferences("cfg", MODE_PRIVATE)
                .getBoolean("playerOn", true));
        box.addView(playerBox);

        TextView hint = new TextView(this);
        hint.setText("勾选云匣后，成品直接进「云匣/下载/疾风下载」，不走系统下载目录，相册不会出现。未安装云匣时自动退回「Download/疾风下载」。安装疾风播放器后，点任务「打开」会优先拉起万能播放器；不装播放器则打开云匣。分段并非越多越快，服务器按连接限速时收益最明显。勾选「仅 Wi-Fi」后，移动流量下会自动暂停并保留断点，连回 Wi-Fi 自动续传。");
        hint.setTextSize(12);
        hint.setTextColor(getColor(R.color.dim));
        hint.setPadding(0, dp / 3, 0, dp / 3);
        box.addView(hint);
        scroll.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("设置")
                .setView(scroll)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        int n;
                        try {
                            n = Integer.parseInt(num.getText().toString().trim());
                        } catch (Exception e) {
                            n = 8;
                        }
                        if (n < 1) n = 1;
                        if (n > 16) n = 16;
                        int p;
                        try {
                            p = Integer.parseInt(parallelInput.getText().toString().trim());
                        } catch (Exception e) {
                            p = 2;
                        }
                        if (p < 1) p = 1;
                        if (p > 4) p = 4;
                        long kb = 0;
                        try {
                            kb = Long.parseLong(speedInput.getText().toString().trim());
                        } catch (Exception ignored) {
                        }
                        if (kb < 0) kb = 0;
                        int retry = 1;
                        try {
                            retry = Integer.parseInt(retryInput.getText().toString().trim());
                        } catch (Exception ignored) {
                        }
                        if (retry < 0) retry = 0;
                        if (retry > 3) retry = 3;
                        String schStart = scheduleStart.getText().toString().trim();
                        String schEnd = scheduleEnd.getText().toString().trim();
                        if (scheduleOn.isChecked()
                                && (!validClock(schStart) || !validClock(schEnd))) {
                            toast("定时时间格式不对，请用 HH:mm，例如 00:00、07:00");
                            return;
                        }
                        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                                .putInt("segments", n)
                                .putBoolean("fastMode", fastMode.isChecked())
                                .putInt("parallel", p)
                                .putLong("speedKb", kb)
                                .putInt("autoRetry", retry)
                                .putBoolean("wifiOnly", wifiOnly.isChecked())
                                .putBoolean("scheduleOn", scheduleOn.isChecked())
                                .putString("scheduleStart", validClock(schStart) ? schStart : "00:00")
                                .putString("scheduleEnd", validClock(schEnd) ? schEnd : "07:00")
                                .putBoolean("soundOn", sound.isChecked())
                                .putBoolean("cloudBoxOn", cloudBox.isChecked())
                                .putBoolean("playerOn", playerBox.isChecked())
                                .apply();
                        DownloadEngine.speedLimit = kb * 1024L;
                        startService(new Intent(MainActivity.this, DownloadService.class)
                                .setAction(DownloadService.ACTION_SYNC));
                        String schText = scheduleOn.isChecked()
                                ? "，定时 " + schStart + "–" + schEnd : "";
                        String retryText = retry > 0 ? "，失败重试 " + retry + " 次"
                                : "，失败不重试";
                        setTip(kb <= 0
                                ? ("已保存：" + (fastMode.isChecked() ? "极速 16 段" : n + " 段")
                                    + "，并发 " + p + " 个任务，不限速"
                                    + (wifiOnly.isChecked() ? "，仅 Wi-Fi" : "") + schText + retryText)
                                : ("已保存：" + (fastMode.isChecked() ? "极速 16 段" : n + " 段")
                                    + "，并发 " + p + " 个任务，限速 " + kb + " KB/s"
                                    + (wifiOnly.isChecked() ? "，仅 Wi-Fi" : "") + schText + retryText));
                        refreshCloudLink();
                        refresh();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ 列表刷新
    private long lastListSig = -1;
    /** 自检开关：--ez auto_open true 时，任务一下载完就自动点「打开」（验证软解链路用）。 */
    private boolean autoOpen;
    private boolean autoOpenArmed;
    private boolean autoOpenPrimed;
    private final java.util.HashSet<String> autoOpenSeen = new java.util.HashSet<String>();

    private void refresh() {
        List<DownloadEngine.Task> tasks = DownloadService.snapshot();
        if (tasks.isEmpty() && !DownloadService.alive()) {
            long now = System.currentTimeMillis();
            if (now - lastServiceKick > 3000) {
                lastServiceKick = now;
                startService(new Intent(this, DownloadService.class)
                        .setAction(DownloadService.ACTION_SYNC));
            }
        }

        int activeN = 0, doneN = 0, badN = 0, errN = 0;
        List<DownloadEngine.Task> shown = new ArrayList<>();
        for (DownloadEngine.Task t : tasks) {
            int g = groupOf(t);
            if (g == 0) activeN++;
            else if (g == 1) doneN++;
            else {
                badN++;
                if ("error".equals(t.status)) errN++;
            }
            if (g == group) shown.add(t);
        }
        errorCount = errN;
        // 首次进入时进行中为空，自动跳到有任务的分组；用户手动切页签后尊重选择。
        if (autoGroup && group == 0 && activeN == 0) {
            int fallback = doneN > 0 ? 1 : (badN > 0 ? 2 : 0);
            if (fallback != 0) {
                group = fallback;
                autoGroup = false;
                shown.clear();
                for (DownloadEngine.Task t : tasks) {
                    if (groupOf(t) == group) shown.add(t);
                }
            }
        }
        for (DownloadEngine.Task t : tasks) {
            if ("pending".equals(t.status) || t.queued) {
                t.queuePosition = DownloadService.queuePosition(t);
            } else {
                t.queuePosition = 0;
            }
        }
        long sig = 1;
        sortTasks(shown);
        sig = sig * 31 + sortMode;
        for (DownloadEngine.Task t : shown) {
            sig = sig * 31 + (t.id == null ? 0 : t.id.hashCode());
            sig = sig * 31 + (t.status == null ? 0 : t.status.hashCode());
            sig = sig * 31 + t.downloaded;
            sig = sig * 31 + t.total;
            sig = sig * 31 + (long) t.speed;
            sig = sig * 31 + (t.filename == null ? 0 : t.filename.hashCode());
            sig = sig * 31 + (t.publicUri == null ? 0 : t.publicUri.hashCode());
            sig = sig * 31 + t.finishedAt;
            sig = sig * 31 + t.createdAt;
            sig = sig * 31 + (t.queued ? 1 : 0);
            sig = sig * 31 + t.queuePosition;
            sig = sig * 31 + (t.error == null ? 0 : t.error.hashCode());
        }
        sig = sig * 31 + group;
        if (sig != lastListSig) {
            lastListSig = sig;
            adapter.setData(shown);
        }
        tabActive.setText("进行中 " + activeN);
        tabDone.setText("已完成 " + doneN);
        tabOther.setText("失败 " + badN);
        paintTabs();

        activeCount = 0;
        resumableCount = 0;
        pauseableCount = 0;
        doneCount = doneN;
        for (DownloadEngine.Task t : tasks) {
            if ("running".equals(t.status) || "preparing".equals(t.status)) activeCount++;
            if ("running".equals(t.status) || "preparing".equals(t.status)
                    || "pending".equals(t.status)) pauseableCount++;
            if ("paused".equals(t.status) || "error".equals(t.status)) resumableCount++;
        }
        paintGlobalControls();

        empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        if (shown.isEmpty()) {
            if (group == 0) empty.setText("暂无进行中的任务\n粘贴链接或从浏览器分享过来即可开始");
            else if (group == 1) empty.setText("还没有已完成的任务\n下载成功后文件会保存在「下载/疾风下载」或云匣，点卡片即可查看");
            else empty.setText("没有失败或取消的任务\n解析失败的任务会出现在这里，并附带原因");
        }

        List<String> fails = DownloadService.drainDeleteFailures();
        for (String f : fails) toast(f);

        if (autoOpen && autoOpenArmed) {
            if (!autoOpenPrimed) {
                // 第一次刷新把已有完成态记下来，之后只认“新完成的那个”
                for (DownloadEngine.Task t : tasks) {
                    if ("done".equals(t.status) && isAsf(t.filename) && t.id != null) {
                        autoOpenSeen.add(t.id);
                    }
                }
                autoOpenPrimed = true;
            }
            for (final DownloadEngine.Task t : tasks) {
                if ("done".equals(t.status) && isAsf(t.filename)
                        && t.id != null && !autoOpenSeen.contains(t.id)) {
                    autoOpenArmed = false;
                    autoOpenSeen.add(t.id);
                    handler.postDelayed(new Runnable() {
                        public void run() {
                            onOpen(t);
                        }
                    }, 400);
                    break;
                }
            }
        }

        double total = 0;
        int waiting = 0;
        for (DownloadEngine.Task t : tasks) {
            if ("running".equals(t.status)) total += t.speed;
            else if ("pending".equals(t.status) || t.queued) waiting++;
        }
        speed.setText(TaskAdapter.fmtSpeed(total));
        queueInfo.setText(tasks.isEmpty()
                ? "0 个任务 · 并发 " + DownloadService.maxParallel()
                : (tasks.size() + " 个任务 · 活跃 " + activeCount
                    + " · 并发 " + DownloadService.maxParallel()
                    + (waiting > 0 ? " · 排队 " + waiting : "")));
    }

    /** 智能排序：进行中优先，排队按真实位次，其余按最近时间。 */
    private void sortTasks(List<DownloadEngine.Task> list) {
        Collections.sort(list, new Comparator<DownloadEngine.Task>() {
            public int compare(DownloadEngine.Task a, DownloadEngine.Task b) {
                if (sortMode == 1) {
                    String x = a.filename == null ? "" : a.filename.toLowerCase();
                    String y = b.filename == null ? "" : b.filename.toLowerCase();
                    return x.compareTo(y);
                }
                if (sortMode == 2) {
                    long x = a.total > 0 ? a.total : a.downloaded;
                    long y = b.total > 0 ? b.total : b.downloaded;
                    return x == y ? 0 : (x > y ? -1 : 1);
                }
                if (sortMode == 3) {
                    int x = statusRank(a.status);
                    int y = statusRank(b.status);
                    return x == y ? 0 : (x < y ? -1 : 1);
                }
                if (sortMode == 0 && group == 0) {
                    int x = smartRank(a);
                    int y = smartRank(b);
                    if (x != y) return x < y ? -1 : 1;
                    if (x == 1) {
                        // 等待组严格按真实队列位次排，避免“队列第 1 位”反而排在后面。
                        int qa = a.queuePosition > 0 ? a.queuePosition : Integer.MAX_VALUE;
                        int qb = b.queuePosition > 0 ? b.queuePosition : Integer.MAX_VALUE;
                        if (qa != qb) return qa < qb ? -1 : 1;
                    }
                }
                long x = timeForSort(a);
                long y = timeForSort(b);
                if (x == y) {
                    String ia = a.id == null ? "" : a.id;
                    String ib = b.id == null ? "" : b.id;
                    return ib.compareTo(ia);
                }
                return x > y ? -1 : 1;
            }
        });
    }

    private static long timeForSort(DownloadEngine.Task t) {
        if (t.finishedAt > 0) return t.finishedAt;
        if (t.createdAt > 0) return t.createdAt;
        return t.savedAt;
    }

    private static int statusRank(String status) {
        if ("running".equals(status)) return 0;
        if ("preparing".equals(status)) return 1;
        if ("pending".equals(status)) return 2;
        if ("paused".equals(status)) return 3;
        if ("error".equals(status)) return 4;
        if ("done".equals(status)) return 5;
        return 6;
    }

    /** 进行中页签的智能顺序：正在跑 > 排队等位 > 已暂停 > 其他。 */
    private static int smartRank(DownloadEngine.Task t) {
        if ("running".equals(t.status) || "preparing".equals(t.status)) return 0;
        if (t.queued || "pending".equals(t.status)) return 1;
        if ("paused".equals(t.status)) return 2;
        return 3;
    }

    private void paintGlobalControls() {
        if (pauseableCount > 0) {
            btnPauseAll.setText("全部暂停");
            btnPauseAll.setTextColor(getColor(R.color.amber));
            btnPauseAll.setAlpha(1f);
            btnPauseAll.setEnabled(true);
        } else if (resumableCount > 0) {
            btnPauseAll.setText("全部继续");
            btnPauseAll.setTextColor(getColor(R.color.teal_light));
            btnPauseAll.setAlpha(1f);
            btnPauseAll.setEnabled(true);
        } else {
            btnPauseAll.setText("全部暂停");
            btnPauseAll.setTextColor(getColor(R.color.dim2));
            btnPauseAll.setAlpha(0.45f);
            btnPauseAll.setEnabled(false);
        }
        boolean showRetryAll = group == 2;
        if (showRetryAll) {
            btnClearDone.setText("全部重试");
            btnClearDone.setTextColor(getColor(R.color.amber));
            btnClearDone.setEnabled(errorCount > 0);
            btnClearDone.setAlpha(errorCount > 0 ? 1f : 0.4f);
        } else {
            btnClearDone.setText("清理已完成");
            btnClearDone.setTextColor(getColor(R.color.dim2));
            btnClearDone.setEnabled(doneCount > 0);
            btnClearDone.setAlpha(doneCount > 0 ? 1f : 0.4f);
        }
    }

    private void updateSortLabel() {
        if (btnSort == null) return;
        String[] labels = {"智能", "文件名", "大小", "状态"};
        btnSort.setText("排序 · " + labels[Math.max(0, Math.min(labels.length - 1, sortMode))]);
    }

    /** 任务归组：0 进行中，1 已完成，2 失败/取消。 */
    private int groupOf(DownloadEngine.Task t) {
        if ("done".equals(t.status)) return 1;
        if ("error".equals(t.status) || "canceled".equals(t.status)) return 2;
        return 0;
    }

    private void switchGroup(int g) {
        if (group == g) return;
        group = g;
        autoGroup = false;
        adapter.clearSelection();
        selBar.setVisibility(View.GONE);
        refresh();
    }

    private void paintTabs() {
        TextView[] tabs = {tabActive, tabDone, tabOther};
        for (int i = 0; i < tabs.length; i++) {
            boolean on = i == group;
            if (on) {
                tabs[i].setBackgroundResource(R.drawable.bg_tab_selected);
                tabs[i].setTextColor(getColor(R.color.text));
            } else {
                tabs[i].setBackgroundResource(0);
                tabs[i].setTextColor(getColor(R.color.dim));
            }
            tabs[i].setTypeface(null, on ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    private void setTip(String s) {
        tip.setText(s);
        handler.postDelayed(new Runnable() {
            public void run() {
                if (tip.getText() != null && tip.getText().toString().equals(s)) tip.setText("");
            }
        }, 4000);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------ 云匣联动状态
    private PackageInfo cloudBoxPackage() {
        try {
            return getPackageManager().getPackageInfo("com.yunxia.cloudbox", 0);
        } catch (Exception e) {
            return null;
        }
    }

    private void refreshCloudLink() {
        if (cloudLink == null) return;
        PackageInfo cb = cloudBoxPackage();
        boolean on = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("cloudBoxOn", true);
        if (cb == null) {
            cloudLinkTitle.setText("云匣未安装");
            cloudLinkSub.setText("成品会保存到系统下载目录 Download/疾风下载");
            cloudLinkAction.setText("说明 ›");
        } else if (!on) {
            cloudLinkTitle.setText("云匣联动已关闭");
            cloudLinkSub.setText("成品会保存到系统下载目录 Download/疾风下载");
            cloudLinkAction.setText("去开启 ›");
        } else if (!cloudImportUsable()) {
            cloudLinkTitle.setText("云匣导入接口不可用");
            cloudLinkSub.setText("成品会先存系统下载目录；修复后可在任务卡重试迁移");
            cloudLinkAction.setText("处理 ›");
        } else {
            String v = cb.versionName == null ? "" : " · v" + cb.versionName;
            cloudLinkTitle.setText("云匣联动已开启" + v);
            cloudLinkSub.setText("成品自动存入 云匣/下载/疾风下载");
            cloudLinkAction.setText("打开云匣 ›");
        }
    }

    /** 云匣装了但版本不对/被冻结时，import provider 可能不存在；这时不能假装联动可用。 */
    private boolean cloudImportUsable() {
        try {
            return getPackageManager().resolveContentProvider(
                    "com.yunxia.cloudbox.import", 0) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private void onCloudLink() {
        PackageInfo cb = cloudBoxPackage();
        if (cb == null) {
            new AlertDialog.Builder(this)
                    .setTitle("云匣未安装")
                    .setMessage("安装云匣后，下载完成的成品会直接存入：\n云匣 / 下载 / 疾风下载\n\n不进系统相册；卸载云匣前请先把重要文件导出。")
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        if (!cloudImportUsable()) {
            new AlertDialog.Builder(this)
                    .setTitle("云匣导入接口不可用")
                    .setMessage("已经检测到云匣，但系统找不到保存接口。常见原因是云匣被冻结、没有启动过，或安装的不是配套版本。\n\n"
                            + "成品不会丢：下载完成后会先保存到系统下载目录，任务卡点「重试」可以再次尝试迁入云匣。\n\n"
                            + "建议覆盖安装配套云匣 1.3.6，并先打开一次云匣再重试。")
                    .setPositiveButton("打开云匣", new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface d, int w) {
                            openCloudBox(null, "下载/疾风下载");
                        }
                    })
                    .setNegativeButton("知道了", null)
                    .show();
            return;
        }
        boolean on = getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("cloudBoxOn", true);
        if (!on) {
            getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("cloudBoxOn", true).apply();
            refreshCloudLink();
            toast("云匣联动已开启，后续成品自动存入云匣");
            return;
        }
        openCloudBox(null, "下载/疾风下载");
    }

    /** 直达云匣：带上 dir/rel，解锁后由云匣定位目录或直接打开成品。 */
    private void openCloudBox(String rel, String dir) {
        try {
            Intent cb = new Intent(Intent.ACTION_MAIN)
                    .setClassName("com.yunxia.cloudbox", "com.yunxia.cloudbox.ui.LockActivity");
            cb.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (dir != null && dir.length() > 0) cb.putExtra("dir", dir);
            if (rel != null && rel.length() > 0) cb.putExtra("rel", rel);
            startActivity(cb);
        } catch (Exception e) {
            toast("云匣启动失败，请手动打开云匣");
        }
    }

    // ------------------------------------------------------------ 卡片操作
    public void onToggle(DownloadEngine.Task t) {
        String action;
        if (t.queued) action = DownloadService.ACTION_DEQUEUE;
        else if ("running".equals(t.status) || "preparing".equals(t.status)
                || "pending".equals(t.status)) action = DownloadService.ACTION_PAUSE;
        else if ("paused".equals(t.status) || "error".equals(t.status)) action = DownloadService.ACTION_RESUME;
        else return;
        startService(new Intent(this, DownloadService.class).setAction(action).putExtra(DownloadService.EXTRA_ID, t.id));
        refresh();
    }

    public void onCancel(final DownloadEngine.Task t) {
        new AlertDialog.Builder(this)
                .setMessage("取消下载并删除已下载的部分？\n" + t.filename)
                .setPositiveButton("取消任务", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        startService(new Intent(MainActivity.this, DownloadService.class)
                                .setAction(DownloadService.ACTION_CANCEL)
                                .putExtra(DownloadService.EXTRA_ID, t.id));
                        refresh();
                    }
                })
                .setNegativeButton("继续下载", null)
                .show();
    }

    /** 删除任务：只删记录，或记录连同文件一起删。 */
    public void onDelete(final DownloadEngine.Task t) {
        final boolean hasFile = ("done".equals(t.status) && t.publicUri != null && t.publicUri.length() > 0)
                || t.file().exists();
        String msg = "任务：" + t.filename
                + "\n状态：" + statusText(t)
                + (hasFile ? "\n\n是否同时删除已下载的文件？" : "\n\n该任务没有可删除的文件。");
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("删除任务")
                .setMessage(msg)
                .setPositiveButton(hasFile ? "删除记录和文件" : "删除记录", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        sendDelete(t, hasFile);
                        refresh();
                    }
                });
        if (hasFile) {
            b.setNeutralButton("只删记录", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) {
                    sendDelete(t, false);
                    refresh();
                }
            });
        }
        b.setNegativeButton("取消", null).show();
    }

    private void sendDelete(DownloadEngine.Task t, boolean withFile) {
        startService(new Intent(this, DownloadService.class)
                .setAction(DownloadService.ACTION_DELETE)
                .putExtra(DownloadService.EXTRA_ID, t.id)
                .putExtra(DownloadService.EXTRA_FILE, withFile));
    }

    // ------------------------------------------------------------ 任务详情 / 更多操作
    public void onMore(final DownloadEngine.Task t) {
        final ArrayList<String> labels = new ArrayList<>();
        final ArrayList<Integer> acts = new ArrayList<>();
        labels.add("任务详情");
        acts.add(0);
        if (t.url != null && t.url.length() > 0) {
            labels.add("复制下载链接");
            acts.add(1);
        }
        boolean canToggle = "running".equals(t.status) || "preparing".equals(t.status)
                || "pending".equals(t.status) || "paused".equals(t.status)
                || "error".equals(t.status);
        if (canToggle) {
            if (t.queued) labels.add("取消排队");
            else if ("paused".equals(t.status)) labels.add("继续下载");
            else if ("error".equals(t.status)) labels.add("重试下载");
            else labels.add("暂停下载");
            acts.add(2);
        }
        if (t.queued || "pending".equals(t.status) || "paused".equals(t.status)
                || "error".equals(t.status)) {
            labels.add("优先下载（插到队首）");
            acts.add(3);
        }
        if (!"done".equals(t.status) && !"canceled".equals(t.status)) {
            labels.add("任务限速");
            acts.add(7);
        }
        if ("done".equals(t.status)) {
            labels.add(isMedia(t.filename) ? "播放文件" : "打开文件");
            acts.add(4);
        }
        if ("done".equals(t.status) || "error".equals(t.status) || "canceled".equals(t.status)) {
            labels.add("用原链接重新下载");
            acts.add(5);
        }
        labels.add("done".equals(t.status) || "canceled".equals(t.status) ? "删除任务" : "取消任务");
        acts.add(6);

        new AlertDialog.Builder(this)
                .setTitle("任务操作")
                .setItems(labels.toArray(new CharSequence[0]), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        int act = acts.get(which);
                        if (act == 0) showTaskDetail(t);
                        else if (act == 1) copyTaskUrl(t);
                        else if (act == 2) onToggle(t);
                        else if (act == 3) {
                            startService(new Intent(MainActivity.this, DownloadService.class)
                                    .setAction(DownloadService.ACTION_PRIORITIZE)
                                    .putExtra(DownloadService.EXTRA_ID, t.id));
                            setTip("已把「" + t.filename + "」插到队首");
                            refresh();
                        } else if (act == 4) onOpen(t);
                        else if (act == 5) {
                            addToQueue(t.url, t.referer, t.cookie);
                        } else if (act == 7) {
                            showTaskLimit(t);
                        } else if (act == 6) {
                            if ("done".equals(t.status) || "canceled".equals(t.status)) onDelete(t);
                            else onCancel(t);
                        }
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void copyTaskUrl(DownloadEngine.Task t) {
        if (t.url == null || t.url.length() == 0) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("download_url", t.url));
        toast("下载链接已复制");
    }

    /** 任务级限速：只影响这一条任务，和全局限速同时生效时取更小值。 */
    private void showTaskLimit(final DownloadEngine.Task t) {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setHint("KB/s，0 = 不限");
        input.setText(String.valueOf(Math.max(0, t.limit / 1024)));
        new AlertDialog.Builder(this)
                .setTitle("任务限速")
                .setMessage("只限制「" + t.filename + "」这一条任务；填 0 取消限速。运行中修改也会立即生效。")
                .setView(input)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        long kb = 0;
                        try {
                            kb = Long.parseLong(input.getText().toString().trim());
                        } catch (Exception ignored) {
                        }
                        if (kb < 0) kb = 0;
                        startService(new Intent(MainActivity.this, DownloadService.class)
                                .setAction(DownloadService.ACTION_LIMIT)
                                .putExtra(DownloadService.EXTRA_ID, t.id)
                                .putExtra(DownloadService.EXTRA_LIMIT_KB, kb));
                        t.limit = kb * 1024L;
                        setTip(kb <= 0 ? "已取消该任务限速"
                                : "已把该任务限速为 " + kb + " KB/s");
                        refresh();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showTaskDetail(DownloadEngine.Task t) {
        StringBuilder sb = new StringBuilder();
        sb.append("文件名\n").append(t.filename == null ? "—" : t.filename).append("\n\n");
        sb.append("状态\n").append(statusText(t));
        if (t.queued) {
            int p = DownloadService.queuePosition(t);
            sb.append(" · 队列第 ").append(p > 0 ? p : 1)
                    .append(" 位（并发上限 ").append(DownloadService.maxParallel()).append("）");
        }
        sb.append("\n\n");
        if (t.total > 0) {
            sb.append("大小\n").append(TaskAdapter.fmtSize(t.total)).append("（")
                    .append(TaskAdapter.fmtSize(t.downloaded)).append(" 已下载，")
                    .append(t.percent()).append("%）\n\n");
        } else if (t.downloaded > 0) {
            sb.append("大小\n已下载 ").append(TaskAdapter.fmtSize(t.downloaded)).append("，总量待确认\n\n");
        } else {
            sb.append("大小\n未知\n\n");
        }
        if ("running".equals(t.status)) {
            sb.append("速度\n").append(TaskAdapter.fmtSpeed(t.speed));
            String eta = TaskAdapter.fmtEta(t.total - t.downloaded, t.speed);
            if (eta.length() > 0) sb.append(" · ").append(eta);
            sb.append("\n\n");
        }
        if (t.limit > 0) {
            sb.append("任务限速\n").append(t.limit / 1024).append(" KB/s\n\n");
        }
        if (!t.segments.isEmpty()) {
            sb.append("连接\n");
            if (t.supportsRange) {
                sb.append(t.segmentsCount).append(" 段并发 · 活跃 ")
                        .append(t.activeSegments()).append(" 段");
            } else {
                sb.append("单流下载（服务器不支持分段）");
            }
            sb.append("\n\n");
        }
        sb.append("来源\n").append(t.host());
        if (t.url != null && t.url.length() > 0) {
            sb.append("\n").append(t.url);
        }
        sb.append("\n\n保存位置\n").append(whereText(t)).append("\n\n");
        sb.append("添加时间\n");
        if (t.createdAt > 0) sb.append(TaskAdapter.fmtWhen(t.createdAt));
        else sb.append("较早记录（未保存添加时间）");
        if (t.finishedAt > 0) {
            sb.append("\n\n完成时间\n").append(TaskAdapter.fmtWhen(t.finishedAt));
            if (t.createdAt > 0 && t.finishedAt > t.createdAt) {
                long sec = (t.finishedAt - t.createdAt) / 1000;
                sb.append("（用时 ").append(elapsedText(sec)).append("）");
            }
        }
        if (t.savedAt > 0) {
            sb.append("\n\n最近状态更新\n").append(TaskAdapter.fmtWhen(t.savedAt));
        }
        if (t.error != null && t.error.length() > 0) {
            sb.append("\n\n失败原因\n").append(t.error);
        }

        TextView tv = new TextView(this);
        tv.setText(sb.toString());
        tv.setTextSize(13);
        tv.setTextColor(getColor(R.color.text));
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(0, 1.25f);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad / 2, pad, pad / 2);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("任务详情")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .setNeutralButton("复制链接", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        copyTaskUrl(t);
                    }
                })
                .show();
    }

    private String whereText(DownloadEngine.Task t) {
        if ("done".equals(t.status)) {
            if (t.publicUri == null || t.publicUri.length() == 0) return "尚未发布到下载目录";
            if (t.publicUri.startsWith("cloudbox:")) {
                String rel = t.publicUri.substring("cloudbox:".length());
                return "云匣 · " + rel;
            }
            if (t.publicUri.startsWith("folder:")) {
                return "下载/疾风下载/" + t.publicUri.substring("folder:".length());
            }
            return "系统下载目录 / 疾风下载 / " + t.filename;
        }
        if (t.btMulti) return "完成后发布整个目录到「下载/疾风下载」";
        return "下载中临时文件；完成后自动保存到「下载/疾风下载」或云匣";
    }

    private static String elapsedText(long sec) {
        if (sec < 60) return Math.max(0, sec) + " 秒";
        long min = sec / 60;
        if (min < 60) return min + " 分 " + (sec % 60) + " 秒";
        long hour = min / 60;
        return hour + " 时 " + (min % 60) + " 分";
    }

    private String statusText(DownloadEngine.Task t) {
        if (t.queued) return "排队中";
        if ("done".equals(t.status)) return "已完成";
        if ("paused".equals(t.status)) return "已暂停";
        if ("error".equals(t.status)) return "出错";
        if ("canceled".equals(t.status)) return "已取消";
        if ("running".equals(t.status)) return "下载中";
        if ("preparing".equals(t.status)) return "解析中";
        return "等待开始";
    }

    private boolean playerOn() {
        if (!getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("playerOn", true)) return false;
        try {
            getPackageManager().getPackageInfo("com.jifeng.player", 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 云匣 1.2.0 起才有给播放器用的只读 Provider。 */
    private boolean cloudBoxPlayerReady() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager()
                    .getPackageInfo("com.yunxia.cloudbox", 0);
            return pi.versionCode >= 9;
        } catch (Exception e) {
            return false;
        }
    }

    private int playerCode() {
        try {
            return getPackageManager().getPackageInfo("com.jifeng.player", 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private boolean openCloudInPlayer(DownloadEngine.Task t, String rel) {
        try {
            // 多文件种子：目录结构交给播放器首页展示（1.4.0 起支持 dir）。
            if (t.btMulti) {
                if (playerCode() < 5) return false;
                Intent folder = new Intent(Intent.ACTION_MAIN);
                folder.setClassName("com.jifeng.player", "com.jifeng.player.MainActivity");
                folder.putExtra("dir", rel);
                folder.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(folder);
                return true;
            }
            if (!isMedia(t.filename)) return false;
            // 单文件：从播放器的公开首页进入，再由它内部拉起播放页。
            // 不能直接显式启动 PlayerActivity——它未导出，外部启动会被系统拒绝。
            if (playerCode() < 6) return false;
            Intent play = new Intent(Intent.ACTION_MAIN);
            play.setClassName("com.jifeng.player", "com.jifeng.player.MainActivity");
            play.putExtra("rel", rel);
            play.putExtra("title", t.filename);
            play.putExtra("autoplay", true);
            play.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(play);
            return true;
        } catch (Exception e) {
            toast("万能播放器启动失败，改用云匣打开");
            return false;
        }
    }

    public void onOpen(DownloadEngine.Task t) {
        // 正在下载的媒体：走本机 HTTP 边下边播。多段并行也能播，服务端按段拼字节流。
        if (!"done".equals(t.status) && isAsf(t.filename)) {
            toast("WMV/WMA 是微软 ASF 封装，不支持边下边播；下载完用其他播放器打开");
            return;
        }
        if (!"done".equals(t.status) && isMedia(t.filename)) {
            if (t.btMulti) {
                toast("多文件种子下载后是一个目录，不能边下边播；等下载完再打开");
                return;
            }
            if (t.total <= 0) {
                toast("这个任务还没拿到文件大小，等开始下载再试边下边播");
                return;
            }
            if ("running".equals(t.status) || "preparing".equals(t.status) || "paused".equals(t.status)) {
                try {
                    String streamUrl = LocalStreamServer.get().urlFor(t);
                    Intent p = new Intent(this, PlayerActivity.class)
                            .putExtra(PlayerActivity.EXTRA_URI, streamUrl)
                            .putExtra(PlayerActivity.EXTRA_NAME, t.filename + "（边下边播）")
                            .putExtra(PlayerActivity.EXTRA_MIME, mimeFor(t.filename));
                    startActivity(p);
                    toast("已开始边下边播，播到未下载区域会稍等");
                    return;
                } catch (Exception e) {
                    toast("本机播放服务启动失败：" + e.getClass().getSimpleName());
                    return;
                }
            }
        }
        if (!("done".equals(t.status))) {
            toast("任务还没下载完成");
            return;
        }
        if (t.publicUri == null || t.publicUri.length() == 0) {
            toast("文件还没保存到下载目录");
            return;
        }
        if (t.publicUri.startsWith("folder:")) {
            toast("已保存到「下载/疾风下载/" + t.publicUri.substring(7) + "」，用文件管理器查看");
            return;
        }
        if (t.publicUri.startsWith("cloudbox:")) {
            String rel = t.publicUri.substring("cloudbox:".length());
            if (playerOn() && cloudBoxPlayerReady() && openCloudInPlayer(t, rel)) return;
            toast("已存入云匣「" + rel + "」，正在打开云匣定位");
            if (t.btMulti) {
                openCloudBox(null, rel);
            } else {
                int cut = rel.lastIndexOf('/');
                String dir = cut > 0 ? rel.substring(0, cut) : "下载/疾风下载";
                openCloudBox(rel, dir);
            }
            return;
        }
        if (isAsf(t.filename)) {
            convertThenPlay(t);
            return;
        }
        if (isMedia(t.filename)) {
            Intent p = new Intent(this, PlayerActivity.class)
                    .putExtra(PlayerActivity.EXTRA_URI, t.publicUri)
                    .putExtra(PlayerActivity.EXTRA_NAME, t.filename)
                    .putExtra(PlayerActivity.EXTRA_MIME, mimeFor(t.filename));
            try {
                startActivity(p);
                return;
            } catch (Exception e) {
                toast("播放器启动失败，改用系统应用打开");
            }
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(Uri.parse(t.publicUri), mimeFor(t.filename));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) {
            toast("没有可以打开该文件的应用");
        }
    }

    /** WMV/WMA：用内置 ffmpeg 转成 MP4（mpeg4+aac）再进站内播放器。 */
    private void convertThenPlay(final DownloadEngine.Task t) {
        if (t.publicUri == null || t.publicUri.length() == 0) {
            toast("先把文件保存到下载目录再播放");
            return;
        }
        final android.app.ProgressDialog d = new android.app.ProgressDialog(this);
        d.setTitle("正在软解 WMV/WMA");
        d.setMessage("准备中…");
        d.setCancelable(false);
        d.show();
        Wmv.convert(this, t.publicUri, t.filename, new Wmv.Listener() {
            public void onProgress(String note) {
                d.setMessage(note);
            }
            public void onDone(android.net.Uri uri, String shown) {
                try {
                    d.dismiss();
                } catch (Exception ignored) {
                }
                Intent p = new Intent(MainActivity.this, PlayerActivity.class)
                        .putExtra(PlayerActivity.EXTRA_URI, uri.toString())
                        .putExtra(PlayerActivity.EXTRA_NAME, shown + "（已转码）")
                        .putExtra(PlayerActivity.EXTRA_MIME,
                                shown.toLowerCase().endsWith(".m4a") ? "audio/mp4" : "video/mp4");
                try {
                    startActivity(p);
                    toast("已转成 MP4 保存到 下载/疾风下载/转换");
                } catch (Exception e) {
                    toast("播放器启动失败：" + e.getClass().getSimpleName());
                }
            }
            public void onError(String msg) {
                try {
                    d.dismiss();
                } catch (Exception ignored) {
                }
                toast("软解失败：" + msg + "（改用外部播放器试试）");
                try {
                    Intent i = new Intent(Intent.ACTION_VIEW);
                    i.setDataAndType(android.net.Uri.parse(t.publicUri), mimeFor(t.filename));
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(i);
                } catch (Exception ignored) {
                }
            }
        });
    }

    /** 微软 ASF 封装（wmv/wma/asf）：系统解码器基本不支持。 */
    private boolean isAsf(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        return n.endsWith(".wmv") || n.endsWith(".wma") || n.endsWith(".asf");
    }

    /** 是否是可直接播放的音视频。 */
    private boolean isMedia(String name) {
        if (name == null) return false;
        String n = name.toLowerCase();
        String[] exts = {".mp4", ".mkv", ".mov", ".flv", ".webm", ".m4v", ".3gp", ".ts", ".avi",
                ".mp3", ".m4a", ".aac", ".flac", ".wav", ".ogg", ".opus",
                ".wmv", ".wma", ".asf"};
        for (String e : exts) if (n.endsWith(e)) return true;
        return false;
    }

    /** 按扩展名给 MIME，避免系统拿 octet-stream 找不到应用。 */
    private String mimeFor(String name) {
        if (name == null) return "application/octet-stream";
        String n = name.toLowerCase();
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".flv")) return "video/x-flv";
        if (n.endsWith(".3gp")) return "video/3gpp";
        if (n.endsWith(".ts")) return "video/mp2t";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        if (n.endsWith(".wmv")) return "video/x-ms-wmv";
        if (n.endsWith(".wma")) return "audio/x-ms-wma";
        if (n.endsWith(".asf")) return "video/x-ms-asf";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a") || n.endsWith(".aac")) return "audio/mp4";
        if (n.endsWith(".flac")) return "audio/flac";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".ogg") || n.endsWith(".opus")) return "audio/ogg";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (n.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    // ------------------------------------------------------------ 多选批量操作
    public void onSelectionChanged(int count) {
        if (count > 0) {
            selBar.setVisibility(View.VISIBLE);
            selCount.setText(getString(R.string.sel_title, count));
            if (btnSelectAll != null) {
                btnSelectAll.setText(adapter.isAllSelected() ? "取消全选" : "全选");
            }
        } else {
            selBar.setVisibility(View.GONE);
            if (btnSelectAll != null) btnSelectAll.setText("全选");
        }
    }

    private void retryAllFailed() {
        if (errorCount <= 0) {
            toast("没有可重试的失败任务");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("重试全部失败")
                .setMessage("将重新解析并入队 " + errorCount + " 个失败任务，已下载的分段会尽量续传。")
                .setPositiveButton("全部重试", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        startService(new Intent(MainActivity.this, DownloadService.class)
                                .setAction(DownloadService.ACTION_RETRY_FAILED));
                        setTip("正在重试 " + errorCount + " 个失败任务…");
                        refresh();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    public void onBatchPause(List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        Intent i = new Intent(this, DownloadService.class)
                .setAction(DownloadService.ACTION_BATCH_PAUSE)
                .putStringArrayListExtra(DownloadService.EXTRA_IDS, new ArrayList<>(ids));
        startService(i);
        adapter.clearSelection();
        selBar.setVisibility(View.GONE);
        refresh();
    }

    public void onBatchResume(List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        int resumable = 0;
        for (DownloadEngine.Task t : DownloadService.snapshot()) {
            if (t.id != null && ids.contains(t.id)
                    && ("paused".equals(t.status) || "error".equals(t.status))) resumable++;
        }
        if (resumable == 0) {
            toast("选中的任务里没有可继续或可重试的任务");
            return;
        }
        Intent i = new Intent(this, DownloadService.class)
                .setAction(DownloadService.ACTION_BATCH_RESUME)
                .putStringArrayListExtra(DownloadService.EXTRA_IDS, new ArrayList<>(ids));
        startService(i);
        adapter.clearSelection();
        selBar.setVisibility(View.GONE);
        setTip("已提交 " + resumable + " 个任务继续下载");
        refresh();
    }

    public void onBatchDelete(final List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        new AlertDialog.Builder(this)
                .setTitle("批量删除")
                .setMessage("删除选中的 " + ids.size() + " 个任务及其已下载文件？")
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        Intent i = new Intent(MainActivity.this, DownloadService.class)
                                .setAction(DownloadService.ACTION_BATCH_DELETE)
                                .putStringArrayListExtra(DownloadService.EXTRA_IDS, new ArrayList<>(ids))
                                .putExtra(DownloadService.EXTRA_FILE, true);
                        startService(i);
                        adapter.clearSelection();
                        selBar.setVisibility(View.GONE);
                        refresh();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ 权限
    private void askPermissions() {
        if (askedOnce) return;
        askedOnce = true;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 10);
        }
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 11);
        }
    }

    private void askNotification() {
        askPermissions();
    }
}
