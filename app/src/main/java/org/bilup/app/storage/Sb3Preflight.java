package org.bilup.app.storage;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * sb3 打开前的内存预检。
 *
 * 只读 zip 中央目录 + 每个图片头部的 24 字节，**不解压、不解码**，
 * 所以对一个 150MB 的作品也只需要几毫秒和几 KB 内存。
 *
 * 算出来的不是"文件多大"，而是"打开后要占多少内存"——
 * 这两者能差 10 倍以上，而用户抱怨的永远是后者。
 *
 * 一个已知的精度边界：SVG 造型无法从头部得知最终栅格化尺寸，
 * 只能按体积经验放大。宁可高估（提前降配）也不要低估（直接 OOM）。
 */
public final class Sb3Preflight {

    /** 空载基线：WebView 渲染进程 + JS 堆 + Blockly 工作区的固定开销（MB）。 */
    private static final long BASE_OVERHEAD_BYTES = 90L * 1024 * 1024;

    /** 压缩音频按 128kbps 折算成 float32 PCM 的倍数：(352800 / 16000)。 */
    private static final double AUDIO_EXPAND = 22.05d;

    private static final int MAX_ENTRIES = 20000;

    public static final class Result {
        public long totalUncompressed;
        public int entryCount;
        public int imageCount;
        public int audioCount;
        public long estBitmapBytes;
        public long estAudioBytes;
        public long largestEntryBytes;
        public boolean truncated;

        /** 打开这个作品预计需要的峰值内存。 */
        public long estPeakBytes() {
            return BASE_OVERHEAD_BYTES + estBitmapBytes + estAudioBytes;
        }

        public String summary() {
            return "entries=" + entryCount
                    + " images=" + imageCount
                    + " audio=" + audioCount
                    + " zipMB=" + (totalUncompressed / 1024 / 1024)
                    + " bitmapMB=" + (estBitmapBytes / 1024 / 1024)
                    + " audioMB=" + (estAudioBytes / 1024 / 1024)
                    + " peakMB=" + (estPeakBytes() / 1024 / 1024);
        }
    }

    private Sb3Preflight() {
    }

    public static Result inspect(File sb3) throws IOException {
        Result r = new Result();
        ZipFile zip = new ZipFile(sb3);
        try {
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) {
                    continue;
                }
                String name = e.getName();
                if (name.startsWith("__MACOSX") || name.endsWith(".DS_Store")) {
                    continue;
                }
                if (r.entryCount >= MAX_ENTRIES) {
                    r.truncated = true;
                    break;
                }
                r.entryCount++;

                long size = e.getSize() > 0 ? e.getSize() : 0;
                r.totalUncompressed += size;
                if (size > r.largestEntryBytes) {
                    r.largestEntryBytes = size;
                }

                String lower = name.toLowerCase(Locale.US);
                if (lower.endsWith(".png")) {
                    r.imageCount++;
                    int[] wh = readPngSize(zip, e);
                    if (wh != null && wh[0] > 0 && wh[1] > 0) {
                        // RGBA 每像素 4 字节。这是解码后的真实占用量。
                        r.estBitmapBytes += (long) wh[0] * (long) wh[1] * 4L;
                    } else {
                        // 读不出尺寸时按 8 倍体积经验估算，宁可高估
                        r.estBitmapBytes += size * 8L;
                    }
                } else if (lower.endsWith(".svg")) {
                    // SVG 会在渲染时栅格化成位图，体积换算不可靠，按 6 倍保守估
                    r.imageCount++;
                    r.estBitmapBytes += size * 6L;
                } else if (isAudio(lower)) {
                    r.audioCount++;
                    if (lower.endsWith(".wav")) {
                        // wav 里就是 PCM，体积≈解码后体积
                        r.estAudioBytes += size;
                    } else {
                        r.estAudioBytes += (long) (size * AUDIO_EXPAND);
                    }
                }
            }
        } finally {
            try {
                zip.close();
            } catch (IOException ignored) {
            }
        }
        return r;
    }

    private static boolean isAudio(String lower) {
        return lower.endsWith(".wav") || lower.endsWith(".mp3")
                || lower.endsWith(".ogg") || lower.endsWith(".m4a")
                || lower.endsWith(".flac") || lower.endsWith(".oga");
    }

    /**
     * 从 PNG 头里读宽高。
     * 布局：8 字节签名 + 4 字节块长度 + 4 字节 "IHDR" + 4 字节宽 + 4 字节高。
     * 所以读 24 字节就够，不需要解压整张图。
     */
    private static int[] readPngSize(ZipFile zip, ZipEntry entry) {
        InputStream raw = null;
        try {
            raw = new BufferedInputStream(zip.getInputStream(entry), 64);
            byte[] head = new byte[24];
            int read = 0;
            while (read < head.length) {
                int n = raw.read(head, read, head.length - read);
                if (n <= 0) {
                    break;
                }
                read += n;
            }
            if (read < 24) {
                return null;
            }
            if ((head[0] & 0xFF) != 0x89 || head[1] != 'P' || head[2] != 'N' || head[3] != 'G') {
                return null;
            }
            int w = readInt(head, 16);
            int h = readInt(head, 20);
            if (w <= 0 || h <= 0 || w > 20000 || h > 20000) {
                return null;
            }
            return new int[]{w, h};
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (raw != null) {
                try {
                    raw.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }
}
