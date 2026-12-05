package org.bilup.app.storage;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * 原子写。
 *
 * 手机的"保存"和电脑不一样：写到一半可能被 LMK 杀掉、可能没电、可能用户直接划掉。
 * 只要目标文件是被覆盖写的，就存在"半截文件"的窗口 —— 而半截的 snapshot.json
 * 会让应用下次启动直接解析失败，等于作品永久损坏。
 *
 * 三步保证任何时刻磁盘上都有一个完整可用的旧版本：
 *   写 tmp → fsync（关键，不做这步掉电后 tmp 可能是空的）→ rename 覆盖
 */
public final class AtomicFiles {

    private static final int BUF = 64 * 1024;

    private AtomicFiles() {
    }

    public static void writeText(File target, String text) throws IOException {
        writeBytes(target, text.getBytes("UTF-8"));
    }

    public static void writeBytes(File target, byte[] data) throws IOException {
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            throw new IOException("mkdirs failed: " + dir);
        }
        File tmp = new File(dir, target.getName() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(data);
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (tmp.renameTo(target)) {
            return;
        }
        // 部分文件系统上 rename 到已存在的文件会失败，先删再重试一次
        if (target.exists() && !target.delete()) {
            throw new IOException("delete old failed: " + target);
        }
        if (!tmp.renameTo(target)) {
            throw new IOException("rename failed: " + target);
        }
    }

    public static String readText(File f) throws IOException {
        if (!f.exists()) {
            return null;
        }
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(64, f.length()));
            byte[] buf = new byte[BUF];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    public static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
