package top.kmar.mc.worldreplay.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import top.kmar.mc.worldreplay.sync.BundledRsync;
import top.kmar.mc.worldreplay.sync.RsyncMode;
import top.kmar.worldrelay.snapshot.SnapshotPayload;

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
    @EnabledOnOs(OS.WINDOWS)
    void defaultUsesGameVolumeAndBundledRsyncOnlySeesShortAsciiNames() throws Exception {
        Path game = base.resolve("game");
        assertEquals(game.getRoot().resolve(".worldrelay"), settings("").temporaryRoot(game));
        Path world = Files.createDirectories(game.resolve("nested/".repeat(36)).resolve("world"));
        String name = "mod/empty/存存存存存存.nbt";
        Files.createDirectories(world.resolve(name).getParent());
        Files.writeString(world.resolve(name), "content");
        Files.writeString(world.resolve("level.dat"), "level");
        String other = "存".repeat(120) + ".nbt";
        Files.writeString(world.resolve(other), "long");
        assertTrue(world.resolve(other).toString().length() > 260);
        Path durable = Files.createDirectory(game.resolve("snapshot"));
        String hash = SnapshotPayload.pack(world, durable);
        Path cache = Files.createDirectory(game.resolve("cache"));
        try (var work = TransferWorkspace.open(game, settings(base.resolve("temp").toString()))) {
            SnapshotPayload.copyVerified(durable, hash, work.payload);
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
            TransferWorkspace.installDownload(work.root.resolve("received"), cache);
        }
        Path restored = game.resolve("restored");
        SnapshotPayload.restore(cache, hash, restored);
        assertEquals("content", Files.readString(restored.resolve(name)));
        assertEquals("long", Files.readString(restored.resolve(other)));
    }
}
