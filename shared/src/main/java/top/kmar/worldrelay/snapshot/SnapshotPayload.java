package top.kmar.worldrelay.snapshot;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** 清单始终描述真实存档。传输文件按路径分桶，同一路径的内容变化仍可使用 rsync 增量。 */
public final class SnapshotPayload {
    // 文件之外包括 256 个桶、files、manifest.bin 和负载根目录。
    public static final int MAX_TRANSFER_ENTRIES = SnapshotManifest.MAX_ENTRIES + 256 + 3;

    private SnapshotPayload() {}

    public static Path file(Path payload, String name) {
        SnapshotManifest.validatePath(name);
        String key = SnapshotManifest.hash(name.getBytes(StandardCharsets.UTF_8));
        return payload.resolve("files").resolve(key.substring(0, 2)).resolve(key.substring(2));
    }

    public static boolean hasFiles(Path payload) {
        return Files.isDirectory(payload.resolve("files"), LinkOption.NOFOLLOW_LINKS);
    }

    /** 仅写入调用方新建的私有目录。目录条目仅写入清单，普通文件一次读完并计算摘要。 */
    public static String pack(Path world, Path payload) throws IOException {
        SnapshotManifest manifest = capture(world, payload);
        byte[] bytes = manifest.encode();
        Files.write(payload.resolve(SnapshotManifest.FILE_NAME), bytes, StandardOpenOption.CREATE_NEW);
        forceManifest(payload);
        return SnapshotManifest.hash(bytes);
    }

    private static SnapshotManifest capture(Path world, Path payload) throws IOException {
        SnapshotFiles.requireDirectory(payload);
        if (payload.toAbsolutePath().normalize().startsWith(world.toAbsolutePath().normalize()))
            throw new IOException("Snapshot destination inside world");
        Writer writer = new Writer(payload);
        try {
            SnapshotFiles.copyIsolated(world, writer.root, false, true, writer);
            for (Path bucket : writer.buckets) SnapshotFiles.forceDirectory(bucket);
            SnapshotFiles.forceDirectory(writer.root);
            writer.entries.sort(Comparator.comparing(SnapshotManifest.Entry::path));
            return new SnapshotManifest(writer.entries);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid world snapshot", failure);
        }
    }

    static final class Writer {
        private final Path root;
        private final Set<Path> buckets = new HashSet<>();
        private final List<SnapshotManifest.Entry> entries = new ArrayList<>();

        Writer(Path payload) {
            root = payload.resolve("files");
        }

        private String relative(Path path) throws IOException {
            if (entries.size() >= SnapshotManifest.MAX_ENTRIES) throw new IOException("Too many snapshot entries");
            return root.relativize(path).toString().replace('\\', '/');
        }

        void directory(Path path) throws IOException {
            entries.add(new SnapshotManifest.Entry(relative(path), true, 0, ""));
        }

        void file(Path path, SeekableByteChannel input, long size) throws IOException {
            String name = relative(path);
            Path target = SnapshotPayload.file(root.getParent(), name);
            if (buckets.add(target.getParent())) Files.createDirectory(target.getParent());
            var digest = SnapshotManifest.digest();
            SnapshotFiles.copyFile(input, target, size, digest);
            entries.add(new SnapshotManifest.Entry(name, false, size, HexFormat.of().formatHex(digest.digest())));
        }
    }

    private static void forceManifest(Path payload) throws IOException {
        try (var channel = FileChannel.open(payload.resolve(SnapshotManifest.FILE_NAME), StandardOpenOption.WRITE)) {
            channel.force(true);
        }
        SnapshotFiles.forceDirectory(payload);
    }

    /** 校验精确文件集合，包括多余的空桶、混合格式、链接和未在清单声明的内容。 */
    public static SnapshotManifest verify(Path payload, String hash) throws IOException {
        SnapshotFiles.requireDirectory(payload);
        try (var paths = Files.list(payload)) {
            var expected = List.of("files", SnapshotManifest.FILE_NAME);
            if (!paths.map(p -> p.getFileName().toString()).sorted().toList().equals(expected))
                throw new IOException("Expected a flat-v1 snapshot with files/ and manifest.bin");
        }
        Path manifest = payload.resolve(SnapshotManifest.FILE_NAME);
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing snapshot manifest");
        var result = SnapshotManifest.read(manifest, hash);
        Map<String, Map<String, SnapshotManifest.Entry>> expected = new HashMap<>();
        for (var entry : result.entries()) {
            if (entry.directory()) continue;
            Path path = file(payload, entry.path());
            var bucket = expected.computeIfAbsent(path.getParent().getFileName().toString(), ignored -> new HashMap<>());
            if (bucket.put(path.getFileName().toString(), entry) != null) throw new IOException("Snapshot key collision");
        }
        Path files = payload.resolve("files");
        SnapshotFiles.requireDirectory(files);
        try (var buckets = Files.newDirectoryStream(files)) {
            for (var bucket : buckets) {
                var members = expected.remove(bucket.getFileName().toString());
                if (members == null) throw new IOException("Unexpected snapshot bucket");
                SnapshotFiles.requireDirectory(bucket);
                try (var items = Files.newDirectoryStream(bucket)) {
                    for (var item : items) {
                        var entry = members.remove(item.getFileName().toString());
                        if (entry == null || !Files.isRegularFile(item, LinkOption.NOFOLLOW_LINKS)
                            || Files.size(item) != entry.size() || !SnapshotFiles.hashFile(item).equals(entry.sha256()))
                            throw new IOException("Snapshot file set or checksum mismatch");
                    }
                }
                if (!members.isEmpty()) throw new IOException("Missing snapshot file");
            }
        }
        if (!expected.isEmpty()) throw new IOException("Missing snapshot bucket");
        return result;
    }

    /** 只在全新目录中还原；目标文件系统不能表示某个路径时终止，绝不改名或覆盖。 */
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

    /** 传输只使用独立副本，校验通过后才将其暴露给 rsync。 */
    public static void copyVerified(Path source, String hash, Path destination) throws IOException {
        SnapshotFiles.copyIsolated(source, destination, false);
        verify(destination, hash);
    }
}
