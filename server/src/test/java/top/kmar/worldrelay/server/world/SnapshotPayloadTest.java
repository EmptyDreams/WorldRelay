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
        String name = "deep/".repeat(50) + "存档测试存档测试.nbt";
        Files.createDirectories(source.resolve(name).getParent());
        Files.writeString(source.resolve(name), "one");
        Path a = Files.createDirectory(root.resolve("a")), b = Files.createDirectory(root.resolve("b"));
        String first = SnapshotPayload.pack(source, a);
        Files.writeString(source.resolve(name), "two");
        String second = SnapshotPayload.pack(source, b);
        assertNotEquals(first, second);
        Path key = a.relativize(SnapshotPayload.file(a, name));
        assertEquals(key, b.relativize(SnapshotPayload.file(b, name)));
        assertTrue(key.toString().replace('\\', '/').matches("files/[0-9a-f]{2}/[0-9a-f]{62}"));
        assertEquals("one", Files.readString(a.resolve(key)));
        assertEquals("two", Files.readString(b.resolve(key)));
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
        Files.createDirectory(payload.resolve("world"));
        assertThrows(IOException.class, () -> SnapshotPayload.verify(payload, hash));
        Files.delete(payload.resolve("world"));
        Files.writeString(file, "other");
        assertThrows(IOException.class, () -> SnapshotPayload.restore(payload, hash, root.resolve("bad")));
        assertFalse(Files.exists(root.resolve("bad")));
        Files.delete(file);
        assertThrows(IOException.class, () -> SnapshotPayload.verify(payload, hash));
    }

    @Test
    void rejectsDirectoryLayoutEvenWithMatchingManifestWithoutModifyingIt() throws Exception {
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
