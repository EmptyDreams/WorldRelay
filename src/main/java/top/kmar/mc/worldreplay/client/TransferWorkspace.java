package top.kmar.mc.worldreplay.client;

import top.kmar.mc.worldreplay.WorldRelay;
import top.kmar.mc.worldreplay.sync.RsyncTransfer;
import top.kmar.worldrelay.snapshot.SnapshotFiles;

import java.io.IOException;
import java.nio.file.*;

/** 每次传输独占短路径。此目录可以随时丢弃，绝不在用户选择的父目录上执行 rsync --delete。 */
final class TransferWorkspace implements AutoCloseable {
    final Path root;
    final Path payload;

    private TransferWorkspace(Path root) {
        this.root = root;
        this.payload = root.resolve("data");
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

    /** 在目标盘先备齐新内容；跨盘时不依赖非原子移动。目标仅为该任期的可重建下载缓存。 */
    static void installDownload(Path source, Path download) throws IOException {
        Path temporary = Files.createTempDirectory(download.getParent(), ".received-");
        Path ready = temporary.resolve("ready");
        try {
            Files.move(source, ready, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException differentVolume) {
            SnapshotFiles.copyIsolated(source, ready, false);
        }
        Path previous = temporary.resolve("previous");
        Files.move(download, previous, StandardCopyOption.ATOMIC_MOVE);
        try {
            Files.move(ready, download, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            Files.move(previous, download, StandardCopyOption.ATOMIC_MOVE);
            throw failure;
        }
        LocalWorldCleanup.deleteTree(temporary);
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
