package com.jifeng.download;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.StatFs;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 三端分析报告的下载端：任务、云匣媒体、存储合在一页。全部本地统计，不上传。
 */
public class ReportActivity extends Activity {

    private LinearLayout body;
    private ProgressBar loading;
    private TextView loadingText;
    private TextView refresh;
    private String cloudError = "";
    private int bg, panel, panel2, line, text, dim, teal, red, amber;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        bg = getColor(R.color.bg);
        panel = getColor(R.color.panel);
        panel2 = getColor(R.color.panel2);
        line = getColor(R.color.line);
        text = getColor(R.color.text);
        dim = getColor(R.color.dim);
        teal = getColor(R.color.teal_light);
        red = getColor(R.color.red);
        amber = getColor(R.color.amber);

        Window w = getWindow();
        w.setStatusBarColor(bg);
        w.setNavigationBarColor(bg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);
        root.setFitsSystemWindows(true);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(10), dp(14), dp(8));
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(28);
        back.setTextColor(text);
        back.setGravity(Gravity.CENTER);
        back.setClickable(true);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        header.addView(back, new LinearLayout.LayoutParams(dp(38), dp(46)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("分析报告");
        title.setTextSize(20);
        title.setTextColor(text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        TextView sub = new TextView(this);
        sub.setText("任务 · 媒体 · 存储 · 本地生成");
        sub.setTextSize(10.5f);
        sub.setTextColor(dim);
        titleCol.addView(title);
        titleCol.addView(sub);
        header.addView(titleCol, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        refresh = miniButton("刷新");
        refresh.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startBuild(); }
        });
        header.addView(refresh, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(bg);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(4), dp(14), dp(28));
        scroll.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        startBuild();
    }

    private void startBuild() {
        if (refresh != null) refresh.setEnabled(false);
        body.removeAllViews();
        LinearLayout loadingBox = new LinearLayout(this);
        loadingBox.setOrientation(LinearLayout.VERTICAL);
        loadingBox.setGravity(Gravity.CENTER);
        loadingBox.setPadding(0, dp(70), 0, dp(30));
        loading = new ProgressBar(this);
        loading.setIndeterminateTintList(ColorStateList.valueOf(teal));
        loadingBox.addView(loading, new LinearLayout.LayoutParams(dp(40), dp(40)));
        loadingText = new TextView(this);
        loadingText.setText("正在扫描任务、媒体和存储…");
        loadingText.setTextColor(dim);
        loadingText.setTextSize(12);
        loadingText.setGravity(Gravity.CENTER);
        loadingText.setPadding(0, dp(12), 0, 0);
        loadingBox.addView(loadingText);
        body.addView(loadingBox);

        new Thread(new Runnable() {
            public void run() {
                final Data d;
                try {
                    d = collect();
                } catch (Throwable e) {
                    final String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    runOnUiThread(new Runnable() {
                        public void run() { renderError(msg); }
                    });
                    return;
                }
                runOnUiThread(new Runnable() {
                    public void run() { render(d); }
                });
            }
        }, "report-scan").start();
    }

    private Data collect() {
        Data d = new Data();
        List<DownloadEngine.Task> tasks = DownloadService.historySnapshot(this);
        int total = tasks == null ? 0 : tasks.size();
        int done = 0, error = 0, active = 0, canceled = 0;
        long bytes = 0, activeBytes = 0;
        int m3u8 = 0, bt = 0, http = 0;
        Map<String, Integer> errors = new HashMap<>();
        long speedSum = 0;
        int speedCount = 0;
        if (tasks != null) {
            for (DownloadEngine.Task t : tasks) {
                if (t == null) continue;
                if ("done".equals(t.status)) done++;
                else if ("error".equals(t.status)) {
                    error++;
                    String e = t.error == null ? "" : t.error.trim();
                    if (!e.isEmpty()) {
                        e = e.length() > 36 ? e.substring(0, 36) : e;
                        errors.put(e, (errors.get(e) == null ? 0 : errors.get(e)) + 1);
                    }
                } else if ("canceled".equals(t.status)) canceled++;
                else active++;
                long n = t.total > 0 ? t.total : t.downloaded;
                if (n > 0) bytes += n;
                if ("done".equals(t.status)) {
                    if (t.finishedAt > 0 && t.createdAt > 0 && t.finishedAt > t.createdAt && t.downloaded > 0) {
                        speedSum += t.downloaded * 1000L / (t.finishedAt - t.createdAt);
                        speedCount++;
                    }
                } else {
                    activeBytes += Math.max(0, t.downloaded);
                }
                if ("m3u8".equals(t.kind)) m3u8++;
                else if ("bt".equals(t.kind)) bt++;
                else http++;
            }
        }
        int judged = done + error;
        d.successPercent = judged > 0 ? (int) Math.round(done * 100.0 / judged) : 0;
        d.heroLabel = "任务完成情况";
        d.heroValue = judged > 0 ? d.successPercent + "% 成功" : "还没有任务";
        d.heroSub = total + " 个任务 · 完成 " + done + " · 失败 " + error
                + (active > 0 ? " · 进行中 " + active : "");

        d.taskRows.add(new String[]{"任务总数", total + " 个"});
        d.taskRows.add(new String[]{"已完成 / 失败 / 取消", done + " / " + error + " / " + canceled});
        d.taskRows.add(new String[]{"进行中", active + " 个"});
        d.taskRows.add(new String[]{"下载总量", formatSize(bytes) + (activeBytes > 0 ? "（进行中 " + formatSize(activeBytes) + "）" : "")});
        d.taskRows.add(new String[]{"平均下载速度", speedCount > 0 ? formatSize((long) (speedSum / speedCount)) + "/s" : "样本不足"});
        d.taskRows.add(new String[]{"协议分布", "HTTP " + http + " · m3u8 " + m3u8 + " · BT " + bt});
        String topError = null;
        int topErrorN = 0;
        for (Map.Entry<String, Integer> e : errors.entrySet()) {
            if (e.getValue() > topErrorN) {
                topErrorN = e.getValue();
                topError = e.getKey();
            }
        }
        if (topError != null) {
            d.taskRows.add(new String[]{"最常见失败原因", topN(topErrorN) + " 次 · " + topError});
        }

        List<CloudFile> cloud = queryCloudFiles();
        d.cloudReadable = cloud != null;
        d.cloudError = cloudError;
        d.cloudFileCount = cloud == null ? 0 : cloud.size();
        long cloudSize = 0;
        List<CloudFile> mediaFiles = new ArrayList<>();
        List<CloudFile> allCloud = cloud == null ? new ArrayList<CloudFile>() : cloud;
        for (CloudFile f : allCloud) {
            cloudSize += Math.max(0, f.size);
            if (isMedia(f)) mediaFiles.add(f);
        }
        d.cloudSize = cloudSize;
        d.localSize = dirSize(downloadDir());

        int videoCount = 0, audioCount = 0;
        for (CloudFile f : mediaFiles) {
            if (isVideo(f)) videoCount++;
            else if (isAudio(f)) audioCount++;
        }
        int probeLimit = 60;
        int probeCount = Math.min(probeLimit, mediaFiles.size());
        List<Media> medias = new ArrayList<>();
        List<CloudFile> probeSource = mediaFiles;
        if (!probeSource.isEmpty()) {
            for (int i = 0; i < probeCount; i++) {
                CloudFile f = probeSource.get(i);
                Media m = probeCloud(f);
                if (m != null) medias.add(m);
            }
        } else {
            // 云匣不可读时，退回扫描下载器自己的成品残留。
            List<File> local = localMediaFiles();
            probeSource = new ArrayList<>();
            for (File f : local) {
                CloudFile cf = new CloudFile();
                cf.name = f.getName();
                cf.rel = f.getAbsolutePath();
                cf.size = f.length();
                cf.local = true;
                cf.ext = extOf(f.getName());
                probeSource.add(cf);
            }
            probeCount = Math.min(probeLimit, probeSource.size());
            for (int i = 0; i < probeCount; i++) {
                Media m = probeCloud(probeSource.get(i));
                if (m != null) medias.add(m);
            }
            for (CloudFile f : probeSource) {
                if (isVideo(f)) videoCount++;
                else if (isAudio(f)) audioCount++;
            }
        }

        long totalDuration = 0;
        long timedBytes = 0;
        long bitrateSum = 0;
        int bitrateN = 0;
        int unknownDuration = 0;
        int uhd = 0, fhd = 0, hd = 0, sd = 0;
        Map<String, Integer> codecs = new HashMap<>();
        for (Media m : medias) {
            if (m.durationMs <= 0) {
                unknownDuration++;
            } else {
                totalDuration += m.durationMs;
                timedBytes += Math.max(0, m.size);
            }
            if (m.bitrate > 0) {
                bitrateSum += m.bitrate;
                bitrateN++;
            }
            if (m.width > 0 && m.height > 0) {
                int shortSide = Math.min(m.width, m.height);
                if (shortSide >= 2000) uhd++;
                else if (shortSide >= 1000) fhd++;
                else if (shortSide >= 700) hd++;
                else sd++;
            }
            String codec = friendlyCodec(m.mime);
            codecs.put(codec, (codecs.get(codec) == null ? 0 : codecs.get(codec)) + 1);
        }

        String avgBitrate = "未知";
        if (timedBytes > 0 && totalDuration > 0) {
            // 按总大小 / 总时长算加权码率，避免个别高码率文件把平均值拉高。
            avgBitrate = formatBitrate(timedBytes * 8L * 1000L / totalDuration);
        } else if (bitrateN > 0) {
            avgBitrate = formatBitrate(bitrateSum / bitrateN) + "（近似）";
        }

        d.mediaRows.add(new String[]{"媒体文件", "视频 " + videoCount + " 个 · 音频 " + audioCount + " 个"});
        d.mediaRows.add(new String[]{"已读取媒体", medias.size() + " / " + probeSource.size()
                + (probeSource.size() > probeLimit ? "（最多前 " + probeLimit + " 个）" : "")});
        d.mediaRows.add(new String[]{"视频总时长", totalDuration > 0 ? formatDuration(totalDuration) : "读不到"});
        d.mediaRows.add(new String[]{"平均码率", avgBitrate});
        d.mediaRows.add(new String[]{"分辨率", "4K " + uhd + " · 1080P " + fhd + " · 720P " + hd + " · 其他 " + sd});
        String codecText = topKeys(codecs, 3);
        d.mediaRows.add(new String[]{"编码", codecText.isEmpty() ? "未知" : codecText});
        if (unknownDuration > 0) {
            d.mediaRows.add(new String[]{"读不到时长", unknownDuration + " 个（可能是旧 TS 或转封装失败）"});
        }
        if (!d.cloudReadable) {
            String why = d.cloudError == null || d.cloudError.isEmpty() ? "云匣读取失败" : d.cloudError;
            d.mediaRows.add(new String[]{"云匣", why + "，只统计下载器残留"});
        }

        File dir = downloadDir();
        long totalSpace = 0, freeSpace = 0;
        try {
            StatFs sf = new StatFs(dir.getAbsolutePath());
            totalSpace = sf.getTotalBytes();
            freeSpace = sf.getAvailableBytes();
        } catch (Exception ignored) {}
        long used = totalSpace - freeSpace;
        int usedPct = totalSpace > 0 ? (int) (used * 100 / totalSpace) : 0;
        d.storageRows.add(new String[]{"云匣文件", d.cloudReadable ? d.cloudFileCount + " 个 · " + formatSize(cloudSize) : "读取失败"});
        d.storageRows.add(new String[]{"下载器残留", formatSize(d.localSize)});
        d.storageRows.add(new String[]{"设备空间", formatSize(used) + " / " + formatSize(totalSpace) + "（" + usedPct + "%）"});
        d.storageRows.add(new String[]{"剩余空间", formatSize(freeSpace)});
        d.usedPercent = usedPct;

        List<CloudFile> largest = new ArrayList<>(allCloud);
        Collections.sort(largest, new java.util.Comparator<CloudFile>() {
            public int compare(CloudFile a, CloudFile b) { return Long.compare(b.size, a.size); }
        });
        if (!largest.isEmpty()) {
            CloudFile f = largest.get(0);
            d.storageRows.add(new String[]{"最大文件", f.name + " · " + formatSize(f.size)});
        }
        Map<Long, Integer> sizes = new HashMap<>();
        for (CloudFile f : allCloud) {
            if (f.size > 0) sizes.put(f.size, (sizes.get(f.size) == null ? 0 : sizes.get(f.size)) + 1);
        }
        int dupGroups = 0;
        long dupWaste = 0;
        for (Map.Entry<Long, Integer> e : sizes.entrySet()) {
            if (e.getValue() > 1) {
                dupGroups++;
                dupWaste += e.getKey() * (e.getValue() - 1);
            }
        }
        if (dupGroups > 0) {
            d.storageRows.add(new String[]{"疑似重复", dupGroups + " 组同尺寸 · 最多 " + formatSize(dupWaste)});
        }

        if (error > 0) {
            d.tips.add("有 " + error + " 个任务失败" + (topError == null ? "" : "，最常见是「" + topError + "」") + "。先检查链接是否需要登录或已失效。");
        }
        if (!d.cloudReadable) {
            String why = d.cloudError == null || d.cloudError.isEmpty() ? "云匣读取失败" : d.cloudError;
            d.tips.add("云匣读取失败（" + why + "），无法判断云匣里是否有视频；当前只分析下载器残留。检查云匣是否安装并被系统启用，或升级云匣后刷新。");
        } else if (mediaFiles.isEmpty()) {
            d.tips.add("云匣里还没有可分析的视频。已下好的旧文件如果显示 0:00，需要重新下载，3.37 才会重新转封装。");
        }
        if (unknownDuration > 0) {
            d.tips.add(unknownDuration + " 个视频读不到时长，优先怀疑旧 TS 或旧的转封装成品；重新下载会走 ffmpeg。");
        }
        if (totalDuration > 0 && medias.size() > 0) {
            long longVideos = 0;
            for (Media m : medias) if (m.durationMs >= 3600_000L) longVideos++;
            if (longVideos > 0) d.tips.add(longVideos + " 个视频超过 1 小时，播放器已按 H:MM:SS 显示。");
        }
        if (totalSpace > 0 && freeSpace * 100 / totalSpace < 10) {
            d.tips.add("设备剩余空间不足 10%，继续下载前建议先清理云匣或下载器残留。");
        }
        if (dupGroups > 0) {
            d.tips.add("检测到 " + dupGroups + " 组同尺寸文件，最多可释放 " + formatSize(dupWaste) + "；这是按大小估算，未做内容校验。");
        }
        if (d.tips.isEmpty()) {
            d.tips.add("未发现明显异常。新的下载完成后点右上角刷新，报告会重新扫描。");
        }
        d.stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
        return d;
    }

    private void render(Data d) {
        if (isFinishing()) return;
        if (refresh != null) refresh.setEnabled(true);
        body.removeAllViews();

        TextView title = new TextView(this);
        title.setText("一页看清下载、文件和空间");
        title.setTextSize(22);
        title.setTextColor(text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        body.addView(title, topMargin(14));
        TextView stamp = new TextView(this);
        stamp.setText("本地生成 · " + d.stamp + " · 不会上传");
        stamp.setTextSize(10.5f);
        stamp.setTextColor(dim);
        body.addView(stamp, topMargin(4));

        LinearLayout hero = card(panel2);
        TextView heroLabel = new TextView(this);
        heroLabel.setText(d.heroLabel);
        heroLabel.setTextSize(11);
        heroLabel.setTextColor(dim);
        hero.addView(heroLabel);
        TextView heroValue = new TextView(this);
        heroValue.setText(d.heroValue);
        heroValue.setTextSize(26);
        heroValue.setTextColor(teal);
        heroValue.setTypeface(Typeface.DEFAULT_BOLD);
        hero.addView(heroValue, topMargin(4));
        TextView heroSub = new TextView(this);
        heroSub.setText(d.heroSub);
        heroSub.setTextSize(11.5f);
        heroSub.setTextColor(text);
        hero.addView(heroSub, topMargin(4));
        if (d.successPercent > 0) {
            ProgressBar bar = progress(d.successPercent);
            hero.addView(bar, barLp(10));
        }
        body.addView(hero, topMargin(12));

        section("任务与下载");
        cardRows(d.taskRows, null);

        section("媒体文件");
        cardRows(d.mediaRows, null);

        section("存储空间");
        cardRows(d.storageRows, d.usedPercent);

        section("建议");
        LinearLayout tipCard = card(panel);
        for (String s : d.tips) {
            TextView tv = new TextView(this);
            tv.setText("· " + s);
            tv.setTextSize(12);
            tv.setTextColor(dim);
            tv.setLineSpacing(dp(4), 1);
            tipCard.addView(tv, topMargin(6));
        }
        body.addView(tipCard, topMargin(10));

        TextView footer = new TextView(this);
        footer.setText("数据来自本机任务记录、云匣读取入口和存储统计；报告只展示，不导出、不上传。");
        footer.setTextSize(10.5f);
        footer.setTextColor(getColor(R.color.dim2));
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, dp(18), 0, 0);
        body.addView(footer);
    }

    private void renderError(String msg) {
        if (isFinishing()) return;
        if (refresh != null) refresh.setEnabled(true);
        body.removeAllViews();
        LinearLayout c = card(panel);
        TextView t = new TextView(this);
        t.setText("报告生成失败");
        t.setTextSize(18);
        t.setTextColor(red);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        c.addView(t);
        TextView s = new TextView(this);
        s.setText(msg == null ? "未知错误" : msg);
        s.setTextSize(12);
        s.setTextColor(dim);
        s.setPadding(0, dp(8), 0, 0);
        c.addView(s);
        TextView again = miniButton("重新生成");
        again.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startBuild(); }
        });
        c.addView(again, topMargin(12));
        body.addView(c, topMargin(18));
    }

    private LinearLayout card(int color) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(14), dp(13), dp(14), dp(13));
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(16));
        g.setStroke(dp(1), line);
        c.setBackground(g);
        return c;
    }

    private void cardRows(List<String[]> rows, Integer barPercent) {
        LinearLayout c = card(panel);
        if (rows == null || rows.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无数据");
            empty.setTextSize(12);
            empty.setTextColor(dim);
            c.addView(empty);
        } else {
            for (int i = 0; i < rows.size(); i++) {
                String[] r = rows.get(i);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                TextView k = new TextView(this);
                k.setText(r[0]);
                k.setTextSize(12);
                k.setTextColor(dim);
                row.addView(k, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                TextView v = new TextView(this);
                v.setText(r[1]);
                v.setTextSize(12);
                v.setTextColor(text);
                v.setGravity(Gravity.END);
                v.setMaxLines(3);
                row.addView(v, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                c.addView(row, topMargin(i == 0 ? 0 : 8));
            }
        }
        if (barPercent != null && barPercent > 0) {
            ProgressBar bar = progress(barPercent);
            c.addView(bar, barLp(12));
            TextView p = new TextView(this);
            p.setText("设备已用 " + barPercent + "%");
            p.setTextSize(10.5f);
            p.setTextColor(getColor(R.color.dim2));
            c.addView(p, topMargin(5));
        }
        body.addView(c, topMargin(8));
    }

    private void section(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14);
        t.setTextColor(teal);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        body.addView(t, topMargin(18));
    }

    private TextView miniButton(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(12);
        t.setTextColor(text);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(10), 0, dp(10), 0);
        t.setClickable(true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(panel2);
        g.setCornerRadius(dp(14));
        g.setStroke(dp(1), line);
        t.setBackground(g);
        return t;
    }

    private ProgressBar progress(int pct) {
        ProgressBar p = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        p.setMax(100);
        p.setProgress(Math.max(0, Math.min(100, pct)));
        p.setProgressTintList(ColorStateList.valueOf(teal));
        p.setBackgroundTintList(ColorStateList.valueOf(line));
        return p;
    }

    private LinearLayout.LayoutParams topMargin(int dp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dp);
        return lp;
    }

    private LinearLayout.LayoutParams barLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(5));
        lp.topMargin = dp(topDp);
        return lp;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private String topN(int n) { return n <= 1 ? "1" : String.valueOf(n); }

    private File downloadDir() {
        File dir = getExternalFilesDir("downloads");
        if (dir == null) dir = new File(getFilesDir(), "downloads");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private long dirSize(File dir) {
        if (dir == null || !dir.exists()) return 0;
        long n = 0;
        File[] kids = dir.listFiles();
        if (kids != null) for (File f : kids) if (f.isFile()) n += f.length();
        return n;
    }

    private List<File> localMediaFiles() {
        List<File> out = new ArrayList<>();
        File[] files = downloadDir().listFiles();
        if (files == null) return out;
        for (File f : files) {
            if (!f.isFile()) continue;
            String n = f.getName().toLowerCase(Locale.US);
            if (n.endsWith(".jfstate") || n.endsWith(".part") || n.endsWith(".tmp")) continue;
            String ext = extOf(n);
            if (ext.equals("mp4") || ext.equals("mkv") || ext.equals("mov") || ext.equals("webm")
                    || ext.equals("ts") || ext.equals("m4v") || ext.equals("avi")) out.add(f);
        }
        return out;
    }

    private List<CloudFile> queryCloudFiles() {
        cloudError = "";
        List<CloudFile> out = new ArrayList<>();
        Cursor c = null;
        try {
            ContentResolver cr = getContentResolver();
            Uri uri = Uri.parse("content://com.yunxia.cloudbox.player/list?rel=&recursive=1");
            c = cr.query(uri, null, null, null, null);
            if (c == null) {
                cloudError = "云匣没有返回数据";
                return null;
            }
            int iName = c.getColumnIndex("name");
            int iRel = c.getColumnIndex("rel");
            int iDir = c.getColumnIndex("is_dir");
            int iSize = c.getColumnIndex("size");
            int iExt = c.getColumnIndex("ext");
            int iCat = c.getColumnIndex("cat");
            while (c.moveToNext()) {
                if (iDir >= 0 && c.getInt(iDir) == 1) continue;
                CloudFile f = new CloudFile();
                f.name = iName >= 0 ? c.getString(iName) : "";
                f.rel = iRel >= 0 ? c.getString(iRel) : "";
                f.size = iSize >= 0 ? c.getLong(iSize) : 0;
                f.ext = iExt >= 0 ? c.getString(iExt) : extOf(f.name);
                f.cat = iCat >= 0 ? c.getString(iCat) : "";
                if (f.rel != null && !f.rel.isEmpty()) out.add(f);
            }
        } catch (Throwable e) {
            cloudError = cloudErrorText(e);
            return null;
        } finally {
            if (c != null) c.close();
        }
        return out;
    }

    private String cloudErrorText(Throwable e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (e instanceof SecurityException || msg.contains("Permission")) return "云匣拒绝读取";
        if (e instanceof IllegalArgumentException
                || msg.contains("Unknown URL") || msg.contains("provider")) {
            return "云匣未安装或读取接口不可用";
        }
        return "云匣读取异常（" + e.getClass().getSimpleName() + "）";
    }

    private Media probeCloud(CloudFile f) {
        MediaMetadataRetriever mm = new MediaMetadataRetriever();
        try {
            if (f.local) mm.setDataSource(f.rel);
            else {
                Uri u = new Uri.Builder().scheme("content").authority("com.yunxia.cloudbox.player")
                        .path("file").appendQueryParameter("rel", f.rel).build();
                mm.setDataSource(this, u);
            }
            Media m = new Media();
            m.name = f.name;
            m.size = f.size;
            m.mime = mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
            m.durationMs = parseLong(mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            m.width = (int) parseLong(mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            m.height = (int) parseLong(mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            m.bitrate = parseLong(mm.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE));
            return m;
        } catch (Throwable e) {
            return null;
        } finally {
            try { mm.release(); } catch (Throwable ignored) {}
        }
    }

    private long parseLong(String s) {
        if (s == null || s.length() == 0) return 0;
        try { return Long.parseLong(s); } catch (Exception e) { return 0; }
    }

    private boolean isMedia(CloudFile f) {
        return isVideo(f) || isAudio(f);
    }

    private boolean isVideo(CloudFile f) {
        String e = f.ext == null ? "" : f.ext.toLowerCase(Locale.US);
        return e.equals("mp4") || e.equals("mkv") || e.equals("mov") || e.equals("webm")
                || e.equals("ts") || e.equals("m4v") || e.equals("avi") || e.equals("flv")
                || (f.cat != null && f.cat.contains("video"));
    }

    private boolean isAudio(CloudFile f) {
        String e = f.ext == null ? "" : f.ext.toLowerCase(Locale.US);
        return e.equals("mp3") || e.equals("m4a") || e.equals("aac") || e.equals("flac")
                || e.equals("wav") || e.equals("ogg") || e.equals("opus") || e.equals("amr")
                || (f.cat != null && f.cat.contains("audio"));
    }

    private String extOf(String name) {
        if (name == null) return "";
        int i = name.lastIndexOf('.');
        return i >= 0 ? name.substring(i + 1).toLowerCase(Locale.US) : "";
    }

    private String friendlyCodec(String mime) {
        if (mime == null) return "未知";
        String s = mime.toLowerCase(Locale.US);
        if (s.contains("avc") || s.contains("h264")) return "H.264";
        if (s.contains("hevc") || s.contains("h265")) return "H.265";
        if (s.contains("av01")) return "AV1";
        if (s.contains("vp9")) return "VP9";
        if (s.contains("vp8")) return "VP8";
        if (s.contains("mpeg")) return "MPEG";
        if (s.contains("audio")) return "音频";
        return s.replace("video/", "").replace("audio/", "");
    }

    private String topKeys(Map<String, Integer> map, int n) {
        List<Map.Entry<String, Integer>> list = new ArrayList<>(map.entrySet());
        Collections.sort(list, new java.util.Comparator<Map.Entry<String, Integer>>() {
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue(), a.getValue());
            }
        });
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size() && i < n; i++) {
            if (i > 0) sb.append(" · ");
            sb.append(list.get(i).getKey()).append(" ").append(list.get(i).getValue());
        }
        return sb.toString();
    }

    private String formatSize(long n) {
        if (n <= 0) return "0 B";
        double kb = n / 1024.0;
        if (kb < 1024) return String.format(Locale.US, kb < 10 ? "%.1f KB" : "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, mb < 100 ? "%.1f MB" : "%.0f MB", mb);
        double gb = mb / 1024.0;
        return String.format(Locale.US, gb < 100 ? "%.2f GB" : "%.1f GB", gb);
    }

    private String formatBitrate(long n) {
        if (n <= 0) return "未知";
        if (n < 1000) return n + " bps";
        if (n < 1000_000) return String.format(Locale.US, "%.0f kbps", n / 1000.0);
        return String.format(Locale.US, "%.1f Mbps", n / 1000_000.0);
    }

    private String formatDuration(long ms) {
        if (ms <= 0) return "0:00";
        long s = ms / 1000;
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
                : String.format(Locale.US, "%d:%02d", m, sec);
    }

    private static class Data {
        int successPercent;
        int usedPercent;
        String heroLabel = "";
        String heroValue = "";
        String heroSub = "";
        String stamp = "";
        boolean cloudReadable;
        String cloudError;
        int cloudFileCount;
        long cloudSize;
        long localSize;
        List<String[]> taskRows = new ArrayList<>();
        List<String[]> mediaRows = new ArrayList<>();
        List<String[]> storageRows = new ArrayList<>();
        List<String> tips = new ArrayList<>();
    }

    private static class CloudFile {
        String name;
        String rel;
        String ext;
        String cat;
        long size;
        boolean local;
    }

    private static class Media {
        String name;
        String mime;
        long size;
        long durationMs;
        long bitrate;
        int width;
        int height;
    }
}
