package com.jifeng.download;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * Android 侧 m3u8 后处理：TS 分片拼接完成后，用系统 MediaExtractor + MediaMuxer
 * 转封装成标准 MP4（不自己写 TS demuxer）。fMP4 分片在下载器里已直接拼接为 .mp4，
 * 不需要走这里。
 *
 * 两个大文件关键点：
 *  - 4K 关键帧可能超过 1 MB，样本缓冲要从 2 MB 起按需涨到 32 MB，不能读半帧就停；
 *  - HLS 分片若各自从 PTS 0 开始，MediaMuxer 的 mvhd 时长只会剩最后几秒；
 *    这里把时间戳连续化，并去掉首帧的大偏移，保证长视频总时长正确。
 *
 * 转封装失败时返回 null，调用方保留原始 .ts 文件作为兜底，不假装成功。
 */
public final class AndroidM3u8Post {

    private static final int BUF_START = 32 * 1024 * 1024;
    private static final int BUF_MAX = 64 * 1024 * 1024;
    private static final long DISCONTINUITY_US = 2_000_000L;

    private AndroidM3u8Post() {
    }

    /**
     * @param ts  拼接好的 TS 文件
     * @param mp4 目标 MP4 文件
     * @return 成功返回 mp4 文件；失败返回 null（临时 mp4 已清理）
     */
    public static File remuxTsToMp4(File ts, File mp4) {
        if (ts == null || !ts.exists() || ts.length() == 0) return null;
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(ts.getAbsolutePath());
            int trackCount = extractor.getTrackCount();
            if (trackCount == 0) return null;

            muxer = new MediaMuxer(mp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int[] trackMap = new int[trackCount];
            for (int i = 0; i < trackCount; i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                trackMap[i] = muxer.addTrack(fmt);
            }
            muxer.start();

            ByteBuffer buf = ByteBuffer.allocateDirect(BUF_START);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (int i = 0; i < trackCount; i++) {
                extractor.selectTrack(i);
            }

            // 首帧时间戳可能不是 0（HLS 常从 10 秒甚至整点 PTS 起）；
            // 直接写进去会让 mvhd 时长把首帧偏移也算上，这里统一平移到 0。
            long firstPts = -1;
            long lastPts = -1;
            long shift = 0;
            while (true) {
                buf.clear();
                int size;
                try {
                    size = extractor.readSampleData(buf, 0);
                } catch (IllegalArgumentException tooSmall) {
                    if (buf.capacity() < BUF_MAX) {
                        buf = grow(buf);
                        continue;
                    }
                    throw tooSmall;
                }
                if (size < 0) {
                    // 分辨是文件读完，还是当前样本比缓冲区大：后者 getSampleTime() 仍 >= 0。
                    if (extractor.getSampleTime() >= 0) {
                        if (buf.capacity() < BUF_MAX) {
                            buf = grow(buf);
                            continue;
                        }
                        throw new IllegalStateException("m3u8 sample exceeds " + BUF_MAX + " bytes");
                    }
                    break;
                }
                int track = extractor.getSampleTrackIndex();
                if (track < 0 || track >= trackCount) {
                    extractor.advance();
                    continue;
                }
                long raw = extractor.getSampleTime();
                if (raw < 0) {
                    extractor.advance();
                    continue;
                }
                if (firstPts < 0) firstPts = raw;
                long pts = raw - firstPts + shift;
                if (pts < 0) pts = 0;
                // 分片 PTS 回到 0：把整段平移到上一帧之后，输出时间轴保持连续。
                if (lastPts >= 0 && pts < lastPts - DISCONTINUITY_US) {
                    shift += lastPts - pts;
                    pts = lastPts;
                }
                info.offset = 0;
                info.size = size;
                info.presentationTimeUs = pts;
                info.flags = extractor.getSampleFlags();
                muxer.writeSampleData(trackMap[track], buf, info);
                if (pts > lastPts) lastPts = pts;
                extractor.advance();
            }
            muxer.stop();
            return mp4;
        } catch (Exception e) {
            android.util.Log.e("jifeng.m3u8", "remux failed: " + e.getClass().getSimpleName()
                    + " " + e.getMessage());
            if (mp4.exists()) mp4.delete();
            return null;
        } finally {
            try {
                extractor.release();
            } catch (Exception ignored) {
            }
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static ByteBuffer grow(ByteBuffer old) {
        int cap = Math.min(BUF_MAX, Math.max(BUF_START, old.capacity() * 2));
        ByteBuffer n = ByteBuffer.allocateDirect(cap);
        return n;
    }
}
