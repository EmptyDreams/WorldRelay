package top.kmar.mc.worldreplay.client;

import com.sun.net.httpserver.HttpServer;
import net.minecraft.util.DirectoryLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.kmar.mc.worldreplay.sync.RsyncMode;
import top.kmar.worldrelay.snapshot.SnapshotPayload;
import top.kmar.worldrelay.snapshot.SnapshotFiles;
import top.kmar.worldrelay.snapshot.SnapshotManifest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SharedWorldSyncTest {

    @TempDir
    Path game;

    @Test
    void automaticCheckpointWaitsForAFullIntervalAfterResetOrPolicyChange() {
        var schedule = new SharedWorldCheckpoint.Schedule();
        assertFalse(schedule.due(0, 10_000));
        assertFalse(schedule.due(1, 20_000));
        assertFalse(schedule.due(1, 79_999));
        assertTrue(schedule.due(1, 80_000));
        schedule.reset();
        assertFalse(schedule.due(1, 170_000));
        assertFalse(schedule.due(2, 200_000));
        assertFalse(schedule.due(2, 319_999));
        assertTrue(schedule.due(2, 320_000));
        assertFalse(schedule.due(0, 500_000));
        assertFalse(schedule.due(2, 510_000));
    }

    private LocalWorldSession stopped() {
        return new LocalWorldSession(UUID.randomUUID().toString(), UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            UUID.randomUUID().toString(), 2, LocalWorldSession.Stage.STOPPED, "world", 7L, null, null);
    }

    /** 停服只写清单，后续重试必须拒绝与原清单不同的内容。 */
    @Test
    void onlyStoppedWorldsCanPrepareAnUploadAndChangesInvalidateItsManifest() throws Exception {
        var session = stopped();
        assertFalse(session.with(LocalWorldSession.Stage.PREPARING, null).canOpenCreation());
        assertFalse(session.with(LocalWorldSession.Stage.PREPARING, null).canCancel());
        var store = new LocalWorldSessionStore(game, "https://relay:443", "Alice", UUID.randomUUID(), session.worldId());
        Path world = Files.createDirectory(store.saves(2).resolve("world"));
        Files.writeString(world.resolve("level.dat"), "first-save");
        Files.writeString(world.resolve("session.lock"), "local-lock");
        Files.writeString(Files.createDirectory(world.resolve("mod-data")).resolve("session.lock"), "mod-owned-data");
        assertThrows(IOException.class, () -> SharedWorldSync.prepareUpload(session.with(LocalWorldSession.Stage.STARTED, "world"), store));
        assertThrows(IOException.class, () -> SharedWorldSync.prepareUpload(session.with(LocalWorldSession.Stage.STOPPING, "world"), store));
        LocalWorldSession uploading;
        try (DirectoryLock ignored = DirectoryLock.create(world)) {
            uploading = SharedWorldSync.prepareUpload(session, store);
        }
        store.write(uploading);
        assertEquals(uploading, store.read());
        assertEquals(7L, uploading.baseVersion());
        Path payload = store.transfer(2, "upload");
        assertFalse(SnapshotPayload.hasFiles(payload));
        var manifest = SnapshotManifest.read(payload.resolve("manifest.bin"), uploading.manifestHash());
        SnapshotFiles.verify(world, manifest);
        assertFalse(manifest.entries().stream().anyMatch(entry -> entry.path().equals("session.lock")));
        assertTrue(manifest.entries().stream().anyMatch(entry -> entry.path().equals("mod-data/session.lock")));
        Files.writeString(world.resolve("level.dat"), "later-work-copy");
        assertEquals(uploading, SharedWorldSync.prepareUpload(uploading, store));
        assertThrows(IOException.class, () -> SnapshotFiles.verify(world, manifest));
        Files.delete(world.resolve("session.lock"));
        Files.move(world, payload.resolve("world"));
        assertThrows(IOException.class, () -> SnapshotPayload.mapUpload(payload, uploading.manifestHash()));
        assertFalse(Files.exists(payload.resolve("mapped")));
        assertEquals("later-work-copy", Files.readString(payload.resolve("world/level.dat")));
    }

    /** 验证提交成功响应丢失后可查询确认，无需重新抢锁或启动 rsync。 */
    @Test
    void lostSuccessfulCommitResponseIsConfirmedWithoutStartingRsyncOrReacquiring() throws Exception {
        var stopped = stopped();
        var store = new LocalWorldSessionStore(game, "https://relay:443", "Alice", UUID.randomUUID(), stopped.worldId());
        Path world = Files.createDirectory(store.saves(2).resolve("world"));
        Path level = Files.writeString(world.resolve("level.dat"), "saved");
        Path original = Files.createLink(game.resolve("same-file"), level);
        var session = SharedWorldSync.prepareUpload(stopped, store);
        store.write(session);
        Path payload = store.transfer(2, "upload");
        Files.move(world, payload.resolve("world"));
        SnapshotPayload.mapUpload(payload, session.manifestHash());
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger queries = new AtomicInteger();
        server.createContext("/api/v1/worlds/commit-status", exchange -> {
            try (exchange) {
                String body = queries.incrementAndGet() == 1 ? "{\"pending\":true}" :
                    "{\"worldId\":\"" + session.worldId() + "\",\"epoch\":2,\"uploadId\":\"" + session.uploadId()
                        + "\",\"manifestHash\":\"" + session.manifestHash() + "\",\"version\":8}";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(queries.get() == 1 ? 202 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var settings = new ClientConnectionSettings("http://127.0.0.1", server.getAddress().getPort(), "token",
                RsyncMode.CUSTOM, game.resolve("nonexistent-rsync").toString(), game.resolve("nonexistent-ssh").toString());
            SharedWorldSync.upload(game, settings, "Alice", session, store);
            assertEquals(2, queries.get());
            assertFalse(Files.exists(store.root().resolve("tmp")));
            assertNotNull(store.cache());
            assertTrue(Files.isSameFile(original, payload.resolve("world/level.dat")));
            SnapshotPayload.verifyLocal(payload, session.manifestHash());
        } finally {
            server.stop(0);
        }
    }

    /** 运行中副本跳过根会话锁，原文件变化后仍是同一份上传内容。 */
    @Test
    void liveCopyIsIndependentAndFileStateDetectsSameSizeChanges() throws Exception {
        Path world = Files.createDirectory(game.resolve("live"));
        Path level = Files.writeString(world.resolve("level.dat"), "a");
        Files.writeString(world.resolve("session.lock"), "active");
        var initial = SharedWorldCheckpoint.fileState(world);
        Path payload = game.resolve("checkpoint");
        String hash;
        try (DirectoryLock ignored = DirectoryLock.create(world)) {
            hash = SharedWorldCheckpoint.copy(world, payload);
        }
        Files.writeString(level, "b");
        Files.setLastModifiedTime(level, FileTime.from(Instant.EPOCH.plusSeconds(60)));
        assertNotEquals(initial, SharedWorldCheckpoint.fileState(world));
        assertFalse(Files.exists(SnapshotPayload.file(payload, "session.lock")));
        SnapshotPayload.verify(payload, hash);
        assertEquals("a", Files.readString(SnapshotPayload.file(payload, "level.dat")));
    }

    /** 回执可跨客户端进程恢复，保留房主会话并推进同一任期的基础版本。 */
    @Test
    void checkpointReceiptAdvancesBaseWithoutCreatingAStoppedUpload() throws Exception {
        var pending = new LocalWorldSession.Checkpoint(UUID.randomUUID().toString(), "c".repeat(64));
        var session = stopped().with(LocalWorldSession.Stage.STARTED, "world").withCheckpoint(pending, 7L);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/worlds/checkpoint-status", exchange -> {
            try (exchange) {
                String body = "{\"worldId\":\"" + session.worldId() + "\",\"epoch\":2,\"uploadId\":\"" + pending.uploadId()
                    + "\",\"manifestHash\":\"" + pending.manifestHash() + "\",\"version\":8}";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var settings = new ClientConnectionSettings("http://127.0.0.1", server.getAddress().getPort(), "token",
                RsyncMode.CUSTOM, game.resolve("nonexistent-rsync").toString(), game.resolve("nonexistent-ssh").toString());
            var store = new LocalWorldSessionStore(game, settings.serverUri().toString(), "Alice", UUID.randomUUID(), session.worldId());
            store.write(session);
            var confirmed = SharedWorldSync.uploadCheckpoint(game, settings, "Alice", store.read(), store, new WorldTransferProgress());
            assertNull(confirmed.checkpoint());
            assertEquals(8L, confirmed.baseVersion());
            assertEquals(session.epoch(), confirmed.epoch());
            assertEquals(session.sessionId(), confirmed.sessionId());
            assertEquals(LocalWorldSession.Stage.STARTED, confirmed.stage());
            assertEquals(8L, confirmed.with(LocalWorldSession.Stage.STOPPED, "world").baseVersion());
        } finally {
            server.stop(0);
        }
    }

}
