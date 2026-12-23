package top.kmar.mc.worldreplay.sync;

import top.kmar.worldrelay.sync.RsyncCommand;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.*;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 独立子进程，无 Shell；凭据在临时私有目录中，输出有界且不进入日志。 */
public final class RsyncTransfer {

    private static final Pattern PROGRESS_LINE = Pattern.compile(
        "\\s*[0-9][0-9,.]*(?:[kKMGTPE]i?B?|B)?\\s+(\\d{1,3})%\\s+"
            + "([0-9][0-9,.]*\\s*[kKMGTPE]?i?B/s)\\s+(?:\\d+|\\?{2}):[0-9?]{2}:[0-9?]{2}"
            + "(?:\\s+\\(xfr#\\d+, (?:ir|to)-chk=\\d+/\\d+\\))?\\s*");
    private static final Pattern STAT_LINE = Pattern.compile("(Literal|Matched) data: ([0-9,]+) bytes\\s*");
    private static final Pattern FILE_COUNT = Pattern.compile("(?:receiving file list \\.\\.\\. )?([0-9,]+) files? to consider\\s*");
    private static final String ITEM_PREFIX = "WORLDRELAY-ITEM ";
    private static final Pattern ITEM_LINE = Pattern.compile(ITEM_PREFIX + "[.>ch][fdLDS].{9} ([0-9]+)\\s*");

    private RsyncTransfer() {
    }

    public record Credentials(String privateKey, String hostPublicKey) {

        public Credentials {
            if (!hostPublicKey.matches("ssh-ed25519 [A-Za-z0-9+/]+={0,2}")
                || privateKey.length() > 8192 || !privateKey.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----\n")
                || !privateKey.endsWith("-----END OPENSSH PRIVATE KEY-----\n")) throw new IllegalArgumentException("Invalid SSH credentials");
        }

        @Override
        @SuppressWarnings("NullableProblems")
        public String toString() {
            return "Credentials[privateKey=<redacted>]";
        }

    }

    public record Result(long literalBytes, long matchedBytes) {

    }

    /** rsync 增量重建的进度和速度，缺少字节进度时按已处理条目计数。 */
    public record Progress(int percent, String rate) {

    }

    /** 仅在新建的专用子目录上设置权限，不更改用户指定的父目录。 */
    public static Path privateDirectory(Path root, String prefix) throws IOException {
        Path directory = Files.createTempDirectory(root, prefix);
        try {
            if (Files.getFileStore(directory).supportsFileAttributeView("posix"))
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            else privateAcl(directory, true);
            return directory;
        } catch (IOException failure) {
            Files.deleteIfExists(directory);
            throw failure;
        }
    }

    public static Result run(
        BundledRsync.Executables tools, RsyncCommand transfer, Credentials credentials,
        Path payload, Path temporaryRoot, Consumer<Progress> onProgress
    ) throws IOException {
        Files.createDirectories(temporaryRoot);
        Path secret = privateDirectory(temporaryRoot, "ssh-");
        boolean posix = Files.getFileStore(secret).supportsFileAttributeView("posix");
        try {
            Path identity = secret.resolve("identity");
            Path knownHosts = secret.resolve("known_hosts");
            Path config = secret.resolve("config");
            String host = transfer.host();
            String knownHost = transfer.port() == 22 ? host : "[" + host + "]:" + transfer.port();
            writeSecret(identity, credentials.privateKey, posix);
            writeSecret(knownHosts, knownHost + " " + credentials.hostPublicKey + "\n", posix);
            writeSecret(config, "Host *\n  BatchMode yes\n  IdentitiesOnly yes\n  IdentityAgent none\n"
                + "  StrictHostKeyChecking yes\n  UpdateHostKeys no\n  GlobalKnownHostsFile " + configPath(secret.resolve("unused_known_hosts")) + "\n"
                + "  UserKnownHostsFile " + configPath(knownHosts) + "\n  IdentityFile " + configPath(identity) + "\n"
                + "  ConnectTimeout 10\n  ServerAliveInterval 15\n  ServerAliveCountMax 3\n"
                + "  PasswordAuthentication no\n  KbdInteractiveAuthentication no\n  LogLevel ERROR\n", posix);
            List<String> command = command(tools, transfer, config);
            Path workingDirectory = payload;
            if (java.io.File.separatorChar == '\\' && payload.toAbsolutePath().toString().length() >= 260) {
                // Windows 创建进程时限制工作目录的长度。用短目录启动，单独传入 Cygwin 本地路径。
                workingDirectory = temporaryRoot;
                command = new ArrayList<>(command);
                command.set(command.size() - (transfer.upload() ? 2 : 1), cygwinDirectory(payload));
            }
            ProcessBuilder builder = new ProcessBuilder(command).directory(workingDirectory.toFile()).redirectErrorStream(true);
            builder.environment().put("LC_ALL", "C");
            // 不让用户环境中的 rsync 配置覆盖显式选择的 SSH 程序或隐藏参数。
            builder.environment().keySet().removeIf(name -> name.startsWith("RSYNC_"));
            Process process = builder.start();
            process.getOutputStream().close();
            var output = new FutureTask<>(() -> {
                try (var input = process.getInputStream()) {
                    return readOutput(input, onProgress);
                }
            });
            Thread drain = Thread.startVirtualThread(output);
            try {
                if (!process.waitFor(2, TimeUnit.HOURS)) throw new IOException("World transfer timed out");
                drain.join(5000);
                if (drain.isAlive() || process.exitValue() != 0) throw new IOException("World transfer failed; check SSH endpoint and retry");
                return output.get();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("World transfer interrupted");
            } catch (ExecutionException failure) {
                throw new IOException("Could not read world transfer output", failure.getCause());
            } finally {
                process.descendants().forEach(child -> {
                    child.destroy();
                    if (child.isAlive()) child.destroyForcibly();
                });
                if (process.isAlive()) {
                    process.destroy();
                    if (process.isAlive()) process.destroyForcibly();
                }
            }
        } finally {
            // 只清理本次创建的四个固定凭据文件，绝不递归删除世界或其它工作目录。
            for (String name : List.of("config", "known_hosts", "identity")) {
                Files.deleteIfExists(secret.resolve(name));
            }
            Files.deleteIfExists(secret);
        }
    }

    private static String cygwinDirectory(Path directory) throws IOException {
        String path = directory.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (path.matches("[A-Za-z]:/.*"))
            return "/cygdrive/" + Character.toLowerCase(path.charAt(0)) + path.substring(2) + "/";
        if (path.startsWith("//")) return path + "/";
        throw new IOException("Unsupported rsync directory");
    }

    static List<String> command(BundledRsync.Executables tools, RsyncCommand transfer, Path config) throws IOException {
        String ssh = remoteShellPath(tools.ssh().toAbsolutePath().toString().replace('\\', '/')) + " -F "
            + remoteShellPath(config.toAbsolutePath().toString().replace('\\', '/')) + " -p " + transfer.port();
        List<String> args = new ArrayList<>();
        args.add(tools.rsync().toAbsolutePath().toString());
        // 先确定存档总量，避免递归扫描新增目录时整体进度回退。
        args.add("--no-inc-recursive");
        // 进度输出到管道时也及时刷新。
        args.add("--info=progress2");
        args.add("--outbuf=N");
        if (!transfer.upload()) {
            // 内置 Windows rsync 拉取时可能没有 progress2。%b 让条目在完成后输出，重复 -i 也报告复用的条目。
            args.add("--info=flist2");
            args.add("--itemize-changes");
            args.add("--itemize-changes");
            args.add("--out-format=" + ITEM_PREFIX + "%i %b");
        }
        // 受管工作目录作为 cwd，避免 Windows 的盘符被当成 HOST:PATH。
        for (String argument : transfer.arguments()) {
            args.add(argument.equals(RsyncCommand.SSH_PLACEHOLDER) ? ssh : argument);
        }
        return List.copyOf(args);
    }

    // Cygwin 在 Windows 命令行拆参时会吃掉内层双引号。rsync -e 识别单引号，连续两个表示字面单引号。
    private static String remoteShellPath(String value) throws IOException {
        validatePath(value);
        return "'" + value.replace("'", "''") + "'";
    }

    private static void validatePath(String value) throws IOException {
        if (value.indexOf('"') >= 0 || value.codePoints().anyMatch(Character::isISOControl)) throw new IOException("Unsupported tool path");
    }

    private static String quote(String value) throws IOException {
        validatePath(value);
        return "\"" + value + "\"";
    }

    private static String configPath(Path file) throws IOException {
        // OpenSSH 对路径解释 % 变量；%% 保留用户目录中的字面百分号。
        return quote(file.toAbsolutePath().toString().replace('\\', '/').replace("%", "%%"));
    }

    private static void writeSecret(Path path, String content, boolean posix) throws IOException {
        if (posix) Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        else Files.createFile(path);
        if (!posix) privateAcl(path, false);
        Files.writeString(path, content, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static void privateAcl(Path path, boolean directory) throws IOException {
        var view = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (view == null) throw new IOException("Private SSH credential permissions are unavailable");
        var entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(view.getOwner())
            .setPermissions(EnumSet.allOf(AclEntryPermission.class));
        if (directory) entry.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
        view.setAcl(List.of(entry.build()));
    }

    static Result readOutput(InputStream input, Consumer<Progress> onProgress) throws IOException {
        var output = new TransferOutput(onProgress);
        byte[] chunk = new byte[8192];
        byte[] line = new byte[512];
        int length = 0;
        boolean reported = false;
        // rsync 在下一条进度前写 CR。当前数据块已包含完整样本时直接发布，不等下一个分隔符。
        while (true) {
            int count = input.read(chunk);
            int limit = Math.max(0, count);
            for (int i = 0; i <= limit; i++) {
                boolean chunkEnded = i == limit;
                boolean lineEnded = count == -1 || !chunkEnded && (chunk[i] == '\r' || chunk[i] == '\n');
                if (!lineEnded && !chunkEnded) {
                    if (length < line.length) line[length++] = chunk[i];
                    continue;
                }
                if (!reported && length > 0 && length < line.length) {
                    reported = output.read(new String(line, 0, length, StandardCharsets.UTF_8), lineEnded);
                }
                if (lineEnded) {
                    length = 0;
                    reported = false;
                }
            }
            if (count == -1) return new Result(output.literalBytes, output.matchedBytes);
        }
    }

    private static final class TransferOutput {
        private final Consumer<Progress> listener;
        private final Matcher progress = PROGRESS_LINE.matcher("");
        private final Matcher stat = STAT_LINE.matcher("");
        private final Matcher fileCount = FILE_COUNT.matcher("");
        private final Matcher item = ITEM_LINE.matcher("");
        private long literalBytes, matchedBytes, totalItems, finishedItems, rateAt, rateBytes;
        private int lastPercent;
        private String rate = "—";
        private boolean hasByteProgress;

        private TransferOutput(Consumer<Progress> listener) {
            this.listener = listener;
        }

        boolean read(String line, boolean lineEnded) {
            if (progress.reset(line).matches()) {
                int percent = Integer.parseInt(progress.group(1));
                if (percent >= lastPercent && percent <= 100) {
                    hasByteProgress = true;
                    publish(percent, progress.group(2));
                }
                return true;
            }
            if (!lineEnded) return false;
            try {
                if (stat.reset(line).matches()) {
                    long bytes = Long.parseLong(stat.group(2).replace(",", ""));
                    if (stat.group(1).equals("Literal")) literalBytes = bytes;
                    else matchedBytes = bytes;
                } else if (!hasByteProgress && totalItems == 0 && fileCount.reset(line).matches()) {
                    totalItems = Long.parseLong(fileCount.group(1).replace(",", ""));
                    rateAt = System.nanoTime();
                } else if (!hasByteProgress && finishedItems < totalItems && item.reset(line).matches()) {
                    reportItem(Long.parseLong(item.group(1)));
                }
            } catch (NumberFormatException ignored) { /* 统计与进度输出不参与存档校验。 */ }
            return false;
        }

        private void reportItem(long bytes) {
            int percent = (int) (100.0 * ++finishedItems / totalItems);
            rateBytes += bytes;
            long now = System.nanoTime();
            long duration = now - rateAt;
            if (duration >= TimeUnit.SECONDS.toNanos(1)) {
                double kibPerSecond = rateBytes * 1_000_000_000.0 / duration / 1024;
                rate = kibPerSecond >= 1024 ? String.format(Locale.ROOT, "%.2f MiB/s", kibPerSecond / 1024)
                    : String.format(Locale.ROOT, "%.2f KiB/s", kibPerSecond);
                rateBytes = 0;
                rateAt = now;
            } else if (percent == lastPercent) return;
            publish(percent, rate);
        }

        private void publish(int percent, String rate) {
            lastPercent = percent;
            listener.accept(new Progress(percent, rate));
        }
    }

}
