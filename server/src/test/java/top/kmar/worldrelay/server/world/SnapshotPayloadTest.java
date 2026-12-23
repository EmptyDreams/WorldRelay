package top.kmar.worldrelay.server.world;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.kmar.worldrelay.snapshot.SnapshotFiles;
import top.kmar.worldrelay.snapshot.SnapshotManifest;
import top.kmar.worldrelay.snapshot.SnapshotPayload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotPayloadTest {
    @TempDir Path root;

    @Test
    void stableKeysSurviveContentChangesAndRestoreCompleteTree() throws Exception {
        Path source = Files.createDirectory(root.resolve("source"));
        Files.writeString(source.resolve("level.dat"), "level");
        Files.writeString(source.resolve("session.lock"), "not shared");
        Files.createDirectories(source.resolve("mod/empty"));
        Files.writeString(source.resolve("mod/session.lock"), "shared");
        String name = ("deep".repeat(31) + "/").repeat(25) + "存档测试存档测试.nbt";
        Files.createDirectories(source.resolve(name).getParent());
        Files.writeString(source.resolve(name), "one");
        Path a = Files.createDirectory(root.resolve("a")), b = Files.createDirectory(root.resolve("b"));
        String first = SnapshotPayload.pack(source, a);
        Files.writeString(source.resolve(name), "two");
        String second = SnapshotPayload.pack(source, b);
        assertNotEquals(first, second);
        Path key = a.relativize(SnapshotPayload.file(a, name));
        assertEquals(key, b.relativize(SnapshotPayload.file(b, name)));
        assertTrue(key.toString().replace('\\', '/').matches("mapped/[0-9a-f]{64}"));
        assertTrue(Files.isDirectory(a.resolve("world/mod/empty")));
        assertTrue(Files.isRegularFile(a.resolve("world/level.dat")));
        assertEquals("shared", Files.readString(a.resolve("world/mod/session.lock")));
        assertEquals("one", Files.readString(a.resolve(key)));
        assertEquals("two", Files.readString(b.resolve(key)));
        Path wrong = Files.move(b.resolve(key), b.resolve("mapped/" + "0".repeat(64)));
        assertThrows(IOException.class, () -> SnapshotPayload.verify(b, second));
        Files.move(wrong, b.resolve(key));
        Path restored = root.resolve("restored");
        WorldBackups.exportSnapshot(a, first, restored);
        assertEquals("one", Files.readString(restored.resolve(name)));
        assertTrue(Files.isDirectory(restored.resolve("mod/empty")));
        assertFalse(Files.exists(restored.resolve("session.lock")));
        assertEquals("shared", Files.readString(restored.resolve("mod/session.lock")));
        assertThrows(IOException.class, () -> WorldBackups.exportSnapshot(b, second, restored));
        assertThrows(IOException.class, () -> WorldBackups.exportSnapshot(a, first, a.resolve("export")));
        assertThrows(IOException.class, () -> WorldBackups.exportSnapshot(b, first, root.resolve("invalid")));
        assertFalse(Files.exists(root.resolve("invalid")));
        assertEquals("one", Files.readString(restored.resolve(name)));
    }

    @Test
    void originalNamesAndOverflowKeysAreDisjointAndStableAcrossPlatforms() {
        String atLimit = "存".repeat(85);
        String over = atLimit + "a";
        assertEquals(root.resolve("world/mod/" + atLimit), SnapshotPayload.file(root, "mod/" + atLimit));
        assertEquals(root.resolve("world/" + "a".repeat(255)), SnapshotPayload.file(root, "a".repeat(255)));
        String name = over + "/level.dat";
        String key = SnapshotManifest.hash(name.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(root.resolve("mapped/" + key), SnapshotPayload.file(root, name));
        assertEquals(root.resolve("world/mapped/" + key), SnapshotPayload.file(root, "mapped/" + key));
        assertTrue(SnapshotPayload.file(root, over).startsWith(root.resolve("mapped")));
        String deep = ("d".repeat(191) + "/").repeat(15) + "x".repeat(192);
        assertEquals(root.resolve("world/" + deep), SnapshotPayload.file(root, deep));
        assertTrue(SnapshotPayload.file(root, deep + "x").startsWith(root.resolve("mapped")));
    }

    @Test
    void manifestNamesAreIndependentOfHostUtf8ByteLimit() {
        String unicode = "存".repeat(120) + ".nbt";
        assertDoesNotThrow(() -> SnapshotManifest.validatePath(unicode));
        assertThrows(IllegalArgumentException.class, () -> SnapshotManifest.validatePath("x".repeat(256)));
        assertThrows(IllegalArgumentException.class, () -> SnapshotManifest.validatePath("../" + unicode));
        assertThrows(IllegalArgumentException.class, () -> SnapshotManifest.validatePath("\ud800"));
    }

    @Test
    void rejectExtraMissingMixedOrModifiedDataBeforeRestore() throws Exception {
        Path world = Files.createDirectory(root.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "level");
        Path payload = Files.createDirectory(root.resolve("p"));
        String hash = SnapshotPayload.pack(world, payload);
        Path file = SnapshotPayload.file(payload, "level.dat");
        Path extra = Files.writeString(file.resolveSibling("extra"), "extra");
        assertThrows(IOException.class, () -> SnapshotPayload.verify(payload, hash));
        Files.delete(extra);
        Files.createDirectory(payload.resolve("files"));
        assertThrows(IOException.class, () -> SnapshotPayload.verify(payload, hash));
        Files.delete(payload.resolve("files"));
        Path empty = Files.createDirectory(payload.resolve("world/undeclared"));
        assertThrows(IOException.class, () -> SnapshotPayload.verify(payload, hash));
        Files.delete(empty);
        Path lock = Files.writeString(payload.resolve("world/session.lock"), "extra");
        assertThrows(IOException.class, () -> SnapshotPayload.verify(payload, hash));
        Files.delete(lock);
        Path mapped = Files.writeString(payload.resolve("mapped/" + "a".repeat(64)), "extra");
        assertThrows(IOException.class, () -> SnapshotPayload.verify(payload, hash));
        Files.delete(mapped);
        Files.writeString(file, "other");
        assertThrows(IOException.class, () -> SnapshotPayload.restore(payload, hash, root.resolve("bad")));
        assertFalse(Files.exists(root.resolve("bad")));
        Files.delete(file);
        assertThrows(IOException.class, () -> SnapshotPayload.verify(payload, hash));
    }

    @Test
    void rejectsLocalCacheAsTransferEvenWithMatchingManifestWithoutModifyingIt() throws Exception {
        Path old = Files.createDirectory(root.resolve("old"));
        Path world = Files.createDirectory(old.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "old");
        byte[] bytes = SnapshotFiles.scan(world).encode();
        Files.write(old.resolve("manifest.bin"), bytes);
        String hash = SnapshotManifest.hash(bytes);
        assertThrows(IOException.class, () -> SnapshotPayload.verify(old, hash));
        assertThrows(IOException.class, () -> SnapshotPayload.restore(old, hash, root.resolve("restored")));
        assertFalse(Files.exists(root.resolve("restored")));
        assertEquals("old", Files.readString(world.resolve("level.dat")));
        assertArrayEquals(bytes, Files.readAllBytes(old.resolve("manifest.bin")));
    }
}
