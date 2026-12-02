# 疾风下载 Jifeng Download

一个从零手写的双端下载器：Windows 单文件 exe（纯 Python 标准库 + PyInstaller）+ Android 原生 APK（纯 Java，不依赖任何第三方库、不用 Gradle）。
两端都是自研实现，没有调用 aria2 / libtorrent / okhttp 之类的现成组件，协议解析全部自己写。

## 下载最新版

Android 三件套（疾风下载 3.29 / 云匣 1.3.5 / 疾风播放器 1.4.3）见
[Release v2026.12.02-jifeng-suite](https://github.com/sd147258/jifeng-download/releases/tag/v2026.12.02-jifeng-suite)。

```
Windows  多线程分段 · 断点续传 · m3u8 · 磁力(BT) · DHT · FTP · 全局限速
Android  动态分段 · 断点续传 · 暂停继续 · 边下边播 · m3u8 · 磁力(BT) · DHT · FTP · 通知栏控制
```

## 功能一览
