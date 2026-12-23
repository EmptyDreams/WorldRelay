package top.kmar.mc.worldreplay.client;

import top.kmar.mc.worldreplay.WorldRelay;
import top.kmar.mc.worldreplay.sync.RsyncTransfer;
import top.kmar.worldrelay.snapshot.SnapshotFiles;

import java.io.IOException;
import java.nio.file.*;

/** 每次传输独占的短工作目录，存放临时凭据和必要的短路径工具，与存档数据分离。 */
final class TransferWorkspace implements AutoCloseable {
    final Path root;

    private TransferWorkspace(Path root) {
        this.root = root;
    }

    static final class Unavailable extends IOException {
        private Unavailable(Exception cause) {
            super("Cannot create a private transfer workspace", cause);
        }
    }

    static TransferWorkspace open(Path game, ClientConnectionSettings settings) throws Unavailable {
        try {
            return create(game, settings);
        } catch (IOException | SecurityException | InvalidPathException failure) {
            throw new Unavailable(failure);
        }
    }

    private static TransferWorkspace create(Path game, ClientConnectionSettings settings) throws IOException {
        Path parent = settings.temporaryRoot(game).toAbsolutePath().normalize();
        if (parent.startsWith(game.toAbsolutePath().normalize().resolve("worldrelay")))
            throw new IOException("Transfer workspace must be outside managed worlds");
        LocalWorldSessionStore.createDirectories(parent);
        SnapshotFiles.requireDirectory(parent);
        return new TransferWorkspace(RsyncTransfer.privateDirectory(parent, "wr-"));
    }

    @Override
    public void close() {
        try {
            LocalWorldCleanup.deleteTree(root);
        } catch (IOException failure) {
            WorldRelay.LOGGER.warn("Could not remove temporary transfer workspace", failure);
        }
    }
}
