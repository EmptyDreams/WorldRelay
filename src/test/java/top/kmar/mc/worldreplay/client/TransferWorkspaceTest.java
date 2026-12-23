package top.kmar.mc.worldreplay.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import top.kmar.mc.worldreplay.sync.BundledRsync;
import top.kmar.mc.worldreplay.sync.RsyncMode;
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
            Files.createDirectory(first.payload);
            Files.writeString(first.payload.resolve("unfinished"), "partial");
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
        assertThrows(IOException.class, () -> SnapshotPayload.prepareUpload(cache, hash, base.resolve("bad-upload")));

        Path partial = base.resolve("partial");
        SnapshotPayload.seedDownload(cache, partial);
        assertEquals("retained", Files.readString(partial.resolve("world/other.dat")));
        assertThrows(IOException.class, () -> SnapshotPayload.finishDownload(partial, hash));
        Path retry = base.resolve("retry");
        SnapshotPayload.seedDownload(partial, retry);
        Files.writeString(retry.resolve("world/level.dat"), "level");
        assertThrows(IOException.class, () -> SnapshotPayload.verifyLocal(retry, hash));
        SnapshotPayload.finishDownload(retry, hash);
        SnapshotPayload.verifyLocal(retry, hash);
        assertFalse(Files.exists(cache.resolve("world/level.dat")));
        assertFalse(Files.exists(partial.resolve("world/level.dat")));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void bundledCwRsyncKeepsOriginalPathsAndOnlyMapsOverflowInWorkspace() throws Exception {
        Path game = base.resolve("game");
        assertEquals(game.getRoot().resolve(".worldrelay"), settings("").temporaryRoot(game));
        Path world = Files.createDirectories(game.resolve("nested/".repeat(36)).resolve("world"));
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
        Path durable = Files.createDirectory(game.resolve("snapshot"));
        String hash = SnapshotPayload.packLocal(world, durable);
        SnapshotPayload.verifyLocal(durable, hash);
        assertTrue(Files.exists(durable.resolve("world").resolve(other)));
        assertFalse(Files.exists(durable.resolve("mapped")));
        Path cache = Files.createDirectory(game.resolve("cache"));
        try (var work = TransferWorkspace.open(game, settings(base.resolve("测试 temp").toString()))) {
            SnapshotPayload.prepareUpload(durable, hash, work.payload);
            SnapshotPayload.verify(work.payload, hash);
            assertTrue(Files.exists(work.payload.resolve("world").resolve(name)));
            assertTrue(Files.exists(work.payload.resolve("world").resolve(limit)));
            assertFalse(Files.exists(work.payload.resolve("world").resolve(other)));
            assertFalse(Files.exists(work.payload.resolve("world").resolve(longDirectory)));
            try (var mapped = Files.list(work.payload.resolve("mapped"))) {
                assertEquals(2, mapped.count());
            }
            var tools = BundledRsync.extract(work.root);
            var process = new ProcessBuilder(tools.rsync().toString(), "-rt", "--no-inc-recursive",
                "--checksum", "--no-whole-file", "--partial", "--delete-delay", "--", "./data/", "./received/")
                .directory(work.root.toFile()).redirectErrorStream(true).start();
            try {
                assertTrue(process.waitFor(20, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));
            } finally {
                process.destroyForcibly();
            }
            Path received = work.root.resolve("received");
            SnapshotPayload.finishDownload(received, hash);
            TransferWorkspace.installDownload(received, cache);
        }
        SnapshotPayload.verifyLocal(cache, hash);
        assertFalse(Files.exists(cache.resolve("mapped")));
        Path restored = cache.resolve("world");
        assertEquals("content", Files.readString(restored.resolve(name)));
        assertEquals("long", Files.readString(restored.resolve(other)));
        assertTrue(Files.isDirectory(restored.resolve(longDirectory + "/empty")));
        assertEquals("child", Files.readString(restored.resolve(longDirectory + "/data")));
        assertEquals("255 bytes", Files.readString(restored.resolve(limit)));
        Path seed = game.resolve("seed");
        SnapshotPayload.seedDownload(cache, seed);
        SnapshotPayload.verify(seed, hash);
        assertEquals("long", Files.readString(SnapshotPayload.file(seed, other)));
    }
}
