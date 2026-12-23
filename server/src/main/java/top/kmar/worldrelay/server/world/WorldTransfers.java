package top.kmar.worldrelay.server.world;

import top.kmar.worldrelay.server.auth.SshRegistrationConfig;
import top.kmar.worldrelay.server.auth.UserStore;
import top.kmar.worldrelay.snapshot.SnapshotFiles;
import top.kmar.worldrelay.snapshot.SnapshotPayload;
import top.kmar.worldrelay.snapshot.SnapshotManifest;
import top.kmar.worldrelay.sync.RsyncCommand;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 下载只读访问指定快照。上传仅写入独立暂存区，发布前再复制到 SSH 无权访问的私有目录。 */
public final class WorldTransfers {

    private final WorldStore worlds;
    private final UserStore users;
    private final SshRegistrationConfig ssh;
    private final WorldRetention retention;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public record Ticket(String transferId, String privateKey, RsyncCommand rsyncCommand, String hostPublicKey, String manifestHash) {

        @Override
        @SuppressWarnings("NullableProblems")
        public String toString() {
            return "Ticket[transferId=" + transferId + ", privateKey=<redacted>]";
        }

    }

    public WorldTransfers(WorldStore worlds, UserStore users, SshRegistrationConfig ssh) {
        this(worlds, users, ssh, null);
    }

    public WorldTransfers(WorldStore worlds, UserStore users, SshRegistrationConfig ssh, WorldRetention retention) {
        this.worlds = worlds;
        this.users = users;
        this.ssh = ssh;
        this.retention = retention;
    }

    public void authorize(String worldId, WorldStore.Identity owner, Long base, String id, String hash, boolean upload, boolean checkpoint)
        throws IOException, WorldAccessException {
        if (hash != null && worlds.committedResult(worldId, owner, id, hash, base, checkpoint) != null) return;
        worlds.prepareTransfer(worldId, owner, base, upload, checkpoint);
    }

    public Ticket begin(String worldId, WorldStore.Identity owner, Long base, String uploadId, boolean upload)
        throws IOException, WorldAccessException {
        return begin(worldId, owner, base, uploadId, upload, false);
    }

    @SuppressWarnings({"try", "unused"}) // 在校验或复制期间保护世界，下载签发后由密钥持有快照引用。
    public Ticket begin(String worldId, WorldStore.Identity owner, Long base, String uploadId, boolean upload, boolean checkpoint)
        throws IOException, WorldAccessException {
        WorldStore.validateId(uploadId);
        try (var operation = retention == null ? null : retention.protect(worldId)) {
            synchronized (locks.computeIfAbsent(worldId, ignored -> new Object())) {
                WorldStore.SnapshotSource source = worlds.prepareTransfer(worldId, owner, base, upload, checkpoint);
                if (!upload && source == null) throw new WorldAccessException(409, "NO_SNAPSHOT", "World has no committed snapshot");
                String hostKey = readHostKey(); // 配置错误时不签发不可用凭据。
                String keyId = keyId(worldId, owner, uploadId, upload, checkpoint);
                if (!upload) {
                    // 直接授权前仍检查清单、链接和精确文件集合，不向客户端暴露多余文件。
                    SnapshotPayload.verify(source.directory(), source.manifestHash());
                    checkInterrupted();
                    var download = worlds.pinDownload(worldId, owner, base, source);
                    String key = users.issueDownloadKey(keyId, download);
                    return new Ticket(keyId, key, RsyncCommand.create(ssh.publicHost(), ssh.publicPort(), ssh.transferUser(), false),
                        hostKey, source.manifestHash());
                }
                Path directory = uploadDirectory(worldId, owner, uploadId, checkpoint);
                Path payload = directory.resolve("payload");
                if (Files.notExists(payload, LinkOption.NOFOLLOW_LINKS)) {
                    if (retention != null) retention.ensureSpace(directory, source == null ? 0 : copySize(source.directory()));
                    // 先复制到 SSH 尚无法访问的临时路径；完成后再暴露为该会话的增量基础。
                    Path seed = Files.createTempDirectory(directory, ".seed-");
                    Path content = seed.resolve("payload");
                    if (source == null) {
                        Files.createDirectory(content);
                        Files.createDirectory(content.resolve("world"));
                    } else {
                        SnapshotPayload.copyVerified(source.directory(), source.manifestHash(), content);
                    }
                    Files.move(content, payload, StandardCopyOption.ATOMIC_MOVE);
                    Files.delete(seed);
                    SnapshotFiles.forceDirectory(directory);
                }
                SnapshotFiles.requireDirectory(payload);
                if (!SnapshotPayload.hasFiles(payload)) throw new IOException("Expected a world directory in transfer data");
                // 大型复制期间任期可能改变，签发密钥前再次检查。
                worlds.prepareTransfer(worldId, owner, base, true, checkpoint);
                checkInterrupted();
                return new Ticket(keyId, users.issueTransferKey(owner.username(), keyId, payload, false, worldId),
                    RsyncCommand.create(ssh.publicHost(), ssh.publicPort(), ssh.transferUser(), true), hostKey,
                    source == null ? null : source.manifestHash());
            }
        }
    }

    public long commit(String worldId, WorldStore.Identity owner, Long base, String uploadId, String hash)
        throws IOException, WorldAccessException {
        return commit(worldId, owner, base, uploadId, hash, false);
    }

    @SuppressWarnings({"try", "unused"}) // 资源只用于阻止清理活动复制的临时目录。
    public long commit(String worldId, WorldStore.Identity owner, Long base, String uploadId, String hash, boolean checkpoint)
        throws IOException, WorldAccessException {
        if (hash == null || !hash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid manifest hash");
        try (var operation = retention == null ? null : retention.protect(worldId)) {
            synchronized (locks.computeIfAbsent(worldId, ignored -> new Object())) {
                Long published = worlds.committedResult(worldId, owner, uploadId, hash, base, checkpoint);
                if (published != null) return published;
                worlds.prepareTransfer(worldId, owner, base, true, checkpoint);
                Path directory = uploadDirectory(worldId, owner, uploadId, checkpoint);
                if (retention != null) retention.ensureSpace(worlds.directory(), copySize(directory.resolve("payload")));
                Path candidate = worlds.candidateDirectory(worldId, owner).resolve("payload");
                // 旧连接仍可能写入暂存区，私有副本不包含任何共享 inode，也不允许跟随链接。
                SnapshotFiles.copyIsolated(directory.resolve("payload"), candidate, !isWindows());
                SnapshotPayload.verify(candidate, hash);
                // 所有文件及目录都已 force，原子发布前再次检查身份、任期、基础版本。
                long version = worlds.publishSnapshot(worldId, owner, base, uploadId, hash, candidate, checkpoint);
                try {
                    users.revokeTransferKey(keyId(worldId, owner, uploadId, true, checkpoint));
                } catch (IOException failure) {
                    // 已完成发布不能因公钥清理失败改报失败；短期密钥仅能写入旧暂存副本并会自动过期。
                    System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Published upload key cleanup failed");
                }
                if (retention != null) {
                    if (checkpoint) {
                        try {
                            // 当前任期继续有效；已提交的暂存区不需要等任期结束才回收。
                            worlds.retireTemporary(worldId, owner.epoch(), directory, false);
                        } catch (IOException failure) {
                            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Published checkpoint staging cleanup failed");
                        }
                    }
                    retention.requestSweep();
                }
                return version;
            }
        }
    }

    public Long status(String worldId, WorldStore.Identity owner, Long base, String uploadId, String hash) throws WorldAccessException {
        return status(worldId, owner, base, uploadId, hash, false);
    }

    public Long status(String worldId, WorldStore.Identity owner, Long base, String uploadId, String hash, boolean checkpoint) throws WorldAccessException {
        Long version = worlds.committedResult(worldId, owner, uploadId, hash, base, checkpoint);
        if (version == null) worlds.heartbeat(worldId, owner, null);
        return version;
    }

    public void closeDownload(String worldId, WorldStore.Identity owner, String uploadId) throws IOException, WorldAccessException {
        worlds.heartbeat(worldId, owner, null);
        users.revokeTransferKey(keyId(worldId, owner, uploadId, false, false));
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Transfer preparation interrupted");
    }

    private Path uploadDirectory(String worldId, WorldStore.Identity owner, String id, boolean checkpoint) throws IOException {
        WorldStore.validateId(worldId);
        WorldStore.validateId(id);
        Path root = ssh.transferDirectory().toAbsolutePath().normalize();
        Files.createDirectories(root);
        SnapshotFiles.requireDirectory(root);
        String prefix = checkpoint ? "upload-checkpoint-" : "upload-";
        Path path = root.resolve(".sessions")
            .resolve(SnapshotManifest.hash(owner.username().getBytes(StandardCharsets.UTF_8)))
            .resolve(worldId).resolve(Long.toString(owner.epoch())).resolve(prefix + id);
        for (Path current = root; !current.equals(path); ) {
            Path relative = current.relativize(path);
            current = current.resolve(relative.getName(0));
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(current);
            SnapshotFiles.requireDirectory(current);
        }
        Files.setLastModifiedTime(path, java.nio.file.attribute.FileTime.from(java.time.Instant.now()));
        return path;
    }

    private static String keyId(String worldId, WorldStore.Identity owner, String uploadId, boolean upload, boolean checkpoint) {
        return UUID.nameUUIDFromBytes((worldId + ":" + owner.username() + ":" + owner.deviceId() + ":" + owner.sessionId()
            + ":" + owner.epoch() + ":" + uploadId + ":" + upload + (checkpoint ? ":checkpoint" : "")).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private String readHostKey() throws IOException {
        String text;
        try (var input = Files.newInputStream(ssh.hostPublicKeyFile(), LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(8193);
            if (bytes.length > 8192) throw new IOException("SSH host public key is too large");
            text = new String(bytes, StandardCharsets.US_ASCII).strip();
        }
        String[] parts = text.split("\\s+");
        if (parts.length < 2 || !parts[0].equals("ssh-ed25519") || !parts[1].matches("[A-Za-z0-9+/]+={0,2}")) {
            throw new IOException("Configure an Ed25519 SSH host public key");
        }
        return parts[0] + " " + parts[1];
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }

    /** 仅估算复制空间；完整性仍以私有候选副本上的清单和摘要校验为准。 */
    @SuppressWarnings("NullableProblems") // JDK-only 服务端不为文件遍历回调引入外部空值注解。
    private static long copySize(Path source) throws IOException {
        long[] total = {0};
        int[] count = {0};
        Files.walkFileTree(source, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult preVisitDirectory(Path directory, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                SnapshotFiles.requireDirectory(directory);
                check(attrs);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile()) throw new IOException("Nonregular transfer file");
                check(attrs);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            private void check(java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Storage check interrupted");
                if (!attrs.isDirectory()) total[0] = Math.addExact(total[0], attrs.size());
                if (++count[0] > SnapshotPayload.MAX_TRANSFER_ENTRIES || total[0] > SnapshotManifest.MAX_BYTES + SnapshotManifest.MAX_MANIFEST_BYTES)
                    throw new IOException("Transfer exceeds quota");
            }
        });
        return total[0];
    }

}
