package top.kmar.mc.worldreplay.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.util.DirectoryLock;
import org.jetbrains.annotations.Nullable;
import top.kmar.mc.worldreplay.WorldRelay;
import top.kmar.mc.worldreplay.sync.BundledRsync;
import top.kmar.mc.worldreplay.sync.RsyncTools;
import top.kmar.mc.worldreplay.sync.RsyncTransfer;
import top.kmar.worldrelay.snapshot.SnapshotFiles;
import top.kmar.worldrelay.snapshot.SnapshotPayload;
import top.kmar.worldrelay.snapshot.SnapshotManifest;
import top.kmar.worldrelay.sync.RsyncCommand;

import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static top.kmar.mc.worldreplay.client.WorldTransferProgress.Phase.*;

/** rsync 只访问当前任期的受管目录。下载、游戏和停服上传依次接管同一个世界目录。 */
final class SharedWorldSync {

    private SharedWorldSync() {
    }

    static Path download(
        Path game, ClientConnectionSettings settings, String user, LocalWorldSession session,
        LocalWorldSessionStore store
    ) throws IOException {
        return download(game, settings, user, session, store, new WorldTransferProgress());
    }

    static Path download(
        Path game, ClientConnectionSettings settings, String user, LocalWorldSession session,
        LocalWorldSessionStore store, WorldTransferProgress progress
    ) throws IOException {
        if (session.baseVersion() == null || session.stage() != LocalWorldSession.Stage.DOWNLOADING
            || !session.equals(store.read())) throw new IOException("Download intent was not persisted");
        String id = session.sessionId();
        JsonObject ticket = request(settings, user, session, "download", id, null);
        String expected = ClientJson.requiredString(ticket, "manifestHash");
        try {
            Path payload = store.transfer(session.epoch(), "download");
            Path target = store.saves(session.epoch()).resolve(session.folder());
            progress.phase(VERIFYING);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                // 上次可能已完成原子移动。已有工作存档只允许校验，绝不让 --delete 触及它。
                SnapshotFiles.verify(target, SnapshotManifest.read(payload.resolve(SnapshotManifest.FILE_NAME), expected));
            } else {
                seedCache(store, session.epoch(), payload);
                try {
                    SnapshotPayload.verifyLocal(payload, expected);
                } catch (IOException incomplete) {
                    run(game, settings, payload, ticket, Transfer.DOWNLOAD, expected, progress);
                    SnapshotPayload.verifyLocal(payload, expected);
                }
                moveDirectory(payload.resolve("world"), target);
            }
            store.clearCacheIndex();
            store.cleanupAfterCheckpoint();
            return target;
        } finally {
            try {
                request(settings, user, session, "close-download", id, null);
            } catch (IOException ignored) { /* 只读密钥会过期，不改变下载结果。 */ }
        }
    }

    static LocalWorldSession prepareUpload(LocalWorldSession session, LocalWorldSessionStore store) throws IOException {
        if (session.stage() == LocalWorldSession.Stage.UPLOADING) return session;
        if (session.stage() != LocalWorldSession.Stage.STOPPED) throw new IOException("World has not stopped safely");
        Path payload = store.transfer(session.epoch(), "upload");
        if (SnapshotPayload.hasFiles(payload)) throw new IOException("Unexpected pending upload");
        // 此时仍持有 Minecraft 目录锁。先持久化原名清单和会话，再允许修改任何路径。
        Path world = store.saves(session.epoch()).resolve(session.folder());
        byte[] manifest = SnapshotFiles.scan(world).encode();
        LocalWorldSessionStore.atomicWrite(payload.resolve(SnapshotManifest.FILE_NAME), manifest);
        String hash = SnapshotManifest.hash(manifest);
        return session.uploading(UUID.randomUUID().toString(), hash);
    }

    static void upload(
        Path game, ClientConnectionSettings settings, String user, LocalWorldSession session,
        LocalWorldSessionStore store
    ) throws IOException {
        upload(game, settings, user, session, store, new WorldTransferProgress());
    }

    static void upload(
        Path game, ClientConnectionSettings settings, String user, LocalWorldSession session,
        LocalWorldSessionStore store, WorldTransferProgress progress
    ) throws IOException {
        Path payload = store.transfer(session.epoch(), "upload");
        if (session.stage() != LocalWorldSession.Stage.UPLOADING || !session.equals(store.read()))
            throw new IOException("Upload intent was not persisted");
        Path world = store.saves(session.epoch()).resolve(session.folder());
        Path sealed = payload.resolve("world");
        try {
            // 断电可能发生在任意一次重命名之后。清单的摘要来自已经持久化的会话。
            SnapshotPayload.recoverUpload(payload, session.manifestHash());
            boolean published = commitVersion(settings, user, session, "commit-status",
                session.uploadId(), session.manifestHash()) != null;
            if (Files.exists(world, LinkOption.NOFOLLOW_LINKS)) {
                checkUnlocked(world);
                moveDirectory(world, sealed);
            }
            if (published && !SnapshotPayload.hasFiles(payload)) return;
            checkUnlocked(sealed);
            Files.deleteIfExists(sealed.resolve("session.lock"));
            if (published) {
                SnapshotPayload.verifyLocal(payload, session.manifestHash());
            } else {
                WorldOwnershipClient.command(settings, user, session, "stop", "BEGIN");
                transferUpload(game, settings, user, session, payload, session.uploadId(), session.manifestHash(), false, progress);
            }
            cacheSnapshot(store, session);
        } catch (IOException | RuntimeException failure) {
            // 失败时还原工作存档，以便重试、导出或在任期失效后选择本地恢复。
            try {
                SnapshotPayload.recoverUpload(payload, session.manifestHash());
                if (Files.notExists(world, LinkOption.NOFOLLOW_LINKS) && SnapshotPayload.hasFiles(payload)) {
                    checkUnlocked(sealed);
                    moveDirectory(sealed, world);
                }
            } catch (IOException recovery) {
                failure.addSuppressed(recovery);
            }
            throw failure;
        }
    }

    static LocalWorldSession confirmCheckpoint(ClientConnectionSettings settings, String user, LocalWorldSession session)
        throws IOException {
        var pending = session.checkpoint();
        if (pending == null) return session;
        try {
            Long published = commitVersion(settings, user, session, "checkpoint-status", pending.uploadId(), pending.manifestHash());
            return published == null ? session : session.withCheckpoint(null, published);
        } catch (WorldOwnershipClient.RequestException failure) {
            // 旧协调端缺少检查点路由；退出交接仍会核对它返回的基础版本。
            if (failure.status() == 404 && failure.code().equals("NOT_FOUND")) return session;
            throw failure;
        }
    }

    static LocalWorldSession uploadCheckpoint(Path game, ClientConnectionSettings settings, String user, LocalWorldSession session,
                                              LocalWorldSessionStore store, WorldTransferProgress progress) throws IOException {
        var confirmed = confirmCheckpoint(settings, user, session);
        if (confirmed.checkpoint() == null) return confirmed;
        var pending = session.checkpoint();
        Path payload = store.checkpoint(session.epoch(), pending.uploadId());
        long published = transferUpload(game, settings, user, session, payload, pending.uploadId(), pending.manifestHash(), true, progress);
        return session.withCheckpoint(null, published);
    }

    private static long transferUpload(Path game, ClientConnectionSettings settings, String user, LocalWorldSession session,
                                       Path payload, String id, String hash, boolean checkpoint,
                                       WorldTransferProgress progress) throws IOException {
        JsonObject ticket = request(settings, user, session, checkpoint ? "checkpoint-upload" : "upload", id, null);
        progress.phase(VERIFYING);
        run(game, settings, payload, ticket, checkpoint ? Transfer.CHECKPOINT : Transfer.UPLOAD, hash, progress);
        progress.phase(PUBLISHING);
        Long version = commitVersion(settings, user, session, checkpoint ? "checkpoint-commit" : "commit", id, hash);
        if (version == null) throw new IOException("Invalid commit receipt");
        return version;
    }

    static void cacheSnapshot(LocalWorldSessionStore store, LocalWorldSession session) {
        try {
            store.cacheUpload(session);
        } catch (IOException ignored) { /* 缓存索引失败不改变上传内容或所有权，仍可用固定快照重试。 */ }
    }

    private static void checkUnlocked(Path world) throws IOException {
        SnapshotFiles.requireDirectory(world);
        Path lock = world.resolve("session.lock");
        if (Files.exists(lock, LinkOption.NOFOLLOW_LINKS)
            && (!Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS) || DirectoryLock.isLocked(world)))
            throw new IOException("Cannot transfer a world in use");
    }

    private static void moveDirectory(Path source, Path target) throws IOException {
        SnapshotFiles.requireDirectory(source);
        SnapshotFiles.requireDirectory(target.getParent());
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(target.toString());
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        SnapshotFiles.forceDirectory(source.getParent());
        SnapshotFiles.forceDirectory(target.getParent());
    }

    private static void seedCache(LocalWorldSessionStore store, long epoch, Path payload) throws IOException {
        LocalWorldSessionStore.Cache cache;
        try {
            cache = store.cache();
            if (cache != null) {
                if (cache.payload().equals(payload) || !cache.imported() && SnapshotPayload.hasFiles(payload)) return;
                SnapshotFiles.requireDirectory(cache.payload());
                // 只认已登记的清单。文件内容在移动后按服务器摘要校验，缓存命中只读一遍。
                SnapshotManifest.read(cache.payload().resolve(SnapshotManifest.FILE_NAME), cache.hash());
            }
        } catch (IOException ignored) {
            return; // 无效缓存不影响全新下载。
        }
        if (cache == null && SnapshotPayload.hasFiles(payload)) return;
        Path source = cache == null ? store.interruptedDownload(epoch) : cache.payload();
        if (source == null) return;
        // 只有已提交缓存、手动导入和从未进入游戏的下载区可用作增量基础。
        boolean empty;
        try (var children = Files.list(payload)) {
            empty = children.findAny().isEmpty();
        }
        if (!empty) {
            if (cache == null || !cache.imported()) return;
            moveDirectory(payload, payload.resolveSibling(".partial-" + UUID.randomUUID()));
        } else {
            Files.delete(payload); // 仅移除空目录。
        }
        moveDirectory(source, payload);
        if (cache != null) store.clearCacheIndex();
    }

    private static @Nullable Long commitVersion(ClientConnectionSettings settings, String user, LocalWorldSession session,
                                                String action, String id, String hash) throws IOException {
        try {
            JsonObject result = request(settings, user, session, action, id, hash);
            if (result.get("version").isJsonNull()) return null;
            long version = result.get("version").getAsBigDecimal().longValueExact();
            if (version != session.nextVersion() || !hash.equals(ClientJson.requiredString(result, "manifestHash"))) {
                throw new IOException("Commit receipt mismatch");
            }
            return version;
        } catch (RuntimeException failure) {
            throw new IOException("Invalid commit receipt");
        }
    }

    private enum Transfer { DOWNLOAD, UPLOAD, CHECKPOINT }

    private static void run(
        Path game, ClientConnectionSettings settings, Path payload,
        JsonObject ticket, Transfer transfer, String hash, WorldTransferProgress progress
    ) throws IOException {
        RsyncCommand command;
        try {
            JsonObject json = ticket.getAsJsonObject("rsyncCommand");
            var arguments = new ArrayList<String>();
            for (var argument : json.getAsJsonArray("arguments")) {
                arguments.add(argument.getAsString());
            }
            command = new RsyncCommand(ClientJson.requiredString(json, "host"), json.get("port").getAsBigDecimal().intValueExact(),
                ClientJson.requiredString(json, "user"), arguments);
            boolean expectsUpload = transfer == Transfer.UPLOAD || transfer == Transfer.CHECKPOINT;
            if (command.upload() != expectsUpload) throw new IllegalArgumentException();
        } catch (RuntimeException failure) {
            throw new IOException("Invalid rsync command from server");
        }
        var credentials = new RsyncTransfer.Credentials(ClientJson.requiredString(ticket, "privateKey"), ClientJson.requiredString(ticket, "hostPublicKey"));
        try (var work = TransferWorkspace.open(game, settings)) {
            Path toolsRoot = BundledRsync.needsShortPath(game) ? work.root : game;
            var tools = RsyncTools.prepare(toolsRoot, settings.rsyncMode(), settings.rsyncPath(), settings.sshPath());
            RsyncTransfer.Result result;
            try {
                switch (transfer) {
                    case CHECKPOINT -> SnapshotPayload.verify(payload, hash);
                    case UPLOAD -> SnapshotPayload.mapUpload(payload, hash);
                    case DOWNLOAD -> SnapshotPayload.mapDownload(payload);
                }
                progress.phase(TRANSFERRING);
                result = RsyncTransfer.run(tools, command, credentials, payload, work.root, progress::update);
            } finally {
                if (transfer == Transfer.UPLOAD) SnapshotPayload.recoverUpload(payload, hash);
            }
            if (transfer == Transfer.DOWNLOAD) {
                progress.phase(VERIFYING);
                SnapshotPayload.finishDownload(payload, hash);
            }
            WorldRelay.LOGGER.info("World save transfer completed: literalBytes={}, matchedBytes={}", result.literalBytes(), result.matchedBytes());
        }
    }

    private static JsonObject request(
        ClientConnectionSettings settings, String user, LocalWorldSession session,
        String action, String id, String hash
    ) throws IOException {
        JsonObject body = WorldOwnershipClient.identity(session);
        WorldOwnershipClient.addBase(body, session.baseVersion());
        body.addProperty("uploadId", id);
        if (hash != null) body.addProperty("manifestHash", hash);
        else body.addProperty("layout", SnapshotPayload.LAYOUT);
        long deadline = System.nanoTime() + TimeUnit.HOURS.toNanos(2);
        while (true) {
            try {
                JsonObject response = JsonParser.parseString(WorldOwnershipClient.post(settings, user, action, body, false)).getAsJsonObject();
                if (response.has("pending") && response.get("pending").getAsBoolean()) {
                    if (System.nanoTime() > deadline) throw new IOException("Snapshot job timed out");
                    // HTTP 202 的有界后台轮询，不占用渲染或服务器线程。
                    //noinspection BusyWait
                    Thread.sleep(500);
                    continue;
                }
                if (action.equals("close-download")) return response;
                if (!session.worldId().equals(ClientJson.requiredString(response, "worldId"))
                    || response.get("epoch").getAsBigDecimal().longValueExact() != session.epoch()
                    || !id.equals(ClientJson.requiredString(response, "uploadId"))) throw new IOException("Transfer identity mismatch");
                return response;
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IOException("Snapshot job interrupted");
            } catch (RuntimeException failure) {
                throw new IOException("Invalid transfer response");
            }
        }
    }

}
