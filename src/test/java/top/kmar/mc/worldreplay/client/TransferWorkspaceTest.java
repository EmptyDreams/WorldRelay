package top.kmar.mc.worldreplay.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import top.kmar.mc.worldreplay.sync.BundledRsync;
import top.kmar.mc.worldreplay.sync.RsyncMode;
import top.kmar.worldrelay.snapshot.SnapshotFiles;
import top.kmar.worldrelay.snapshot.SnapshotManifest;
import top.kmar.worldrelay.snapshot.SnapshotPayload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TransferWorkspaceTest {
    @TempDir Path base;

    private ClientConnectionSettings settings(String temp) {
        return ClientConnectionSettings.fromInput("localhost", "443", "token", RsyncMode.defaultMode(), "", "", temp);
    }

    @Test
    void defaultsAndCustomFolderRoundTripWithoutMovingRecoveryData() throws Exception {
        Path game = Files.createDirectory(base.resolve("game"));
        Path config = game.resolve("config/worldrelay-client.json");
        Path custom = Files.createDirectory(base.resolve("custom temp"));
        var original = settings(custom.toString());
        original.save(config);
        assertEquals(original, ClientConnectionSettings.load(config));
        assertEquals(custom, original.temporaryRoot(game));
        var old = com.google.gson.JsonParser.parseString(Files.readString(config)).getAsJsonObject();
        old.remove("temporaryDirectory");
        Files.writeString(config, old.toString());
        assertEquals("", ClientConnectionSettings.load(config).temporaryDirectory());
        assertThrows(IllegalArgumentException.class, () -> settings("relative/path"));
        Path unrelated = Files.writeString(custom.resolve("keep"), "other");
        Path stage;
        try (var first = TransferWorkspace.open(game, original);
             var second = TransferWorkspace.open(game, original)) {
            stage = first.root;
            assertTrue(stage.startsWith(custom));
            assertNotEquals(stage, second.root);
            Files.writeString(first.root.resolve("unfinished"), "partial");
        }
        assertFalse(Files.exists(stage));
        assertEquals("other", Files.readString(unrelated));
        assertWorkspaceUnavailable(game, unrelated);
        assertWorkspaceUnavailable(game, game.resolve("worldrelay/subdir"));
    }

    private void assertWorkspaceUnavailable(Path game, Path directory) {
        var config = settings(directory.toString());
        assertThrows(TransferWorkspace.Unavailable.class, () -> TransferWorkspace.open(game, config).close());
    }

    @Test
    void missingLevelCanBeRepairedAndPartialCopiesCannotBecomeLocalSnapshots() throws Exception {
        Path world = Files.createDirectory(base.resolve("input"));
        Files.writeString(world.resolve("level.dat"), "level");
        Files.writeString(world.resolve("other.dat"), "retained");
        Path cache = Files.createDirectory(base.resolve("cache"));
        String hash = SnapshotPayload.packLocal(world, cache);
        Files.delete(cache.resolve("world/level.dat"));
        assertThrows(IOException.class, () -> SnapshotPayload.verifyLocal(cache, hash));
        SnapshotPayload.mapDownload(cache);
        assertEquals("retained", Files.readString(cache.resolve("world/other.dat")));
        assertThrows(IOException.class, () -> SnapshotPayload.finishDownload(cache, hash));
        SnapshotPayload.mapDownload(cache);
        Files.writeString(cache.resolve("world/level.dat"), "level");
        assertThrows(IOException.class, () -> SnapshotPayload.verifyLocal(cache, hash));
        SnapshotPayload.finishDownload(cache, hash);
        SnapshotPayload.verifyLocal(cache, hash);
    }

    @Test
    void interruptedRenamesAreReversibleWithoutOverwritingConflicts() throws Exception {
        Path payload = Files.createDirectory(base.resolve("payload"));
        Path world = Files.createDirectory(payload.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "level");
        String deep = ("ab" + "路".repeat(63) + "/").repeat(16);
        Files.createDirectories(world.resolve(deep + "empty"));
        String name = deep + "state.dat";
        Path original = Files.writeString(world.resolve(name), "keep");
        byte[] manifest = SnapshotFiles.scan(world).encode();
        String hash = SnapshotManifest.hash(manifest);
        Files.write(payload.resolve("manifest.bin"), manifest);
        Path mapped = SnapshotPayload.file(payload, name);
        Files.createDirectory(payload.resolve("mapped"));
        Files.move(original, mapped);
        assertThrows(IOException.class, () -> SnapshotPayload.recoverUpload(payload, "0".repeat(64)));
        assertEquals("keep", Files.readString(mapped));
        Files.writeString(original, "conflict");
        assertThrows(IOException.class, () -> SnapshotPayload.recoverUpload(payload, hash));
        assertEquals("conflict", Files.readString(original));
        assertEquals("keep", Files.readString(mapped));
        Files.delete(original);
        SnapshotPayload.recoverUpload(payload, hash);
        SnapshotPayload.verifyLocal(payload, hash);
        SnapshotPayload.mapUpload(payload, hash);
        assertFalse(Files.exists(world.resolve(deep + "empty")));
        Files.move(mapped, original); // 模拟下载在部分还原后中断。
        SnapshotPayload.mapDownload(payload);
        SnapshotPayload.finishDownload(payload, hash);
        SnapshotPayload.verifyLocal(payload, hash);
        assertTrue(Files.isDirectory(world.resolve(deep + "empty")));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void bundledCwRsyncTransfersMappedWorldDirectlyAndRestoresOriginalFiles() throws Exception {
        Path game = base.resolve("game");
        assertEquals(game.getRoot().resolve(".worldrelay"), settings("").temporaryRoot(game));
        Path durable = Files.createDirectories(game.resolve("nested/".repeat(36)));
        Path world = Files.createDirectory(durable.resolve("world"));
        String name = "mod/".repeat(55) + "中文 测试🚃.nbt";
        Files.createDirectories(world.resolve(name).getParent());
        Files.writeString(world.resolve(name), "content");
        Files.writeString(world.resolve("level.dat"), "level");
        String other = "存".repeat(120) + ".nbt";
        Files.writeString(world.resolve(other), "long");
        String longDirectory = "目".repeat(86);
        Files.createDirectories(world.resolve(longDirectory + "/empty"));
        Files.writeString(world.resolve(longDirectory + "/data"), "child");
        String limit = "测".repeat(85);
        Files.writeString(world.resolve(limit), "255 bytes");
        assertTrue(world.resolve(other).toString().length() > 260);
        byte[] bytes = SnapshotFiles.scan(world).encode();
        String hash = SnapshotManifest.hash(bytes);
        Files.write(durable.resolve("manifest.bin"), bytes);
        Path same = Files.createLink(base.resolve("identity"), world.resolve(other));
        SnapshotPayload.verifyLocal(durable, hash);
        assertTrue(Files.exists(durable.resolve("world").resolve(other)));
        assertFalse(Files.exists(durable.resolve("mapped")));
        Path cache = Files.createDirectory(game.resolve("cache"));
        try (var work = TransferWorkspace.open(game, settings(base.resolve("测试 temp").toString()))) {
            SnapshotPayload.mapUpload(durable, hash);
            assertTrue(Files.isSameFile(same, SnapshotPayload.file(durable, other)));
            SnapshotPayload.verify(durable, hash);
            assertTrue(Files.exists(durable.resolve("world").resolve(name)));
            assertTrue(Files.exists(durable.resolve("world").resolve(limit)));
            assertFalse(Files.exists(durable.resolve("world").resolve(other)));
            assertFalse(Files.exists(durable.resolve("world").resolve(longDirectory)));
            try (var mapped = Files.list(durable.resolve("mapped"))) {
                assertEquals(2, mapped.count());
            }
            var tools = BundledRsync.extract(game);
            String path = durable.toString().replace('\\', '/');
            String from = "/cygdrive/" + Character.toLowerCase(path.charAt(0)) + path.substring(2) + "/";
            var process = new ProcessBuilder(tools.rsync().toString(), "-rt", "--no-inc-recursive",
                "--checksum", "--no-whole-file", "--partial", "--delete-delay", "--", from, "./received/")
                .directory(work.root.toFile()).redirectErrorStream(true).start();
            try {
                assertTrue(process.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
            } finally {
                process.destroyForcibly();
            }
            Path received = work.root.resolve("received");
            SnapshotPayload.finishDownload(received, hash);
            Files.move(received.resolve("world"), cache.resolve("world"));
            Files.move(received.resolve("manifest.bin"), cache.resolve("manifest.bin"));
            SnapshotPayload.recoverUpload(durable, hash);
            assertTrue(Files.isSameFile(same, world.resolve(other)));
            SnapshotPayload.verifyLocal(durable, hash);
        }
        SnapshotPayload.verifyLocal(cache, hash);
        assertFalse(Files.exists(cache.resolve("mapped")));
        Path restored = cache.resolve("world");
        assertEquals("content", Files.readString(restored.resolve(name)));
        assertEquals("long", Files.readString(restored.resolve(other)));
        assertTrue(Files.isDirectory(restored.resolve(longDirectory + "/empty")));
        assertEquals("child", Files.readString(restored.resolve(longDirectory + "/data")));
        assertEquals("255 bytes", Files.readString(restored.resolve(limit)));
    }
}
