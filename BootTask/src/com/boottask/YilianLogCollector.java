package com.boottask;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;

/**
 * v1.6.49 亿连运行日志收集器 —— 让「下载日志」（boottask-logs.zip）带上亿连自带的文件日志。
 *
 * 亿连（net.easyconn）运行时会无条件往 /sdcard/logger/ 写 logs_*.csv（500KB 轮转），
 * 并把 native 传输日志持续追加到 ECSDK.log。两者都不在 logxfer 的默认收集范围里，
 * 旧版「下载日志」只能拿到诊断快照里截断的 300 行 tail。
 *
 * 本类在打开「下载日志」页时（BootDiagnostics.capture 一起跑）把最新若干份 CSV 与
 * ECSDK.log 的末尾 8MB 复制到 App 私有目录 files/log/ 下，交给现有 logxfer 管线打包。
 *
 * 设计要点：
 *  - CSV 只拷最新 3 份、单份 ≤ 8MB；ECSDK.log 只拷末尾 8MB，控制 zip 体积；
 *  - 幂等：CSV 同名同大小跳过；ECSDK 尾部大小与源 mtime 均未变化时跳过；
 *  - 保留源 mtime（解压后排序/日期口径与原文件一致，logxfer 的 dateKey 也认）；
 *  - 直接读失败再走 su（4.4 fuse sdcard 一般直读就行，兜底给个保障）；
 *  - 全程 try/catch，任何一步失败只写进报告，绝不连累诊断快照生成。
 */
public final class YilianLogCollector {
    private static final String TAG = "YilianLogCollector";
    private static final int MAX_FILES = 3;
    private static final long MAX_BYTES = 8L * 1024 * 1024;
    private static final long ECSDK_MAX_BYTES = 8L * 1024 * 1024;

    private YilianLogCollector() {
    }

    /** 扫描并复制，返回给诊断快照的报告文本。 */
    public static String collect(Context ctx) {
        StringBuilder rep = new StringBuilder(1024);
        File dstDir = new File(ctx.getFilesDir(), "log");
        try {
            if (!dstDir.isDirectory() && !dstDir.mkdirs()) {
                return "目标目录 files/log 创建失败，跳过收集";
            }
        } catch (Throwable t) {
            return "目标目录创建异常: " + t;
        }

        File srcDir = findLoggerDir(rep);
        if (srcDir == null) {
            rep.append("（/sdcard/logger 不存在 —— 亿连可能没在运行或未生成文件日志）\n");
            return rep.toString();
        }
        rep.append("源目录: ").append(srcDir.getAbsolutePath()).append('\n');
        collectEcsdkTail(new File(srcDir, "ECSDK.log"), dstDir, rep);

        File[] all = null;
        try {
            all = srcDir.listFiles();
        } catch (Throwable t) {
            rep.append("列目录失败: ").append(t).append('\n');
        }
        java.util.ArrayList<File> csv = new java.util.ArrayList<File>();
        if (all != null) {
            for (int i = 0; i < all.length; i++) {
                File f = all[i];
                String n = f.getName();
                if (f.isFile() && n.startsWith("logs_") && n.endsWith(".csv") && f.length() > 0) {
                    csv.add(f);
                }
            }
        }
        if (csv.isEmpty()) {
            rep.append("目录里没有 logs_*.csv（亿连未产出文件日志）\n");
            return rep.toString();
        }
        sortByLastModifiedDesc(csv);
        rep.append("找到 ").append(csv.size()).append(" 份 logs_*.csv，打包最新 ")
                .append(Math.min(csv.size(), MAX_FILES)).append('\n');

        int copied = 0, skipped = 0, failed = 0;
        long total = 0;
        for (int i = 0; i < csv.size() && copied + skipped < MAX_FILES; i++) {
            File src = csv.get(i);
            if (src.length() > MAX_BYTES) {
                rep.append("  - ").append(src.getName()).append(" 超过 8MB，跳过\n");
                continue;
            }
            File dst = new File(dstDir, "yilian_" + sanitize(baseName(src.getName())) + ".txt");
            try {
                if (dst.isFile() && dst.length() == src.length()) {
                    skipped++;
                    total += dst.length();
                    rep.append("  - ").append(dst.getName()).append(" 已存在且同大小，跳过\n");
                    continue;
                }
                if (copyDirect(src, dst) || copyViaSu(src, dst)) {
                    if (dst.length() > 0) {
                        copied++;
                        total += dst.length();
                        try {
                            dst.setLastModified(src.lastModified());
                        } catch (Throwable ignored) {
                        }
                        rep.append("  - ").append(src.getName()).append(" → ").append(dst.getName())
                                .append("（").append(dst.length() / 1024).append(" KB）\n");
                    } else {
                        failed++;
                        rep.append("  - ").append(src.getName()).append(" 复制后为空\n");
                    }
                } else {
                    failed++;
                    rep.append("  - ").append(src.getName()).append(" 复制失败（直读与 su 均失败）\n");
                }
            } catch (Throwable t) {
                failed++;
                rep.append("  - ").append(src.getName()).append(" 复制异常: ").append(t).append('\n');
            }
        }
        rep.append("合计: 复制 ").append(copied).append(" 份，已存在跳过 ").append(skipped)
                .append(" 份，失败 ").append(failed).append(" 份，共 ").append(total / 1024).append(" KB\n")
                .append("（boottask-logs.zip 里以 yilian_ 开头的 .txt 就是亿连原生运行日志）\n");
        Log.i(TAG, "collected yilian logs: copied=" + copied + " skipped=" + skipped + " failed=" + failed);
        return rep.toString();
    }

    // ---------------------------------------------------------------- 内部

    private static void collectEcsdkTail(File src, File dstDir, StringBuilder rep) {
        File dst = new File(dstDir, "yilian_ecsdk_tail.txt");
        if (!src.isFile() || src.length() <= 0) {
            rep.append("ECSDK.log: 不存在或为空，跳过\n");
            return;
        }
        long srcLen = src.length();
        long expected = Math.min(srcLen, ECSDK_MAX_BYTES);
        try {
            if (dst.isFile() && dst.length() == expected
                    && dst.lastModified() >= src.lastModified()) {
                rep.append("ECSDK.log → ").append(dst.getName()).append(" 已是最新尾部（")
                        .append(dst.length() / 1024).append(" KB）\n");
                return;
            }
        } catch (Throwable ignored) {
        }

        File tmp = new File(dstDir, dst.getName() + ".tmp");
        try {
            tmp.delete();
            boolean ok = copyTailDirect(src, tmp) || copyTailViaSu(src, tmp);
            long got = tmp.isFile() ? tmp.length() : 0;
            if (!ok || got <= 0) {
                tmp.delete();
                rep.append("ECSDK.log 采集失败（直读与 su 均失败）\n");
                return;
            }
            if (!tmp.renameTo(dst)) {
                if (dst.exists() && !dst.delete()) {
                    tmp.delete();
                    rep.append("ECSDK.log 保存失败: 无法替换旧文件\n");
                    return;
                }
                if (!tmp.renameTo(dst)) {
                    long left = tmp.length();
                    tmp.delete();
                    rep.append("ECSDK.log 保存失败: 重命名失败（临时文件 ").append(left)
                            .append(" 字节已清理）\n");
                    return;
                }
            }
            try {
                dst.setLastModified(src.lastModified());
            } catch (Throwable ignored) {
            }
            rep.append("ECSDK.log → ").append(dst.getName()).append("（")
                    .append(got / 1024).append(" KB");
            if (srcLen > got) {
                rep.append("，已截取末尾 ").append(ECSDK_MAX_BYTES / 1024 / 1024).append("MB");
            } else {
                rep.append("，全文");
            }
            rep.append("）\n");
        } catch (Throwable t) {
            try {
                tmp.delete();
            } catch (Throwable ignored) {
            }
            rep.append("ECSDK.log 采集异常: ").append(t).append('\n');
        }
    }

    private static File findLoggerDir(StringBuilder rep) {
        String[] candidates = {"/sdcard/logger", "/storage/emulated/0/logger",
                "/storage/sdcard0/logger", "/mnt/sdcard/logger"};
        for (int i = 0; i < candidates.length; i++) {
            File d = new File(candidates[i]);
            if (d.isDirectory()) {
                return d;
            }
        }
        // 4.4 fuse sdcard 可能在 App 视角下 list 权限受限 —— 兜底 su -c ls 确认一下
        String ls = AdvActions.run(new String[]{"su", "-c", "ls -d /sdcard/logger"}, 8000L, 256);
        if (ls != null && ls.indexOf("logger") >= 0 && ls.indexOf("No such") < 0) {
            return new File("/sdcard/logger");
        }
        return null;
    }

    private static void sortByLastModifiedDesc(java.util.ArrayList<File> files) {
        for (int i = 0; i < files.size() - 1; i++) {
            for (int j = 0; j < files.size() - 1 - i; j++) {
                if (files.get(j).lastModified() < files.get(j + 1).lastModified()) {
                    File t = files.get(j);
                    files.set(j, files.get(j + 1));
                    files.set(j + 1, t);
                }
            }
        }
    }

    private static boolean copyDirect(File src, File dst) {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
                if (out != null) {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean copyTailDirect(File src, File dst) {
        RandomAccessFile in = null;
        FileOutputStream out = null;
        try {
            long len = src.length();
            long start = Math.max(0L, len - ECSDK_MAX_BYTES);
            long remaining = len - start;
            in = new RandomAccessFile(src, "r");
            in.seek(start);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[8192];
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = in.read(buf, 0, want);
                if (n <= 0) {
                    return false;
                }
                out.write(buf, 0, n);
                remaining -= n;
            }
            out.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean copyTailViaSu(File src, File dst) {
        AdvActions.run(new String[]{"su", "-c",
                "tail -c " + ECSDK_MAX_BYTES + " \"" + src.getAbsolutePath()
                        + "\" > \"" + dst.getAbsolutePath() + "\""},
                30000L, 1024);
        return dst.isFile() && dst.length() > 0;
    }

    /** 4.4 上直读偶发 EACCES 时用 su 兜底（源/目的目录 App 可写，只是输入端权限问题） */
    private static boolean copyViaSu(File src, File dst) {
        String out = AdvActions.run(new String[]{"su", "-c",
                "cat \"" + src.getAbsolutePath() + "\" > \"" + dst.getAbsolutePath() + "\""},
                30000L, 1024);
        return dst.isFile() && dst.length() > 0;
    }

    private static String baseName(String name) {
        String n = name;
        int dot = n.lastIndexOf('.');
        if (dot > 0) {
            n = n.substring(0, dot);
        }
        return n;
    }

    private static String sanitize(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_') {
                b.append(c);
            } else {
                b.append('_');
            }
        }
        return b.length() == 0 ? "log" : b.toString();
    }
}
