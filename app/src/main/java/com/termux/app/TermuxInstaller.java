package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.os.Environment;
import android.system.Os;
import android.util.Pair;
import android.view.WindowManager;

import com.termux.R;
import com.termux.app.utils.BootstrapDownloader;
import com.termux.app.utils.CrashUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR_PATH;

final class TermuxInstaller {

    private static final String LOG_TAG = "TermuxInstaller";

    // ── 共存版：bootstrap 路径重写 ────────────────────────────────────────
    // bootstrap 里的二进制（ELF rpath / 硬编码 PREFIX）、脚本 shebang、SYMLINKS.txt
    // 全部把 "com.termux" 写死在 /data/data/com.termux/files/usr 里。共存版
    // applicationId 改成等长的 com.kiterm，安装时对解压出来的每个文件做同长度
    // 字节替换，长度不变所以 ELF 结构不会被破坏；换成不等长包名就只能重编
    // bootstrap（termux-packages: TERMUX_PACKAGE_NAME），那样 APK 也就没法
    // 继续用上游在线 bootstrap 了。
    private static final String BOOTSTRAP_ORIGINAL_PACKAGE_NAME = "com.termux";
    private static final String BOOTSTRAP_TARGET_PACKAGE_NAME = "com.kiterm";
    /** 单文件上限：bootstrap 里没有更大的文本/二进制，超出直接跳过，避免一次性吃掉手机内存。 */
    private static final long BOOTSTRAP_PATCH_MAX_FILE_SIZE = 48L * 1024 * 1024;

    /**
     * bootstrap 过程回调。传非空实现时由调用方自己展示进度与错误（OOBE 用 Compose 页面），
     * 不再弹系统 ProgressDialog / AlertDialog；传 null 沿用系统弹窗的旧行为。
     */
    public interface BootstrapCallback {
        void onDownloadStart();

        void onInstallStart();

        void onError(String message);
    }

    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        setupBootstrapIfNeeded(activity, whenDone, null);
    }

    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone,
                                       final BootstrapCallback callback) {
        setupBootstrapIfNeededInternal(activity, whenDone, callback, null);
    }

    /**
     * 与 {@link #setupBootstrapIfNeeded(Activity, Runnable, BootstrapCallback)} 同流程，
     * 但 zip 字节来自用户本地选择的文件而非网络下载。
     *
     * 校验（魔数 + SHA-256）在 UI 层完成，进入本方法即已确认「允许安装」，
     * 因此这里不再回退到在线下载 —— 否则「从本地安装」失败会静默变成在线下载，
     * 与用户在超时场景下的选择相悖。
     */
    static void setupBootstrapFromLocal(final Activity activity, final Runnable whenDone,
                                        final BootstrapCallback callback, final byte[] zipBytes) {
        setupBootstrapIfNeededInternal(activity, whenDone, callback, zipBytes);
    }

    private static void setupBootstrapIfNeededInternal(final Activity activity, final Runnable whenDone,
                                                       final BootstrapCallback callback, final byte[] localZipBytes) {
        String bootstrapErrorMessage;
        Error filesDirectoryAccessibleError;

        filesDirectoryAccessibleError = TermuxFileUtils.isTermuxFilesDirectoryAccessible(activity, true, true);
        boolean isFilesDirectoryAccessible = filesDirectoryAccessibleError == null;

        if (!PackageUtils.isCurrentUserThePrimaryUser(activity)) {
            bootstrapErrorMessage = activity.getString(R.string.bootstrap_error_not_primary_user_message, MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            Logger.logError(LOG_TAG, "isFilesDirectoryAccessible: " + isFilesDirectoryAccessible);
            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            // 有回调时必须交给调用方展示：这条分支原本直接 System.exit，
            // OOBE 会连同安装失败页一起被杀掉，状态机停在「正在下载」且无法重试。
            if (callback != null) {
                reportBootstrapError(activity, whenDone, callback, bootstrapErrorMessage);
            } else {
                sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
                MessageDialogUtils.exitAppWithErrorMessage(activity,
                    activity.getString(R.string.bootstrap_error_title),
                    bootstrapErrorMessage);
            }
            return;
        }

        if (!isFilesDirectoryAccessible) {
            bootstrapErrorMessage = Error.getMinimalErrorString(filesDirectoryAccessibleError) + "\nTERMUX_FILES_DIR: " + MarkdownUtils.getMarkdownCodeForString(TermuxConstants.TERMUX_FILES_DIR_PATH, false);
            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            // 同上：原本无条件弹系统对话框就 return，回调永不触发，
            // OOBE 永远停在转圈状态且没有重试入口。
            if (callback != null) {
                reportBootstrapError(activity, whenDone, callback, bootstrapErrorMessage);
            } else {
                sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
                MessageDialogUtils.showMessage(activity,
                    activity.getString(R.string.bootstrap_error_title),
                    bootstrapErrorMessage, null);
            }
            return;
        }

        if (FileUtils.directoryFileExists(TERMUX_PREFIX_DIR_PATH, true)) {
            File[] PREFIX_FILE_LIST = TERMUX_PREFIX_DIR.listFiles();
            if(PREFIX_FILE_LIST == null || PREFIX_FILE_LIST.length == 0 || (PREFIX_FILE_LIST.length == 1 && TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH.equals(PREFIX_FILE_LIST[0].getAbsolutePath()))) {
                Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" exists but is empty or only contains the tmp directory.");
            } else {
                whenDone.run();
                return;
            }
        } else if (FileUtils.fileExists(TERMUX_PREFIX_DIR_PATH, false)) {
            Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" does not exist but another file exists at its destination.");
        }

        final ProgressDialog progress = callback == null
            ? ProgressDialog.show(activity, null, activity.getString(R.string.bootstrap_installer_body), true, false)
            : null;
        new Thread() {
            @Override
            public void run() {
                try {
                    Logger.logInfo(LOG_TAG, "Installing " + TermuxConstants.TERMUX_APP_NAME + " bootstrap packages.");

                    Error error;

                    error = FileUtils.deleteFile("termux prefix staging directory", TERMUX_STAGING_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        reportBootstrapError(activity, whenDone, callback, Error.getErrorMarkdownString(error));
                        return;
                    }

                    error = FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        reportBootstrapError(activity, whenDone, callback, Error.getErrorMarkdownString(error));
                        return;
                    }

                    error = TermuxFileUtils.isTermuxPrefixStagingDirectoryAccessible(true, true);
                    if (error != null) {
                        reportBootstrapError(activity, whenDone, callback, Error.getErrorMarkdownString(error));
                        return;
                    }

                    error = TermuxFileUtils.isTermuxPrefixDirectoryAccessible(true, true);
                    if (error != null) {
                        reportBootstrapError(activity, whenDone, callback, Error.getErrorMarkdownString(error));
                        return;
                    }

                    final String bootstrapArch = BootstrapDownloader.getArchForAbi();
                    if (callback != null) {
                        activity.runOnUiThread(callback::onDownloadStart);
                    }

                    final byte[] zipBytes;
                    if (localZipBytes != null) {
                        // 本地包：字节已在 UI 层读出并完成「魔数 + SHA-256（+用户确认）」校验。
                        Logger.logInfo(LOG_TAG, "Using local bootstrap zip for arch: " + bootstrapArch
                            + " (" + localZipBytes.length + " bytes)");
                        zipBytes = localZipBytes;
                    } else {
                        Logger.logInfo(LOG_TAG, "Downloading bootstrap zip for arch: " + bootstrapArch);
                        zipBytes = BootstrapDownloader.getBootstrapZip(bootstrapArch);
                    }

                    if (callback != null) {
                        activity.runOnUiThread(callback::onInstallStart);
                    }

                    extractBootstrapZip(zipBytes);
                    Logger.logInfo(LOG_TAG, "Bootstrap packages installed successfully.");
                    activity.runOnUiThread(whenDone);

                } catch (final Throwable t) {
                    // 必须连 Error 一起兜住：zip 约 30MB 全量读进内存，低端机可能 OOM，
                    // 只 catch Exception 会让回调不触发，OOBE 停在转圈且没有重试入口。
                    reportBootstrapError(activity, whenDone, callback, Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(t)));

                } finally {
                    if (progress != null) {
                        activity.runOnUiThread(() -> {
                            // 下载+安装耗时可达数分钟，Activity 可能已被销毁，此时 dismiss 会抛。
                            try {
                                progress.dismiss();
                            } catch (RuntimeException ignored) {
                            }
                        });
                    }
                }
            }
        }.start();
    }

    /** 失败统一入口：有回调就交给调用方展示（OOBE 的 Compose 错误页），否则弹系统对话框。 */
    private static void reportBootstrapError(Activity activity, Runnable whenDone,
                                             BootstrapCallback callback, String message) {
        try {
            Logger.logErrorExtended(LOG_TAG, "Bootstrap Error:\n" + message);
        } catch (Throwable ignored) {
        }

        // 崩溃通知是尽力而为的旁路：它要写外部文件、建通知通道，失败概率不低
        // （bootstrap 失败的原因之一恰恰就是存储不可访问）。它一旦抛异常，
        // 下面的失败回调就永远不会执行，OOBE 会永远停在转圈且不给重试入口。
        try {
            sendBootstrapCrashReportNotification(activity, message);
        } catch (Throwable t) {
            try {
                Logger.logError(LOG_TAG, "Failed to send bootstrap crash report: " + t);
            } catch (Throwable ignored) {
            }
        }

        if (callback != null) {
            // Activity 已销毁时 post 的 runnable 不会再跑，回调丢失等于静默失败；
            // 此时无处展示，只能记日志。Activity 存活时一律走 UI 线程回调。
            if (activity.isFinishing() || activity.isDestroyed()) {
                try {
                    Logger.logError(LOG_TAG, "Activity gone, bootstrap error not surfaced to UI: " + message);
                } catch (Throwable ignored) {
                }
                return;
            }
            activity.runOnUiThread(() -> callback.onError(message));
        } else {
            showBootstrapErrorDialog(activity, whenDone, message);
        }
    }

    private static void showBootstrapErrorDialog(Activity activity, Runnable whenDone, String message) {
        activity.runOnUiThread(() -> {
            try {
                new AlertDialog.Builder(activity).setTitle(R.string.bootstrap_error_title).setMessage(R.string.bootstrap_error_body)
                    .setNegativeButton(R.string.bootstrap_error_abort, (dialog, which) -> {
                        dialog.dismiss();
                        activity.finish();
                    })
                    .setPositiveButton(R.string.bootstrap_error_try_again, (dialog, which) -> {
                        dialog.dismiss();
                        FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                        TermuxInstaller.setupBootstrapIfNeeded(activity, whenDone);
                    }).show();
            } catch (WindowManager.BadTokenException e1) {
            }
        });
    }

    private static void sendBootstrapCrashReportNotification(Activity activity, String message) {
        CrashUtils.sendCrashReportNotification(activity, LOG_TAG,
            "## Bootstrap Error\n\n" + message + "\n\n" +
                TermuxUtils.getTermuxDebugMarkdownString(activity),
            true, true);
    }

    static void setupStorageSymlinks(final Context context) {
        final String LOG_TAG = "termux-storage";

        Logger.logInfo(LOG_TAG, "Setting up storage symlinks.");

        new Thread() {
            public void run() {
                try {
                    Error error;
                    File storageDir = TermuxConstants.TERMUX_STORAGE_HOME_DIR;

                    error = FileUtils.clearDirectory("~/storage", storageDir.getAbsolutePath());
                    if (error != null) {
                        Logger.logErrorAndShowToast(context, LOG_TAG, error.getMessage());
                        Logger.logErrorExtended(LOG_TAG, "Setup Storage Error\n" + error.toString());
                        CrashUtils.sendCrashReportNotification(context, LOG_TAG, "## Setup Storage Error\n\n" + Error.getErrorMarkdownString(error), true, true);
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/shared, ~/storage/downloads, ~/storage/dcim, ~/storage/pictures, ~/storage/music and ~/storage/movies for directories in \"" + Environment.getExternalStorageDirectory().getAbsolutePath() + "\".");

                    File sharedDir = Environment.getExternalStorageDirectory();
                    Os.symlink(sharedDir.getAbsolutePath(), new File(storageDir, "shared").getAbsolutePath());

                    File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    Os.symlink(downloadsDir.getAbsolutePath(), new File(storageDir, "downloads").getAbsolutePath());

                    File dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
                    Os.symlink(dcimDir.getAbsolutePath(), new File(storageDir, "dcim").getAbsolutePath());

                    File picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
                    Os.symlink(picturesDir.getAbsolutePath(), new File(storageDir, "pictures").getAbsolutePath());

                    File musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
                    Os.symlink(musicDir.getAbsolutePath(), new File(storageDir, "music").getAbsolutePath());

                    File moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
                    Os.symlink(moviesDir.getAbsolutePath(), new File(storageDir, "movies").getAbsolutePath());

                    final File[] dirs = context.getExternalFilesDirs(null);
                    if (dirs != null && dirs.length > 1) {
                        for (int i = 1; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "external-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    Logger.logInfo(LOG_TAG, "Storage symlinks created successfully.");
                } catch (Exception e) {
                    Logger.logErrorAndShowToast(context, LOG_TAG, e.getMessage());
                    Logger.logStackTraceWithMessage(LOG_TAG, "Setup Storage Error: Error setting up link", e);
                    CrashUtils.sendCrashReportNotification(context, LOG_TAG, "## Setup Storage Error\n\n" + Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)), true, true);
                }
            }
        }.start();
    }

    static Error ensureDirectoryExists(File directory) {
        return FileUtils.createDirectoryFile(directory.getAbsolutePath());
    }

    /**
     * 判断 target 规范化后是否位于 rootDirPath 之内（Zip Slip 防护）。
     *
     * 两侧都取 canonical path：既消除 entry name 里的 ../ 与绝对路径，也消除
     * rootDirPath 自身可能存在的符号链接，避免绕过。取不到 canonical path 时
     * 一律按"不安全"处理。
     */
    static boolean isPathInside(String rootDirPath, File target) {
        try {
            String root = new File(rootDirPath).getCanonicalPath();
            if (root.endsWith("/")) root = root.substring(0, root.length() - 1);
            String dest = target.getCanonicalPath();
            return dest.equals(root) || dest.startsWith(root + "/");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 把已校验通过的 bootstrap zip 解压到 staging 目录，处理 SYMLINKS.txt，
     * 修正 Unix 权限，然后 atomic rename staging -> prefix。
     *
     * 调用方必须确保调用前 staging 和 prefix 目录都已清空，且 zip 已完成 SHA-256 校验。
     * 任何异常（解压失败、symlink 格式错误、rename 失败）都会抛出 RuntimeException。
     *
     * 本方法为 OOBE bootstrap 和「重置运行环境」功能共享。
     */
    static void extractBootstrapZip(byte[] zipBytes) {
        Logger.logInfo(LOG_TAG, "Bootstrap zip (" + zipBytes.length + " bytes), extracting to prefix staging directory \"" + TERMUX_STAGING_PREFIX_DIR_PATH + "\".");

        final byte[] buffer = new byte[8096];
        final List<Pair<String, String>> symlinks = new ArrayList<>(50);

        Error error;
        try (ZipInputStream zipInput = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry zipEntry;
            while ((zipEntry = zipInput.getNextEntry()) != null) {
                if (zipEntry.getName().equals("SYMLINKS.txt")) {
                    BufferedReader symlinksReader = new BufferedReader(new InputStreamReader(zipInput));
                    String line;
                    while ((line = symlinksReader.readLine()) != null) {
                        String[] parts = line.split("←");
                        if (parts.length != 2)
                            throw new RuntimeException("Malformed symlink line: " + line);
                        // 共存版：SYMLINKS.txt 的 oldPath 是 /data/data/com.termux/files/usr 下的绝对路径，
                        // 必须同步换成新包名，否则链接指向原版（或不存在）的路径。
                        String oldPath = parts[0].replace(BOOTSTRAP_ORIGINAL_PACKAGE_NAME, BOOTSTRAP_TARGET_PACKAGE_NAME);
                        String newPath = TERMUX_STAGING_PREFIX_DIR_PATH + "/" + parts[1];
                        // Zip Slip 防护：SYMLINKS.txt 的目标路径可能带 ../，必须确认仍在 staging 目录内
                        if (!isPathInside(TERMUX_STAGING_PREFIX_DIR_PATH, new File(newPath)))
                            throw new RuntimeException("Symlink target outside of staging prefix directory: " + parts[1]);
                        symlinks.add(Pair.create(oldPath, newPath));

                        error = ensureDirectoryExists(new File(newPath).getParentFile());
                        if (error != null)
                            throw new RuntimeException(Error.getErrorMarkdownString(error));
                    }
                } else {
                    String zipEntryName = zipEntry.getName();
                    File targetFile = new File(TERMUX_STAGING_PREFIX_DIR_PATH, zipEntryName);
                    // Zip Slip 防护：entry name 可能带 ../ 或绝对路径，必须确认解压后仍在 staging 目录内
                    if (!isPathInside(TERMUX_STAGING_PREFIX_DIR_PATH, targetFile))
                        throw new RuntimeException("Zip entry outside of staging prefix directory: " + zipEntryName);
                    boolean isDirectory = zipEntry.isDirectory();

                    error = ensureDirectoryExists(isDirectory ? targetFile : targetFile.getParentFile());
                    if (error != null)
                        throw new RuntimeException(Error.getErrorMarkdownString(error));

                    if (!isDirectory) {
                        try (FileOutputStream outStream = new FileOutputStream(targetFile)) {
                            int readBytes;
                            while ((readBytes = zipInput.read(buffer)) != -1)
                                outStream.write(buffer, 0, readBytes);
                        }
                        boolean isExecutable = zipEntryName.startsWith("bin/")
                            || zipEntryName.startsWith("usr/bin/")
                            || zipEntryName.startsWith("usr/sbin/")
                            || zipEntryName.startsWith("usr/libexec/")
                            || zipEntryName.startsWith("libexec/")
                            || zipEntryName.startsWith("lib/apt/apt-helper")
                            || zipEntryName.startsWith("lib/apt/methods");
                        if (isExecutable)
                            Os.chmod(targetFile.getAbsolutePath(), 0755);
                    }
                }
            }
        } catch (Throwable t) {
            // 解压阶段可能 OOM / IOException，统一包装成 RuntimeException 向上抛
            if (t instanceof RuntimeException)
                throw (RuntimeException) t;
            throw new RuntimeException(t);
        }

        // 共存版：在创建 symlink、rename 到正式 prefix 之前，先把 staging 目录里的包名路径全部改写。
        // 失败就整轮安装失败（此时 prefix 还没落位，重试即可），不能带着 com.termux 路径启动。
        try {
            int patched = patchBootstrapPackagePaths(TERMUX_STAGING_PREFIX_DIR);
            Logger.logInfo(LOG_TAG, "Bootstrap 共存版包名重写完成，共替换 " + patched + " 处。");
        } catch (Throwable t) {
            throw new RuntimeException("Bootstrap 共存版包名重写失败: " + t.getMessage(), t);
        }

        if (symlinks.isEmpty())
            throw new RuntimeException("No SYMLINKS.txt encountered");
        try {
            for (Pair<String, String> symlink : symlinks)
                Os.symlink(symlink.first, symlink.second);

            Logger.logInfo(LOG_TAG, "Moving termux prefix staging to prefix directory.");
            if (!TERMUX_STAGING_PREFIX_DIR.renameTo(TERMUX_PREFIX_DIR))
                throw new RuntimeException("Moving termux prefix staging to prefix directory failed");
            installCoexistAptHook();
        } catch (Throwable t) {
            if (t instanceof RuntimeException)
                throw (RuntimeException) t;
            throw new RuntimeException(t);
        }

        Logger.logInfo(LOG_TAG, "Bootstrap packages extracted successfully.");
    }


    /**
     * 递归重写 bootstrap staging 目录里所有普通文件中的原始包名字节串。
     * 只做等长替换，文件长度与 inode 都不变，因此不需要重建文件、也不会丢执行位。
     */
    private static int patchBootstrapPackagePaths(File dir) throws Exception {
        byte[] from = BOOTSTRAP_ORIGINAL_PACKAGE_NAME.getBytes(StandardCharsets.UTF_8);
        byte[] to = BOOTSTRAP_TARGET_PACKAGE_NAME.getBytes(StandardCharsets.UTF_8);
        if (from.length != to.length)
            throw new IllegalStateException("共存版包名必须与 " + BOOTSTRAP_ORIGINAL_PACKAGE_NAME + " 等长");

        int total = 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            if (child.isDirectory() && !isSymlink(child)) {
                total += patchBootstrapPackagePaths(child);
            } else if (child.isFile() && !isSymlink(child)) {
                total += patchFileInPlace(child, from, to);
            }
        }
        return total;
    }

    private static boolean isSymlink(File file) throws Exception {
        File canonicalParent = file.getParentFile() == null ? null : file.getParentFile().getCanonicalFile();
        if (canonicalParent == null) return false;
        return !new File(canonicalParent, file.getName()).getCanonicalFile().equals(
            new File(canonicalParent, file.getName()).getAbsoluteFile());
    }

    /** 原地字节替换：命中后只改动对应偏移，不改变文件长度。 */
    private static int patchFileInPlace(File file, byte[] from, byte[] to) throws Exception {
        long length = file.length();
        if (length < from.length || length > BOOTSTRAP_PATCH_MAX_FILE_SIZE) return 0;

        byte[] data = new byte[(int) length];
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.readFully(data);
            int count = 0;
            int lastStart = data.length - from.length;
            for (int i = 0; i <= lastStart; i++) {
                boolean matched = true;
                for (int j = 0; j < from.length; j++) {
                    if (data[i + j] != from[j]) {
                        matched = false;
                        break;
                    }
                }
                if (matched) {
                    System.arraycopy(to, 0, data, i, to.length);
                    i += from.length - 1;
                    count++;
                }
            }
            if (count > 0) {
                raf.seek(0);
                raf.write(data);
            }
            return count;
        }
    }

    /**
     * 共存版：bootstrap 自带 apt 源里的 deb 仍然按 /data/data/com.termux 打包，
     * 每装一个新包都会带回来原始包名路径。这里注册一个 dpkg post-invoke 钩子，
     * 在每次安装结束后把「比上次检查更新的文件」里的 com.termux 等长改写成 com.kiterm。
     * 首轮只建立时间戳，不扫全量，避免每次 pkg install 都遍历整个 prefix。
     */
    private static void installCoexistAptHook() {
        try {
            File libexecDir = new File(TERMUX_PREFIX_DIR, "libexec");
            File aptConfDir = new File(TERMUX_PREFIX_DIR, "etc/apt/apt.conf.d");
            if (!libexecDir.exists() && !libexecDir.mkdirs())
                throw new RuntimeException("创建 libexec 目录失败");
            if (!aptConfDir.exists() && !aptConfDir.mkdirs())
                throw new RuntimeException("创建 apt.conf.d 目录失败");

            File hookScript = new File(libexecDir, "kiterm-patch-prefix");
            String script =
                "#!/data/data/com.kiterm/files/usr/bin/bash\n" +
                "# KI Terminal 共存版：dpkg/apt 安装后把新文件里的 com.termux 路径等长改写为 com.kiterm。\n" +
                "set -u\n" +
                "PREFIX=" + TERMUX_PREFIX_DIR_PATH + "\n" +
                "STAMP=\"$PREFIX/../.kiterm-patch.stamp\"\n" +
                "OLD=com.termux\n" +
                "NEW=com.kiterm\n" +
                "if [ ! -f \"$STAMP\" ]; then touch \"$STAMP\"; exit 0; fi\n" +
                "find \"$PREFIX\" -type f -newer \"$STAMP\" 2>/dev/null | while IFS= read -r f; do\n" +
                "  grep -aq \"$OLD\" \"$f\" 2>/dev/null || continue\n" +
                "  grep -abo \"$OLD\" \"$f\" 2>/dev/null | cut -d: -f1 | while IFS= read -r off; do\n" +
                "    printf '%s' \"$NEW\" | dd of=\"$f\" bs=1 seek=\"$off\" conv=notrunc status=none 2>/dev/null\n" +
                "  done\n" +
                "done\n" +
                "touch \"$STAMP\"\n";
            try (FileOutputStream out = new FileOutputStream(hookScript)) {
                out.write(script.getBytes(StandardCharsets.UTF_8));
            }
            Os.chmod(hookScript.getAbsolutePath(), 0755);

            File aptConf = new File(aptConfDir, "99kiterm-patch");
            String conf = "DPkg::Post-Invoke { \"" + hookScript.getAbsolutePath() + "\"; };\n";
            try (FileOutputStream out = new FileOutputStream(aptConf)) {
                out.write(conf.getBytes(StandardCharsets.UTF_8));
            }
            Os.chmod(aptConf.getAbsolutePath(), 0644);

            Logger.logInfo(LOG_TAG, "共存版 apt 钩子已写入: " + hookScript.getAbsolutePath());
        } catch (Throwable t) {
            // 钩子失败不影响 bootstrap 主流程，只记录，后续 pkg 安装的包需要手动重跑。
            Logger.logError(LOG_TAG, "写入共存版 apt 钩子失败: " + t.getMessage());
        }
    }
}