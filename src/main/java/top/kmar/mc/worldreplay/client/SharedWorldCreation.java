package top.kmar.mc.worldreplay.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.DirectoryLock;
import net.minecraft.util.HttpUtil;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ToastAddEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import top.kmar.mc.worldreplay.WorldRelay;
import top.kmar.mc.worldreplay.playerdata.SharedPlayerData;
import top.kmar.mc.worldreplay.permissions.MemoryOpList;
import top.kmar.mc.worldreplay.sync.RsyncTools.SshUnavailableException;
import top.kmar.worldrelay.permissions.OperatorPolicy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;

/** 原版界面保留全部世界选项；IO 队列串行处理会话、协调请求和心跳。 */
@EventBusSubscriber(modid = WorldRelay.MODID, value = Dist.CLIENT)
public final class SharedWorldCreation {

    private static final int CHECKPOINT_NOTICE_SECONDS = 5;
    private static final ScheduledExecutorService IO = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "worldrelay-creation-io");
        thread.setDaemon(true);
        return thread;
    });
    // rsync 或摘要校验可能持续很久，心跳独立运行，且从不修改本地会话文件。
    private static final ScheduledExecutorService HEARTBEATS = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "worldrelay-heartbeat");
        thread.setDaemon(true);
        return thread;
    });
    private static volatile Creation active;
    // 仅在客户端主线程调用 openFresh 的期间有效，不替换 Minecraft 的全局 levelSource。
    private static Creation opening;
    private static boolean joining;

    private SharedWorldCreation() {
    }

    /** 本地管理操作与下载、上传共用串行队列，防止清理或导入与同步同时改写目录。 */
    static <T> CompletableFuture<T> localFiles(Path root, Callable<T> operation) {
        return CompletableFuture.supplyAsync(() -> {
            if (localBusy(root)) {
                throw new CompletionException(new IOException("Local world is running or synchronizing"));
            }
            try {
                return operation.call();
            } catch (Exception failure) {
                throw new CompletionException(failure);
            }
        }, IO);
    }

    static boolean localBusy(Path root) {
        Creation current = active;
        return current != null && current.store.root().equals(root)
            && (current.busy || current.checkpointBusy || Minecraft.getInstance().getSingleplayerServer() != null);
    }

    static void forgetLocal(Path root) {
        Creation current = active;
        if (current != null && current.store.root().equals(root)) {
            current.stopHeartbeat();
            if (current.tunnelHost != null) current.tunnelHost.close();
            active = null;
        }
    }

    public static Creation opening() {
        return opening;
    }

    public static void join(Screen parent, String worldId, String worldName) {
        Minecraft client = Minecraft.getInstance();
        if (joining) return;
        if (active != null && !active.session.worldId().equals(worldId)) {
            show(parent, "unfinished", false, null);
            return;
        }
        joining = true;
        show(parent, "acquiring", true, null);
        String user = client.getUser().getName();
        UUID profile = client.getUser().getProfileId();
        boolean offlineAccount = client.getUser().getType() == net.minecraft.client.User.Type.LEGACY
            || client.getUser().getAccessToken().isBlank() || client.getUser().getAccessToken().equals("0");
        Path game = client.gameDirectory.toPath();
        IO.execute(() -> {
            ClientConnectionSettings settings = null;
            LocalWorldSessionStore store = null;
            LocalWorldSession session = null;
            try {
                settings = ClientConnectionSettings.load(game.resolve("config/worldrelay-client.json"));
                var current = SharedWorldListClient.fetch(settings, user).stream().filter(world -> world.worldId().equals(worldId)).findFirst()
                    .orElseThrow(() -> new IOException("World is unavailable"));
                LocalWorldSessionStore.lockGame(game);
                store = new LocalWorldSessionStore(game, settings.serverUri().toString(), user, profile, worldId);
                session = store.read();
                if (session != null && session.canResume() && session.checkpoint() != null) {
                    // 进程可能在服务端发布后、本地写回执前退出。
                    var confirmed = SharedWorldSync.confirmCheckpoint(settings, user, session);
                    if (confirmed != session) {
                        store.write(confirmed);
                        session = confirmed;
                    }
                }
                if (session != null && session.stage() == LocalWorldSession.Stage.COMMITTED) store.cleanupAfterCheckpoint();
                boolean ownedSession = session != null && session.sessionId() != null
                    && session.stage() != LocalWorldSession.Stage.CANCELLED && session.stage() != LocalWorldSession.Stage.COMMITTED;
                // 已停止会话仍允许补传；账号限制只影响进入游戏，不阻止保存进度。
                if (!current.allowOfflinePlayers() && offlineAccount && (session == null
                    || session.stage() != LocalWorldSession.Stage.STOPPED && session.stage() != LocalWorldSession.Stage.UPLOADING
                    && session.stage() != LocalWorldSession.Stage.CANCELLING)) {
                    client.execute(() -> {
                        joining = false;
                        show(parent, "online_account_required", false, null);
                    });
                    return;
                }
                WorldOwnershipClient.View reopened = null;
                if (ownedSession && session.stage() != LocalWorldSession.Stage.UPLOADING && session.stage() != LocalWorldSession.Stage.CANCELLING) {
                    // 旧获取请求的去重记录可能已淘汰；先检查持有关系，不能用旧请求重新获得所有权。
                    if (session.canResume()) {
                        reopened = WorldOwnershipClient.reopen(settings, user, session);
                        session = reopened.reopenedSession(session);
                    } else {
                        WorldOwnershipClient.command(settings, user, session, "heartbeat", null);
                    }
                }
                if (current.status().equals("RUNNING") && !ownedSession) {
                    joinGuest(parent, settings, user, worldId, worldName);
                    return;
                }
                if (session == null || session.stage() == LocalWorldSession.Stage.CANCELLED || session.stage() == LocalWorldSession.Stage.COMMITTED) {
                    if (!current.status().equals("FREE")) {
                        client.execute(() -> {
                            joining = false;
                            show(parent, "not_available", false, () -> join(parent, worldId, worldName));
                        });
                        return;
                    }
                    session = new LocalWorldSession(worldId, LocalWorldSessionStore.device(game), UUID.randomUUID().toString(),
                        null, 0, LocalWorldSession.Stage.ACQUIRING, null);
                    store.write(session); // 响应丢失时用同一个 requestId 恢复，绝不重新抢锁。
                }
                if (session.stage() == LocalWorldSession.Stage.STOPPED || session.stage() == LocalWorldSession.Stage.UPLOADING) {
                    var creation = new Creation(parent, user, settings, store, session, current.allowOfflinePlayers());
                    if (active != null) active.stopHeartbeat();
                    active = creation;
                    creation.worldDirectory = store.saves(session.epoch()).resolve(session.folder());
                    creation.startHeartbeat(10);
                    client.execute(() -> {
                        joining = false;
                        creation.uploadStopped();
                    });
                    return;
                }
                if (session.canResume()) {
                    client.execute(() -> show(parent, "recovering", true, null));
                    try {
                        var prepared = SharedWorldRecovery.prepare(settings, user, session, store);
                        var creation = new Creation(parent, user, settings, store, session, current.allowOfflinePlayers());
                        creation.worldDirectory = prepared.directory();
                        creation.storage = LevelStorageSource.createDefault(store.saves(session.epoch()));
                        creation.loadOperators();
                        creation.save(session.with(LocalWorldSession.Stage.STARTED, session.folder()));
                        if (active != null) {
                            active.stopHeartbeat();
                            if (active.tunnelHost != null) active.tunnelHost.close();
                        }
                        active = creation;
                        creation.startHeartbeat(prepared.heartbeatIntervalSeconds());
                        client.execute(() -> {
                            joining = false;
                            creation.openExisting();
                        });
                    } catch (Exception failure) {
                        WorldRelay.LOGGER.warn("Shared world recovery did not complete; local files are retained", failure);
                        if (SharedWorldRecovery.ownershipLost(failure)) {
                            offerReplacement(parent, settings, user, store, session);
                            return;
                        }
                        client.execute(() -> {
                            joining = false;
                            show(parent, "recovery_failed", false, () -> join(parent, worldId, worldName));
                        });
                    }
                    return;
                }
                if (session.stage() != LocalWorldSession.Stage.ACQUIRING && session.stage() != LocalWorldSession.Stage.PREPARING
                    && session.stage() != LocalWorldSession.Stage.DOWNLOADING && !session.canCancel()) {
                    client.execute(() -> {
                        joining = false;
                        show(parent, "unfinished", false, null);
                    });
                    return;
                }
                if (session.stage() == LocalWorldSession.Stage.CANCELLING) {
                    // 上次取消可能已在服务端成功；直接重试取消，不能先 acquire 已撤销的请求。
                    var creation = new Creation(parent, user, settings, store, session, current.allowOfflinePlayers());
                    if (active != null) active.stopHeartbeat();
                    active = creation;
                    client.execute(() -> {
                        joining = false;
                        creation.cancel();
                    });
                    return;
                }
                WorldOwnershipClient.View view;
                try {
                    view = reopened != null ? reopened : WorldOwnershipClient.acquire(settings, user, session);
                } catch (WorldOwnershipClient.RequestException failure) {
                    if (failure.status() == 404 && session.localSource() == null) {
                        client.execute(() -> {
                            joining = false;
                            show(parent, "reserve_unavailable", false, () -> join(parent, worldId, worldName));
                        });
                        return;
                    }
                    if (failure.status() == 409 && session.stage() == LocalWorldSession.Stage.ACQUIRING) {
                        var changed = SharedWorldListClient.fetch(settings, user).stream().filter(world -> world.worldId().equals(worldId)).findFirst();
                        if (changed.isPresent() && changed.get().status().equals("RUNNING")) {
                            joinGuest(parent, settings, user, worldId, worldName);
                            return;
                        }
                    }
                    throw failure;
                }
                if (!view.phase().equals("RESERVED") && !view.phase().equals("PREPARING")
                    && !((session.stage() == LocalWorldSession.Stage.DOWNLOADING || session.localSource() != null)
                    && (view.phase().equals("TRIAL") || view.phase().equals("STARTING")))) {
                    client.execute(() -> {
                        joining = false;
                        show(parent, "unfinished", false, null);
                    });
                    return;
                }
                if (session.stage() != LocalWorldSession.Stage.DOWNLOADING) session = LocalWorldReplacement.acceptOwnership(session, view);
                else view.checkSession(session);
                store.write(session);
                var creation = new Creation(parent, user, settings, store, session, view.allowOfflinePlayers());
                creation.start = new HostingStart(view.provisional());
                Creation previous = active;
                if (previous != null) previous.stopHeartbeat();
                active = creation;
                creation.startHeartbeat(view.heartbeatIntervalSeconds());
                if (session.localSource() != null) {
                    client.execute(() -> {
                        joining = false;
                        creation.reuseLocalAndOpen();
                    });
                } else if (view.hasSave()) {
                    client.execute(() -> {
                        joining = false;
                        creation.downloadAndOpen();
                    });
                } else {
                    try {
                        creation.storage = LevelStorageSource.createDefault(store.saves(session.epoch()));
                    } catch (IOException | RuntimeException failure) {
                        creation.abandonPreparation();
                        throw failure;
                    }
                    client.execute(() -> {
                        joining = false;
                        try {
                            opening = creation;
                            CreateWorldScreen.openFresh(client, new ReturnScreen(creation));
                            if (client.screen instanceof CreateWorldScreen screen) screen.getUiState().setName(worldName);
                        } catch (RuntimeException failure) {
                            creation.abandonPreparation();
                            show(parent, "failed", false, () -> join(parent, worldId, worldName));
                        } finally {
                            opening = null;
                        }
                    });
                }
            } catch (Exception failure) {
                if (settings != null && store != null && session != null && session.localSource() != null
                    && LocalWorldReplacement.reuseDenied(failure)) {
                    offerReplacement(parent, settings, user, store, session);
                    return;
                }
                if (settings != null && store != null && session != null && SharedWorldRecovery.ownershipLost(failure)) {
                    offerReplacement(parent, settings, user, store, session);
                    return;
                }
                WorldRelay.LOGGER.warn("Shared world acquisition did not complete ({})", failure.getClass().getSimpleName());
                client.execute(() -> {
                    joining = false;
                    show(parent, "failed", false, () -> join(parent, worldId, worldName));
                });
            }
        });
    }

    @SuppressWarnings("resource") // 所有权交给连接上下文，在取消、失败或断开事件中关闭。
    private static void joinGuest(Screen parent, ClientConnectionSettings settings, String user, String worldId, String worldName) throws Exception {
        var connection = SharedWorldConnection.prepare(parent, settings, user, worldId, worldName);
        Minecraft.getInstance().execute(() -> {
            joining = false;
            try {
                connection.start();
            } catch (RuntimeException failure) {
                connection.close();
                show(parent, "connect_failed", false, () -> join(parent, worldId, worldName));
            }
        });
    }

    private static void show(Screen parent, String message, boolean pending, Runnable retry) {
        Minecraft.getInstance().setScreen(new SharedWorldOperationScreen(parent, message, pending, retry));
    }

    /** 仅在服务端明确拒绝旧身份之后调用；选择前保留原会话及本地存档。 */
    private static void offerReplacement(
        Screen parent, ClientConnectionSettings settings, String user,
        LocalWorldSessionStore store, LocalWorldSession previous
    ) {
        Creation old = active;
        if (old != null && old.session.worldId().equals(previous.worldId()) && old.session.epoch() == previous.epoch()) {
            old.fenced = true;
            old.stopHeartbeat();
            if (old.tunnelHost != null) old.tunnelHost.close();
            active = null;
        }
        Minecraft client = Minecraft.getInstance();
        try {
            var current = SharedWorldListClient.fetch(settings, user).stream().filter(world -> world.worldId().equals(previous.worldId()))
                .findFirst().orElseThrow(() -> new IOException("World is unavailable"));
            boolean free = current.status().equals("FREE"), running = current.status().equals("RUNNING");
            boolean localAvailable = false;
            if (free) {
                try {
                    localAvailable = LocalWorldReplacement.allowed(settings, user, previous, store);
                } catch (IOException ignored) { /* 本地存档缺失或仍被占用时，只允许选择服务器来源。 */ }
            }
            boolean canUseLocal = localAvailable;
            client.execute(() -> {
                joining = false;
                client.setScreen(new SharedWorldRecoveryScreen(parent, canUseLocal, free || running, running,
                    () -> replaceSession(parent, store, previous, current.name(), true),
                    () -> replaceSession(parent, store, previous, current.name(), false)));
            });
        } catch (IOException failure) {
            client.execute(() -> {
                joining = false;
                show(parent, "failed", false, () -> join(parent, previous.worldId(), ""));
            });
        }
    }

    private static void replaceSession(
        Screen parent, LocalWorldSessionStore store, LocalWorldSession previous,
        String worldName, boolean useLocal
    ) {
        if (joining) return;
        joining = true;
        show(parent, "acquiring", true, null);
        IO.execute(() -> {
            try {
                LocalWorldReplacement.select(store, previous, useLocal);
                Minecraft.getInstance().execute(() -> {
                    joining = false;
                    join(parent, previous.worldId(), worldName);
                });
            } catch (IOException failure) {
                Minecraft.getInstance().execute(() -> {
                    joining = false;
                    show(parent, "recovery_failed", false, () -> join(parent, previous.worldId(), worldName));
                });
            }
        });
    }

    public static final class Creation {

        private final Screen parent;
        private final String user;
        private final boolean allowOfflinePlayers;
        private final ClientConnectionSettings settings;
        private final LocalWorldSessionStore store;
        // 仅由单线程 IO 队列更新，volatile 将最新状态发布给客户端主线程。
        private volatile LocalWorldSession session;
        // 既有正式会话及恢复本地未提交进度不经过临时启动期。
        private HostingStart start = new HostingStart(false);
        private LevelStorageSource storage;
        private ScheduledFuture<?> heartbeat;
        private volatile boolean busy;
        private boolean resuming;
        private volatile Path worldDirectory;
        private volatile boolean normalStop;
        private volatile boolean saveReturned;
        private volatile boolean finishing;
        private volatile boolean localExitSaved;
        private volatile SharedWorldHost tunnelHost;
        private volatile boolean fenced;
        private volatile OperatorPolicy operatorPolicy;
        private volatile long appliedOperatorRevision = -1;
        private long nextHostAttempt;
        private long nextPlayerCount;
        private boolean finishScreenShown;
        private String finishMessage = "uploading";
        private boolean finishPending = true;
        private WorldTransferProgress uploadProgress;
        // 倒计时和保存标志只在内置服务器线程改动；完成状态由 IO 线程发布。
        private int checkpointDelay;
        private CheckpointCopy checkpointCopy;
        private volatile boolean checkpointBusy;
        private volatile int autoCheckpointIntervalMinutes;
        private final SharedWorldCheckpoint.Schedule autoCheckpointSchedule = new SharedWorldCheckpoint.Schedule();
        private volatile WorldTransferProgress checkpointProgress;
        private long nextCheckpointDisplay;

        private record CheckpointCopy(long epoch, String id, Map<ServerLevel, Boolean> saving) {
        }

        private Creation(
            Screen parent, String user, ClientConnectionSettings settings,
            LocalWorldSessionStore store, LocalWorldSession session, boolean allowOfflinePlayers
        ) {
            this.parent = parent;
            this.user = user;
            this.allowOfflinePlayers = allowOfflinePlayers;
            this.settings = settings;
            this.store = store;
            this.session = session;
        }

        public LevelStorageSource storage() {
            return storage;
        }

        public boolean resuming() {
            return resuming;
        }

        private void save(LocalWorldSession next) throws IOException {
            // 即使写盘结果不确定，当前进程也不能再走可取消分支。
            session = next;
            store.write(next);
        }

        private void startHeartbeat(int interval) {
            heartbeat = HEARTBEATS.scheduleWithFixedDelay(() -> {
                if (active != this) return;
                try {
                    SharedWorldHost host = tunnelHost;
                    var result = WorldOwnershipClient.heartbeat(settings, user, session, host == null ? null : host.players());
                    autoCheckpointIntervalMinutes = result.autoCheckpointIntervalMinutes();
                    if (result.republish() && host != null) host.republish();
                } catch (IOException failure) {
                    autoCheckpointIntervalMinutes = 0;
                    WorldRelay.LOGGER.warn("Shared world heartbeat failed ({})", failure.getClass().getSimpleName());
                    return;
                }
                try {
                    if (operatorPolicy != null && !finishing && !fenced) refreshOperators();
                } catch (IOException failure) {
                    WorldRelay.LOGGER.warn("Shared world operator refresh failed");
                }
            }, interval, interval, TimeUnit.SECONDS);
        }

        private void stopHeartbeat() {
            if (heartbeat != null) heartbeat.cancel(false);
        }

        /** 仅用于还未进入世界的失败路径。确认请求的结果不明时绝不调用取消。 */
        private void abandonPreparation() {
            if (start.confirmed()) return;
            stopHeartbeat();
            if (active == this) active = null;
            IO.execute(() -> {
                try {
                    WorldOwnershipClient.cancelCreation(settings, user, session);
                    if (session.equals(store.read())) save(session.with(LocalWorldSession.Stage.CANCELLED, null));
                } catch (IOException failure) {
                    WorldRelay.LOGGER.warn("Could not confirm reservation cancellation, renewal stopped");
                }
            });
        }

        private void confirmStart() {
            if (active != this || finishing || start.isNotAwaiting(net.minecraft.Util.getMillis())) return;
            try {
                var view = WorldOwnershipClient.command(settings, user, session, "ready", "START_CONFIRMED");
                start.reply(net.minecraft.Util.getMillis(), view.phase().equals("STARTING"), false);
            } catch (IOException failure) {
                boolean retry = !(failure instanceof WorldOwnershipClient.RequestException rejected) || rejected.status() >= 500;
                start.reply(net.minecraft.Util.getMillis(), false, retry);
            }
        }

        private void loadOperators() throws IOException {
            operatorPolicy = OperatorClient.fetch(settings, user, session, -1);
            if (operatorPolicy == null) throw new IOException("Initial operator policy is missing");
        }

        private void refreshOperators() throws IOException {
            var next = OperatorClient.fetch(settings, user, session, appliedOperatorRevision);
            if (next == null) return;
            if (next.revision() < operatorPolicy.revision()) return;
            operatorPolicy = next;
            Minecraft.getInstance().execute(() -> {
                var server = Minecraft.getInstance().getSingleplayerServer();
                if (server != null) server.execute(() -> {
                    if (matching(server) == this && !finishing && !fenced) applyOperators(server);
                });
            });
        }

        private void reuseLocalAndOpen() {
            if (busy) return;
            busy = true;
            show(parent, "recovering", true, null);
            IO.execute(() -> {
                try {
                    var source = session.localSource();
                    save(session.with(LocalWorldSession.Stage.PREPARING, source.folder()));
                    var prepared = LocalWorldReplacement.prepare(settings, user, session, store);
                    worldDirectory = prepared.directory();
                    storage = LevelStorageSource.createDefault(store.saves(session.epoch()));
                    loadOperators();
                    save(session.with(LocalWorldSession.Stage.STARTED, source.folder()));
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        openExisting();
                    });
                } catch (Exception failure) {
                    if (SharedWorldRecovery.ownershipLost(failure)) {
                        offerReplacement(parent, settings, user, store, session);
                        return;
                    }
                    WorldRelay.LOGGER.warn("Shared world local reuse did not complete; local files and recovery choice are retained", failure);
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        show(parent, "recovery_failed", false, () -> join(parent, session.worldId(), ""));
                    });
                }
            });
        }

        private void downloadAndOpen() {
            if (busy) return;
            busy = true;
            var progress = new WorldTransferProgress();
            Minecraft.getInstance().setScreen(new SharedWorldOperationScreen(parent, "downloading", true, null, progress));
            IO.execute(() -> {
                try {
                    String folder = session.stage() == LocalWorldSession.Stage.DOWNLOADING ? session.folder() : "world";
                    save(session.with(LocalWorldSession.Stage.DOWNLOADING, folder));
                    Path game = Minecraft.getInstance().gameDirectory.toPath();
                    worldDirectory = SharedWorldSync.download(game, settings, user, session, store, progress);
                    var view = WorldOwnershipClient.command(settings, user, session, "ready", "SAVE_SYNCED");
                    if (!view.phase().equals(start.confirmed() ? "STARTING" : "TRIAL") || !Objects.equals(view.baseVersion(), session.baseVersion())) {
                        throw new IOException("Unexpected start state");
                    }
                    storage = LevelStorageSource.createDefault(store.saves(session.epoch()));
                    loadOperators();
                    save(session.with(LocalWorldSession.Stage.STARTED, session.folder()));
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        openExisting();
                    });
                } catch (Exception failure) {
                    if (SharedWorldRecovery.ownershipLost(failure)) {
                        offerReplacement(parent, settings, user, store, session);
                        return;
                    }
                    WorldRelay.LOGGER.warn("Shared world download or start failed ({}), local files are retained", failure.getClass().getSimpleName());
                    abandonPreparation();
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        String message = failure instanceof SshUnavailableException ? "ssh_unavailable"
                            : start.confirmed() ? "download_failed" : "preparation_failed";
                        show(parent, message, false, () -> join(parent, session.worldId(), ""));
                    });
                }
            });
        }

        private void openExisting() {
            new WorldOpenFlows(Minecraft.getInstance(), storage).openWorld(session.folder(),
                () -> {
                    abandonPreparation();
                    show(parent, start.confirmed() ? "recovery_failed" : "preparation_failed", false, null);
                });
        }

        private boolean checkpointAvailable() {
            return !busy && !finishing && !fenced && tunnelHost != null && session.stage() == LocalWorldSession.Stage.STARTED;
        }

        private int requestCheckpoint(CommandSourceStack source) {
            if (!checkpointAvailable()) {
                source.sendFailure(Component.translatable("worldrelay.checkpoint.unavailable"));
                return 0;
            }
            if (checkpointBusy) {
                source.sendFailure(Component.translatable("worldrelay.checkpoint.busy"));
                return 0;
            }
            beginCheckpoint(source.getServer());
            return 1;
        }

        private void beginCheckpoint(MinecraftServer server) {
            autoCheckpointSchedule.reset();
            checkpointBusy = true;
            if (session.checkpoint() != null) {
                IO.execute(this::uploadCheckpoint);
            } else {
                checkpointDelay = CHECKPOINT_NOTICE_SECONDS * 20;
                server.getPlayerList().broadcastSystemMessage(
                    Component.translatable("worldrelay.checkpoint.countdown", CHECKPOINT_NOTICE_SECONDS), false);
            }
        }

        private void tickCheckpoint(MinecraftServer server) {
            if (checkpointDelay == 0) {
                if (!checkpointBusy && checkpointAvailable() && server.isRunning()
                    && autoCheckpointSchedule.due(autoCheckpointIntervalMinutes, net.minecraft.Util.getMillis())) {
                    beginCheckpoint(server);
                }
                return;
            }
            if (--checkpointDelay != 0) return;
            if (finishing || fenced || !server.isRunning()) {
                checkpointBusy = false;
                return;
            }
            CheckpointCopy copy;
            try {
                copy = new CheckpointCopy(session.epoch(), UUID.randomUUID().toString(), SharedWorldCheckpoint.save(server));
            } catch (IOException | RuntimeException failure) {
                checkpointBusy = false;
                checkpointError("capture_failed", failure);
                return;
            }
            checkpointCopy = copy;
            IO.execute(() -> {
                boolean copied = false;
                try {
                    SharedWorldCheckpoint.copy(worldDirectory, store.checkpoint(copy.epoch(), copy.id()));
                    copied = true;
                } catch (IOException | RuntimeException failure) {
                    checkpointError("capture_failed", failure);
                } finally {
                    boolean completed = copied;
                    server.execute(() -> finishCheckpointCopy(copy, completed));
                }
            });
        }

        private void finishCheckpointCopy(CheckpointCopy copy, boolean success) {
            if (checkpointCopy != copy) return; // 停服流程已经恢复保存标志并安排清理。
            checkpointCopy = null;
            SharedWorldCheckpoint.restore(copy.saving());
            IO.execute(() -> {
                if (!success || finishing || fenced) {
                    discardCheckpointCopy(copy);
                    checkpointBusy = false;
                    return;
                }
                String hash;
                try {
                    hash = SharedWorldSync.writeManifest(store.checkpoint(copy.epoch(), copy.id()));
                } catch (IOException | RuntimeException failure) {
                    discardCheckpointCopy(copy);
                    checkpointError("capture_failed", failure);
                    checkpointBusy = false;
                    return;
                }
                try {
                    persistCheckpoint(session.withCheckpoint(new LocalWorldSession.Checkpoint(copy.id(), hash), session.baseVersion()));
                } catch (IOException failure) {
                    checkpointError("capture_failed", failure);
                    checkpointBusy = false;
                    return;
                }
                uploadCheckpoint();
            });
        }

        private void cancelCheckpointCapture() {
            checkpointDelay = 0;
            var copy = checkpointCopy;
            if (copy == null) return;
            checkpointCopy = null;
            SharedWorldCheckpoint.restore(copy.saving());
            IO.execute(() -> discardCheckpointCopy(copy));
        }

        private void discardCheckpointCopy(CheckpointCopy copy) {
            try {
                Path path = store.checkpoint(copy.epoch(), copy.id());
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) LocalWorldCleanup.deleteTree(path);
            } catch (IOException failure) {
                WorldRelay.LOGGER.warn("Checkpoint copy cleanup will retry after the next successful sync");
            }
        }

        private void uploadCheckpoint() {
            var progress = new WorldTransferProgress();
            checkpointProgress = progress;
            try {
                Path game = Minecraft.getInstance().gameDirectory.toPath();
                persistCheckpoint(SharedWorldSync.uploadCheckpoint(game, settings, user, session, store, progress));
                store.cleanupAfterCheckpoint();
                checkpointMessage("published");
            } catch (IOException | RuntimeException failure) {
                if (SharedWorldRecovery.ownershipLost(failure)) {
                    fenced = true;
                    if (tunnelHost != null) tunnelHost.close();
                    checkpointMessage("ownership_lost");
                } else checkpointError(failure instanceof SshUnavailableException ? "ssh_unavailable" : "upload_failed", failure);
            } finally {
                checkpointProgress = null;
                checkpointBusy = false;
            }
        }

        private void persistCheckpoint(LocalWorldSession next) throws IOException {
            // 发起发布前先持久化上传身份；确认发布后再以同一任期推进基础版本。
            store.write(next);
            session = next;
        }

        private void settleCheckpointBeforeHandover() throws IOException {
            if (session.checkpoint() == null) return;
            // BEGIN 先关闭在线发布窗口。若检查点已经发布，必须使用其回执推进基础版本。
            var stopped = WorldOwnershipClient.command(settings, user, session, "stop", "BEGIN");
            if (!stopped.phase().equals("STOPPING") && !stopped.phase().equals("COMMITTING"))
                throw new IOException("Checkpoint publication has not been closed for handover");
            var confirmed = SharedWorldSync.confirmCheckpoint(settings, user, session);
            if (!Objects.equals(stopped.baseVersion(), confirmed.baseVersion())) throw new IOException("Checkpoint receipt is unresolved");
            persistCheckpoint(confirmed.withCheckpoint(null, confirmed.baseVersion()));
        }

        private void checkpointError(String message, Exception failure) {
            WorldRelay.LOGGER.warn("Shared world checkpoint did not complete", failure);
            checkpointMessage(message);
        }

        private void checkpointMessage(String message) {
            var client = Minecraft.getInstance();
            client.execute(() -> {
                if (active == this && !finishing && client.player != null) {
                    client.gui.getChat().addMessage(Component.translatable("worldrelay.checkpoint." + message));
                }
            });
        }

        private void displayCheckpoint(Minecraft client, long now) {
            var progress = checkpointProgress;
            if (progress == null || now < nextCheckpointDisplay) return;
            nextCheckpointDisplay = now + 1_000;
            var state = progress.state();
            Component message = switch (state.phase()) {
                case TRANSFERRING -> Component.translatable("worldrelay.transfer.progress", state.percent() + "%", state.currentRate());
                case PREPARING -> Component.translatable("worldrelay.checkpoint.uploading");
                case VERIFYING -> Component.translatable("worldrelay.transfer.verifying");
                case PUBLISHING -> Component.translatable("worldrelay.transfer.publishing");
            };
            client.gui.setOverlayMessage(message, false);
        }

        private void uploadStopped() {
            if (fenced && session.stage() != LocalWorldSession.Stage.UPLOADING) {
                chooseReplacement();
                return;
            }
            if (busy) return;
            busy = true;
            finishing = true;
            finishMessage = "uploading";
            finishPending = true;
            finishScreenShown = false;
            var progress = new WorldTransferProgress();
            uploadProgress = progress;
            IO.execute(() -> {
                try {
                    Path game = Minecraft.getInstance().gameDirectory.toPath();
                    if (session.stage() == LocalWorldSession.Stage.STOPPED) {
                        settleCheckpointBeforeHandover();
                        // 已停服记录可以在下次客户端启动后重试；崩溃遗留 STARTED/STOPPING 不会走这里。
                        try (DirectoryLock ignored = DirectoryLock.create(worldDirectory)) {
                            save(SharedWorldSync.prepareUpload(session, store));
                        }
                        SharedWorldSync.cacheSnapshot(store, session);
                        store.cleanupAfterCheckpoint();
                    }
                    // 请求丢失时可重复 BEGIN；在上传前明确撤下房主端点。
                    // UPLOADING 的提交可能早已成功，故先由同步层查询结果，再决定是否上传。
                    SharedWorldSync.upload(game, settings, user, session, store, progress);
                    save(session.with(LocalWorldSession.Stage.COMMITTED, session.folder()));
                    stopHeartbeat();
                    active = null;
                    store.cleanupAfterCheckpoint();
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        finishing = false;
                        Minecraft.getInstance().setScreen(parent);
                    });
                } catch (Exception failure) {
                    if (SharedWorldRecovery.ownershipLost(failure)) {
                        offerReplacement(parent, settings, user, store, session);
                        return;
                    }
                    WorldRelay.LOGGER.warn("Shared world upload did not complete; snapshot, ownership and retry identity are retained", failure);
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        finishMessage = failure instanceof SshUnavailableException ? "ssh_unavailable" : "upload_failed";
                        finishPending = false;
                        finishScreenShown = false;
                    });
                }
            });
        }

        private void chooseReplacement() {
            // 已提交但成功响应丢失时先确认回执，不能误把它当作管理员撤销。
            if (session.stage() == LocalWorldSession.Stage.UPLOADING) {
                uploadStopped();
                return;
            }
            finishing = false;
            show(parent, "recovering", true, null);
            IO.execute(() -> offerReplacement(parent, settings, user, store, session));
        }

        /** 在原版最终确认世界生成之后调用；网络请求完成前不让原版创建世界目录。 */
        public void begin(String folder, Runnable vanillaCreate) {
            if (busy) return;
            if (!session.canOpenCreation() && session.stage() != LocalWorldSession.Stage.START_REQUESTED) {
                show(parent, "unfinished", false, null);
                return;
            }
            busy = true;
            show(parent, "starting", true, null);
            IO.execute(() -> {
                try {
                    save(session.with(LocalWorldSession.Stage.START_REQUESTED, folder));
                    var view = WorldOwnershipClient.command(settings, user, session, "ready", "SAVE_SYNCED");
                    if (view.hasSave() || !view.phase().equals(start.confirmed() ? "STARTING" : "TRIAL"))
                        throw new IOException("Unexpected start state");
                    loadOperators();
                    Path target = storage.getBaseDir().resolve(folder).normalize();
                    if (!target.getParent().equals(storage.getBaseDir())) throw new IOException("Invalid world path");
                    // CREATE_DIRECTORY 而非复用：部分生成或恢复副本绝不能被新建覆盖。
                    Files.createDirectory(target);
                    worldDirectory = target;
                    LocalWorldSessionStore.atomicWrite(target.resolve(SharedPlayerData.MARKER_FILE), "");
                    save(session.with(LocalWorldSession.Stage.STARTED, folder));
                    Minecraft.getInstance().execute(() -> {
                        resuming = true;
                        try {
                            vanillaCreate.run();
                        } catch (RuntimeException failure) {
                            abandonPreparation();
                            show(parent, start.confirmed() ? "unfinished" : "preparation_failed", false, null);
                        } finally {
                            resuming = false;
                            busy = false;
                        }
                    });
                } catch (Exception failure) {
                    if (SharedWorldRecovery.ownershipLost(failure)) {
                        offerReplacement(parent, settings, user, store, session);
                        return;
                    }
                    WorldRelay.LOGGER.warn("Shared world start did not complete, local data is retained");
                    abandonPreparation();
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        show(parent, start.confirmed() ? "start_failed" : "preparation_failed", false,
                            start.confirmed() && worldDirectory == null ? () -> begin(folder, vanillaCreate) : null);
                    });
                }
            });
        }

        private void cancel() {
            if (busy) return;
            if (!session.canCancel()) {
                show(parent, "unfinished", false, null);
                return;
            }
            busy = true;
            show(parent, "cancelling", true, null);
            IO.execute(() -> {
                try {
                    save(session.with(LocalWorldSession.Stage.CANCELLING, null));
                    WorldOwnershipClient.cancelCreation(settings, user, session);
                    save(session.with(LocalWorldSession.Stage.CANCELLED, null));
                    stopHeartbeat();
                    active = null;
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        Minecraft.getInstance().setScreen(parent);
                    });
                } catch (IOException failure) {
                    if (SharedWorldRecovery.ownershipLost(failure)) {
                        offerReplacement(parent, settings, user, store, session);
                        return;
                    }
                    if (!start.confirmed()) stopHeartbeat();
                    // 所有 session 写操作都在同一个 IO 线程上，不存在并发的读改写。
                    //noinspection NonAtomicOperationOnVolatileField
                    session = session.with(LocalWorldSession.Stage.CANCELLING, null);
                    Minecraft.getInstance().execute(() -> {
                        busy = false;
                        show(parent, "cancel_failed", false, this::cancel);
                    });
                }
            });
        }

    }

    /** 只有离开原版创建主界面才到这里；设置子界面的返回不触发取消。 */
    private static final class ReturnScreen extends Screen {

        private final Creation creation;

        ReturnScreen(Creation creation) {
            super(net.minecraft.network.chat.Component.translatable("worldrelay.menu.shared_worlds"));
            this.creation = creation;
        }

        // 等原版 popScreen 完成临时数据包清理后再切屏，避免 added 中重入 setScreen。
        @Override
        public void tick() {
            creation.cancel();
        }

        @Override
        public boolean shouldCloseOnEsc() {
            return false;
        }

    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("worldrelay").then(Commands.literal("checkpoint")
            .requires(source -> matching(source.getServer()) != null && source.getEntity() instanceof ServerPlayer player
                && source.getServer().isSingleplayerOwner(player.getGameProfile()))
            .executes(context -> {
                var source = context.getSource();
                Creation creation = matching(source.getServer());
                return creation == null ? 0 : creation.requestCheckpoint(source);
            })));
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        Creation creation = active;
        if (creation == null) return;
        if (creation.checkpointDelay == 0 && creation.autoCheckpointIntervalMinutes == 0) {
            creation.autoCheckpointSchedule.reset();
        } else if (matching(event.getServer()) == creation) {
            creation.tickCheckpoint(event.getServer());
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        Creation creation = active;
        if (creation == null || creation.worldDirectory == null
            || !event.getServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().equals(creation.worldDirectory)) return;
        creation.normalStop = true;
        creation.finishing = true;
        creation.cancelCheckpointCapture();
        if (creation.tunnelHost != null) creation.tunnelHost.close();
        if (!creation.start.stopAndShouldUpload()) {
            creation.stopHeartbeat();
            return;
        }
        IO.execute(() -> {
            try {
                creation.save(creation.session.with(LocalWorldSession.Stage.STOPPING, creation.session.folder()));
                WorldOwnershipClient.command(creation.settings, creation.user, creation.session, "stop", "BEGIN");
            } catch (IOException failure) {
                WorldRelay.LOGGER.warn("Shared world stop notification failed; ownership is retained");
            }
        });
    }

    /** Mixin 只报告正常返回；实际复制还要等待服务器线程真正退出。 */
    public static void saved(MinecraftServer server) {
        Creation creation = matching(server);
        if (creation != null) creation.saveReturned = true;
    }

    private static Creation matching(MinecraftServer server) {
        Creation creation = active;
        return creation != null && creation.worldDirectory != null
            && server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().equals(creation.worldDirectory) ? creation : null;
    }

    public static boolean allowsOfflinePlayers(MinecraftServer server) {
        Creation creation = matching(server);
        return creation != null && creation.allowOfflinePlayers;
    }

    public static boolean managed(MinecraftServer server) {
        return matching(server) != null;
    }

    public static boolean awaitingStart(MinecraftServer server) {
        Creation creation = matching(server);
        return creation != null && !creation.start.confirmed();
    }

    /** initServer 和运行时刷新均在服务器线程调用，登录前必须已取得中心名单。 */
    public static void applyOperators(MinecraftServer server) {
        Creation creation = matching(server);
        if (creation == null) return;
        var policy = creation.operatorPolicy;
        if (policy == null || !(server.getPlayerList().getOps() instanceof MemoryOpList ops))
            throw new IllegalStateException("Shared world operator policy is unavailable");
        if (ops.apply(policy) || creation.appliedOperatorRevision < policy.revision()) {
            server.getPlayerList().setAllowCommandsForAllPlayers(false);
            for (var player : server.getPlayerList().getPlayers()) server.getPlayerList().sendPlayerPermissionLevel(player);
        }
        creation.appliedOperatorRevision = policy.revision();
    }

    /** 仅向可选客户端兼容暴露实际匹配的房主世界身份，不使用遗留恢复记录。 */
    public static @org.jetbrains.annotations.Nullable String worldId(MinecraftServer server) {
        Creation creation = matching(server);
        return creation == null ? null : creation.session.worldId();
    }

    @SubscribeEvent
    public static void onJoined(ClientPlayerNetworkEvent.LoggingIn event) {
        SharedWorldConnection.joined(event.getConnection());
    }

    @SubscribeEvent
    public static void onInsecureChatToast(ToastAddEvent event) {
        if (event.getToast().getToken() != SystemToast.SystemToastId.UNSECURE_SERVER_WARNING) return;
        Minecraft client = Minecraft.getInstance();
        var listener = client.getConnection();
        if (listener == null || SharedWorldConnection.worldId(listener.getConnection(), listener.getServerData()) == null) return;

        event.setCanceled(true);
        client.gui.getChat().addMessage(Component.translatable("multiplayer.unsecureserver.toast.title")
            .append(": ").append(Component.translatable("multiplayer.unsecureserver.toast")));
    }

    @SubscribeEvent
    public static void onLeft(ClientPlayerNetworkEvent.LoggingOut event) {
        Creation creation = active;
        // doWorldLoad 在创建内置服务器之前也会发出一次没有玩家的 LoggingOut。
        if (event.getPlayer() != null && creation != null && creation.session.stage() == LocalWorldSession.Stage.STARTED
            && !creation.start.stopAndShouldUpload())
            creation.stopHeartbeat();
        SharedWorldConnection.left(event.getConnection());
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        Creation creation = matching(event.getServer());
        if (creation == null) return;
        creation.finishing = true;
        boolean upload = creation.start.stopAndShouldUpload();
        if (!upload) creation.stopHeartbeat();
        IO.execute(() -> {
            try {
                // 事件仍在服务器线程中触发；IO 线程等待 onServerExit 与所有 finally 完成。
                event.getServer().getRunningThread().join();
                if (!creation.normalStop || !creation.saveReturned) {
                    throw new IOException("World did not stop cleanly");
                }
                if (!upload) {
                    // 保持 STARTED 供再次选择时向服务端核实，不写入会触发自动补传的 STOPPED。
                    creation.localExitSaved = true;
                    return;
                }
                creation.save(creation.session.with(LocalWorldSession.Stage.STOPPED, creation.session.folder()));
                if (creation.fenced) {
                    Minecraft.getInstance().execute(() -> {
                        creation.finishMessage = "ownership_lost";
                        creation.finishPending = false;
                        creation.finishScreenShown = false;
                    });
                    return;
                }
                Minecraft.getInstance().execute(creation::uploadStopped);
            } catch (Exception failure) {
                Minecraft.getInstance().execute(() -> {
                    creation.finishMessage = creation.fenced ? "ownership_lost" : "save_failed";
                    creation.finishPending = false;
                    creation.finishScreenShown = false;
                });
            }
        });
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft client = Minecraft.getInstance();
        SharedWorldConnection.tick();
        Creation creation = active;
        var server = client.getSingleplayerServer();
        if (creation != null && !creation.finishing && !creation.fenced && client.player != null && client.level != null
            && server != null && matching(server) == creation) {
            long now = net.minecraft.Util.getMillis();
            // 本地玩家对象早于地形加载界面关闭，不把加载时间算入两秒保护期。
            switch (creation.start.tick(now, client.screen == null && client.getOverlay() == null)) {
                case WAIT -> { return; }
                case CONFIRM -> {
                    IO.execute(creation::confirmStart);
                    return;
                }
                case DISCONNECT -> {
                    WorldRelay.LOGGER.warn("Start confirmation unavailable, stopping locally without upload");
                    creation.finishing = true;
                    creation.stopHeartbeat();
                    client.level.disconnect();
                    client.disconnect(new SharedWorldOperationScreen(creation.parent, "saving_local", true, null));
                    return;
                }
                case PUBLISH -> { }
            }
            creation.displayCheckpoint(client, now);
            if (creation.tunnelHost == null && now >= creation.nextHostAttempt) {
                creation.nextHostAttempt = now + 5_000;
                if (server.isPublished() || server.publishServer(null, false, HttpUtil.getAvailablePort())) {
                    creation.tunnelHost = new SharedWorldHost(creation.settings, creation.user, creation.session, server.getPort(),
                        () -> client.execute(() -> {
                            creation.fenced = true;
                            client.gui.getChat().addMessage(Component.translatable("worldrelay.creation.ownership_lost"));
                        }));
                } else WorldRelay.LOGGER.warn("Shared world local listener could not be opened; ownership is retained");
            }
            if (creation.tunnelHost != null && now >= creation.nextPlayerCount) {
                creation.nextPlayerCount = now + 1_000;
                var host = creation.tunnelHost;
                server.execute(() -> host.players(server.getPlayerCount()));
            }
        }
        if (creation == null || !creation.finishing || client.level != null) return;
        if (creation.localExitSaved) {
            active = null;
            client.setScreen(creation.parent);
            return;
        }
        if (creation.finishScreenShown) return;
        creation.finishScreenShown = true;
        if (creation.finishMessage.equals("ownership_lost")) {
            creation.chooseReplacement();
            return;
        }
        String message = creation.finishPending && !creation.start.confirmed() ? "saving_local" : creation.finishMessage;
        client.setScreen(new SharedWorldOperationScreen(creation.parent, message, creation.finishPending,
            creation.finishMessage.equals("upload_failed") || creation.finishMessage.equals("ssh_unavailable")
                ? creation::uploadStopped : null,
            creation.finishPending ? creation.uploadProgress : null));
    }

}