package top.kmar.worldrelay.snapshot;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** 清单只记录逻辑路径。本地副本使用原名，传输和服务器快照只映射超限的路径。 */
public final class SnapshotPayload {
    public static final String LAYOUT = "mapped-v1";
    // 逻辑条目之外最多有负载根、world、mapped、manifest.bin。
    public static final int MAX_TRANSFER_ENTRIES = SnapshotManifest.MAX_ENTRIES + 4;
    private static final String WORLD = "world";
    private static final String MAPPED = "mapped";
    // rsync 的 4096 字节路径空间中为两端的绝对目录、前缀和临时后缀留出 1 KiB。
    private static final int MAX_RELATIVE_BYTES = 3072;

    private SnapshotPayload() {}

    private static boolean needsMapping(String name) {
        if (name.getBytes(StandardCharsets.UTF_8).length > MAX_RELATIVE_BYTES) return true;
        for (String part : name.split("/")) {
            if (part.getBytes(StandardCharsets.UTF_8).length > 255) return true;
        }
        return false;
    }

    /** 映射键只取决于原路径。同名文件内容更新时 rsync 能复用上版数据。 */
    public static Path file(Path payload, String name) {
        SnapshotManifest.validatePath(name);
        return payload.resolve(storedName(name, true));
    }

    private static String storedName(String name, boolean transfer) {
        return transfer && needsMapping(name)
            ? MAPPED + "/" + SnapshotManifest.hash(name.getBytes(StandardCharsets.UTF_8))
            : WORLD + "/" + name;
    }

    public static boolean hasFiles(Path payload) {
        return Files.isDirectory(payload.resolve(WORLD), LinkOption.NOFOLLOW_LINKS);
    }

    public static String pack(Path world, Path payload) throws IOException {
        return pack(world, payload, true);
    }

    public static String packLocal(Path world, Path payload) throws IOException {
        return pack(world, payload, false);
    }

    /** 从游戏存档复制一次，同时计算摘要。只向新建的私有目录写入。 */
    private static String pack(Path world, Path payload, boolean transfer) throws IOException {
        SnapshotFiles.requireDirectory(payload);
        if (payload.toAbsolutePath().normalize().startsWith(world.toAbsolutePath().normalize()))
            throw new IOException("Snapshot destination inside world");
        var entries = new ArrayList<SnapshotManifest.Entry>();
        try {
            if (transfer) Files.createDirectory(payload.resolve(MAPPED));
            SnapshotFiles.copyIsolated(world, payload.resolve(WORLD), false, true, new Writer(payload, transfer, entries));
            if (transfer) SnapshotFiles.forceDirectory(payload.resolve(MAPPED));
            entries.sort(Comparator.comparing(SnapshotManifest.Entry::path));
            byte[] bytes = new SnapshotManifest(entries).encode();
            Path file = payload.resolve(SnapshotManifest.FILE_NAME);
            Files.write(file, bytes, StandardOpenOption.CREATE_NEW);
            try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            SnapshotFiles.forceDirectory(payload);
            return SnapshotManifest.hash(bytes);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid world snapshot", failure);
        }
    }

    static final class Writer {
        private final Path payload;
        private final boolean transfer;
        private final List<SnapshotManifest.Entry> entries;

        Writer(Path payload, boolean transfer, List<SnapshotManifest.Entry> entries) {
            this.payload = payload;
            this.transfer = transfer;
            this.entries = entries;
        }

        private String relative(Path path) throws IOException {
            if (entries.size() >= SnapshotManifest.MAX_ENTRIES) throw new IOException("Too many snapshot entries");
            return payload.resolve(WORLD).relativize(path).toString().replace('\\', '/');
        }

        boolean directory(Path path) throws IOException {
            String name = relative(path);
            entries.add(new SnapshotManifest.Entry(name, true, 0, ""));
            // 超限目录只记在清单中，所有后代文件独立映射，空目录也能还原。
            return !transfer || !needsMapping(name);
        }

        void file(Path path, SeekableByteChannel input, long size) throws IOException {
            String name = relative(path);
            Path target = payload.resolve(storedName(name, transfer));
            var digest = SnapshotManifest.digest();
            SnapshotFiles.copyFile(input, target, size, digest);
            entries.add(new SnapshotManifest.Entry(name, false, size, HexFormat.of().formatHex(digest.digest())));
        }
    }

    public static SnapshotManifest verify(Path payload, String hash) throws IOException {
        return verify(payload, hash, true);
    }

    public static SnapshotManifest verifyLocal(Path payload, String hash) throws IOException {
        return verify(payload, hash, false);
    }

    /** 遍历实际目录逐项核销，不能跳过多余的文件、空目录、链接或根会话锁。 */
    @SuppressWarnings("NullableProblems")
    private static SnapshotManifest verify(Path payload, String hash, boolean transfer) throws IOException {
        SnapshotFiles.requireDirectory(payload);
        Path file = payload.resolve(SnapshotManifest.FILE_NAME);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing snapshot manifest");
        var manifest = SnapshotManifest.read(file, hash);
        Map<String, SnapshotManifest.Entry> expected = new HashMap<>();
        for (var entry : manifest.entries()) {
            if (entry.directory() && transfer && needsMapping(entry.path())) continue;
            String key = storedName(entry.path(), transfer);
            if (expected.put(key, entry) != null) throw new IOException("Snapshot key collision");
        }
        Set<String> roots = new HashSet<>(List.of(WORLD, SnapshotManifest.FILE_NAME));
        if (transfer) roots.add(MAPPED);
        try (var children = Files.newDirectoryStream(payload)) {
            for (var child : children) {
                String name = child.getFileName().toString();
                if (!roots.remove(name)) throw new IOException("Unexpected snapshot root entry");
                if (name.equals(SnapshotManifest.FILE_NAME)) continue;
                SnapshotFiles.requireDirectory(child);
                Files.walkFileTree(child, new SimpleFileVisitor<>() {
                    private SnapshotManifest.Entry take(Path path) throws IOException {
                        String relative = payload.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
                        var entry = expected.remove(relative);
                        if (entry == null) throw new IOException("Unexpected snapshot entry");
                        return entry;
                    }

                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        if (!dir.equals(child) && (!take(dir).directory() || attrs.isOther()))
                            throw new IOException("Unexpected snapshot directory");
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                        var entry = take(path);
                        if (entry.directory() || !attrs.isRegularFile() || attrs.size() != entry.size()
                            || !SnapshotFiles.hashFile(path).equals(entry.sha256()))
                            throw new IOException("Snapshot file set or checksum mismatch");
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
        }
        if (!roots.isEmpty() || !expected.isEmpty()) throw new IOException("Missing snapshot entries");
        return manifest;
    }

    /** 只在全新的目标中还原，不允许覆盖已存在的存档。 */
    @SuppressWarnings("unused") // 共享源码在客户端单独编译，服务端 WorldBackups.exportSnapshot 调用此方法。
    public static void restore(Path source, String hash, Path target) throws IOException {
        var manifest = verify(source, hash);
        SnapshotFiles.requireDirectory(target.toAbsolutePath().getParent());
        Files.createDirectory(target);
        for (var entry : manifest.entries()) {
            Path path = target.resolve(entry.path());
            if (entry.directory()) Files.createDirectory(path);
            else {
                try (var input = Files.newByteChannel(file(source, entry.path()), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    SnapshotFiles.copyFile(input, path, entry.size(), null);
                }
            }
        }
        for (var entry : manifest.entries().reversed())
            if (entry.directory()) SnapshotFiles.forceDirectory(target.resolve(entry.path()));
        SnapshotFiles.forceDirectory(target);
        SnapshotFiles.verify(target, manifest);
    }

    /** 上传只操作会话清单中已登记的路径，避免再扫描整棵目录，也不移动无法还原的新增文件。 */
    public static void mapUpload(Path payload, String hash) throws IOException {
        var manifest = verifyLocal(payload, hash);
        var paths = new ArrayList<MappedPath>();
        for (var entry : manifest.entries()) {
            if (needsMapping(entry.path())) paths.add(new MappedPath(entry.path(), entry.directory()));
        }
        mapPaths(payload, paths);
    }

    /** 未完成的下载可能没有完整清单，或上次只还原了一部分，按实际目录继续。 */
    @SuppressWarnings("NullableProblems")
    public static void mapDownload(Path payload) throws IOException {
        SnapshotFiles.requireDirectory(payload);
        Path world = payload.resolve(WORLD);
        var paths = new ArrayList<MappedPath>();
        if (Files.exists(world, LinkOption.NOFOLLOW_LINKS)) {
            SnapshotFiles.requireDirectory(world);
            Files.walkFileTree(world, new SimpleFileVisitor<>() {
                private FileVisitResult add(Path path, boolean directory) throws IOException {
                    String name = world.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
                    if (needsMapping(name)) {
                        if (paths.size() >= SnapshotManifest.MAX_ENTRIES) throw new IOException("Too many mapped entries");
                        paths.add(new MappedPath(name, directory));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isOther() || attrs.isSymbolicLink()) throw new IOException("Invalid download directory");
                    return add(dir, true);
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                    if (!attrs.isRegularFile() || attrs.isOther()) throw new IOException("Nonregular download file");
                    return add(path, false);
                }
            });
        }
        mapPaths(payload, paths);
    }

    private record MappedPath(String name, boolean directory) {}

    private static void mapPaths(Path payload, List<MappedPath> paths) throws IOException {
        Path world = payload.resolve(WORLD);
        Path mapped = payload.resolve(MAPPED);
        if (Files.notExists(mapped, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(mapped);
        SnapshotFiles.requireDirectory(mapped);
        Set<Path> changed = new LinkedHashSet<>();
        // 两种来源都保证父目录在前，反向处理只会删除已被移空的目录。
        for (var entry : paths.reversed()) {
            Path path = world.resolve(entry.name());
            SnapshotFiles.requireDirectory(path.getParent());
            if (entry.directory()) {
                SnapshotFiles.requireDirectory(path);
                Files.delete(path);
                changed.remove(path);
            } else {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing snapshot file");
                moveNew(path, file(payload, entry.name()));
            }
            changed.add(path.getParent());
        }
        SnapshotFiles.forceDirectory(mapped);
        for (Path parent : changed) SnapshotFiles.forceDirectory(parent);
        SnapshotFiles.forceDirectory(payload);
    }

    private static void moveNew(Path source, Path target) throws IOException {
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
    }

    /** 下载必须先核验完整传输布局。上传中断则使用会话固定的清单，允许部分文件已恢复。 */
    public static void finishDownload(Path payload, String hash) throws IOException {
        restoreNames(payload, verify(payload, hash));
    }

    public static void recoverUpload(Path payload, String hash) throws IOException {
        SnapshotFiles.requireDirectory(payload);
        if (Files.notExists(payload.resolve(MAPPED), LinkOption.NOFOLLOW_LINKS)) return;
        restoreNames(payload, SnapshotManifest.read(payload.resolve(SnapshotManifest.FILE_NAME), hash));
    }

    private static void restoreNames(Path payload, SnapshotManifest manifest) throws IOException {
        Path world = payload.resolve(WORLD);
        Path mapped = payload.resolve(MAPPED);
        SnapshotFiles.requireDirectory(world);
        SnapshotFiles.requireDirectory(mapped);
        var changed = new LinkedHashSet<Path>();
        for (var entry : manifest.entries()) {
            if (!needsMapping(entry.path())) continue;
            Path target = world.resolve(entry.path());
            SnapshotFiles.requireDirectory(target.getParent());
            if (entry.directory()) {
                if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(target);
                SnapshotFiles.requireDirectory(target);
            } else {
                Path source = file(payload, entry.path());
                if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) moveNew(source, target);
                else if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Missing mapped file");
            }
            changed.add(target.getParent());
        }
        for (Path parent : changed.reversed()) SnapshotFiles.forceDirectory(parent);
        Files.delete(mapped);
        SnapshotFiles.forceDirectory(payload);
    }

    /** 服务端上传铺底使用独立副本，校验通过后才允许 rsync 修改。 */
    @SuppressWarnings("unused") // 共享源码在客户端单独编译，服务端 WorldTransfers.begin 调用此方法。
    public static void copyVerified(Path source, String hash, Path destination) throws IOException {
        SnapshotFiles.copyIsolated(source, destination, false);
        verify(destination, hash);
    }
}
