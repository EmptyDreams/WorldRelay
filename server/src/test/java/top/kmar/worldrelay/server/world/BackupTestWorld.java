package top.kmar.worldrelay.server.world;

import top.kmar.worldrelay.snapshot.SnapshotPayload;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotNull;

record BackupTestWorld(Path root, String world, String first, String second) {

    static String id() {
        return UUID.randomUUID().toString();
    }

    static BackupTestWorld create(Path root) throws Exception {
        try (var store = WorldStore.open(root)) {
            var created = store.create("管理恢复测试");
            assertNotNull(created);
            String first = save(store, created.worldId(), "first-world");
            String second = save(store, created.worldId(), "second-world");
            return new BackupTestWorld(root, created.worldId(), first, second);
        }
    }

    static WorldStore.Identity acquire(WorldStore store, String world) throws Exception {
        String device = id();
        var view = store.acquire(world, "Dev", device, id()).view();
        return new WorldStore.Identity("Dev", device, view.sessionId(), view.epoch());
    }

    static String level(Path payload, String data) throws java.io.IOException {
        Path source = Files.createTempDirectory(payload.getParent(), "source-");
        Files.writeString(source.resolve("level.dat"), data);
        String hash = SnapshotPayload.pack(source, Files.createDirectory(payload));
        WorldRetention.deleteTree(source);
        return hash;
    }

    static String save(WorldStore store, String world, String data) throws Exception {
        var owner = acquire(store, world);
        Long base = store.heartbeat(world, owner, null).baseVersion();
        store.stop(world, owner, WorldStore.StopStage.BEGIN, base);
        store.prepareTransfer(world, owner, base, true);
        Path candidate = store.candidateDirectory(world, owner).resolve("payload");
        Path source = Files.createTempDirectory(candidate.getParent(), "source-");
        Files.createDirectories(source.resolve("mod-data/empty"));
        Files.writeString(source.resolve("level.dat"), data);
        Files.writeString(source.resolve("mod-data/train.dat"), data + "-train");
        String hash = SnapshotPayload.pack(source, Files.createDirectory(candidate));
        WorldRetention.deleteTree(source);
        String upload = id();
        store.publishSnapshot(world, owner, base, upload, hash, candidate);
        return upload;
    }

    Path directory() {
        return root.resolve(world);
    }

    Path snapshot(String upload) {
        return directory().resolve("snapshots").resolve(upload);
    }

    Path metadata() {
        return directory().resolve("world.json");
    }

}
