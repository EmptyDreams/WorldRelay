package top.kmar.worldrelay.server.world;

import top.kmar.worldrelay.server.auth.UserStore;
import top.kmar.worldrelay.server.protocol.HostEndpoint;
import top.kmar.worldrelay.server.protocol.OwnershipView;
import top.kmar.worldrelay.server.protocol.WorldSummary;
import top.kmar.worldrelay.snapshot.SnapshotFiles;
import top.kmar.worldrelay.snapshot.SnapshotPayload;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** 唯一的元数据写入入口；仅未确认的临时任期可以超时，正式所有权始终持久保留。 */
public final class WorldStore implements AutoCloseable {

    private java.util.function.Consumer<String> tunnelInvalidated = ignored -> {};
    private java.util.function.Predicate<String> tunnelAvailable = ignored -> true;
    private java.util.function.Predicate<String> userEnabled = ignored -> true;

    public synchronized void configureUsers(java.util.function.Predicate<String> enabled) {
        userEnabled = Objects.requireNonNull(enabled);
    }

    public synchronized void checkUserAccess(String username) throws WorldAccessException {
        if (!userEnabled.test(username)) throw new WorldAccessException(403, "USER_DISABLED", "User access is disabled");
    }

    /** 回调只进行内存状态更新与异步关闭，不得在存储锁中等待网络。 */
    public synchronized void configureTunnels(java.util.function.Consumer<String> invalidated, java.util.function.Predicate<String> available) {
        tunnelInvalidated = Objects.requireNonNull(invalidated);
        tunnelAvailable = Objects.requireNonNull(available);
    }

    public synchronized void checkTunnelOwner(String world, Identity identity) throws WorldAccessException {
        Entry entry = owned(world, identity);
        var phase = entry.metadata.state().phase();
        if (phase != WorldPhase.STARTING && phase != WorldPhase.RUNNING)
            throw conflict("INVALID_PHASE", "World is not ready for a host tunnel");
    }

    public synchronized void checkOperatorReader(String world, Identity identity) throws WorldAccessException {
        var phase = owned(world, identity).metadata.state().phase();
        if (phase != WorldPhase.TRIAL && phase != WorldPhase.STARTING && phase != WorldPhase.RUNNING)
            throw conflict("INVALID_PHASE", "World is not ready for operator sync");
    }

    public synchronized Identity joinTunnelOwner(String world) throws WorldAccessException {
        Entry entry = entry(world);
        if (!status(entry).equals("RUNNING")) throw conflict("HOST_UNAVAILABLE", "World is not accepting players");
        var state = entry.metadata.state();
        var owner = state.owner();
        return new Identity(owner.username(), owner.deviceId(), owner.sessionId(), state.epoch());
    }

    public synchronized void tunnelOffline(String world, Identity identity) {
        try {
            owned(world, identity).joinReady = false;
        } catch (WorldAccessException ignored) { /* 旧登记不能撤下新任期。 */ }
    }

    // UTF-8 元数据总上限；历史按任期从旧到新淘汰，保留权威版本回执和最近一条取消审计。
    static final int MAX_METADATA_BYTES = 1024 * 1024;
    private final Path root;
    private final FileChannel lockChannel;
    private final FileLock fileLock;
    private final DirectoryPublisher publisher;
    private final DirectoryPublisher metadataPublisher;
    private final Supplier<UUID> idGenerator;
    private final LongSupplier ticker;
    private final int heartbeatIntervalSeconds;
    private final int heartbeatTimeoutSeconds;
    private final long heartbeatTimeoutNanos;
    private final Clock clock;
    private final Map<String, Entry> worlds = new TreeMap<>();
    private final Set<Download> downloads = ConcurrentHashMap.newKeySet();
    private final Set<String> names = new HashSet<>();
    private boolean closed;

    public enum ReadyStage {SAVE_SYNCED, START_CONFIRMED, RESUME, PORT_OPENED}

    public enum StopStage {BEGIN, UPLOAD_COMPLETE}

    public record Identity(String username, String deviceId, String sessionId, long epoch) {

        public Identity {
            UserStore.validateUsername(username);
            validateId(deviceId);
            validateId(sessionId);
            if (epoch < 1) throw new IllegalArgumentException("Invalid epoch");
        }

    }

    public record Acquisition(boolean acquired, OwnershipView view) {

    }

    private static final class Entry {

        WorldMetadata metadata;
        boolean seen;
        long lastSeen;
        Instant lastContactAt;
        boolean joinReady;
        Integer players;
        boolean unavailable;
        WorldBackups.Restore restore;
        String restoreSource;

        Entry(WorldMetadata metadata) {
            this.metadata = metadata;
        }

    }

    private WorldStore(
        Path root, FileChannel channel, FileLock fileLock, DirectoryPublisher publisher,
        Supplier<UUID> idGenerator, DirectoryPublisher metadataPublisher, LongSupplier ticker,
        int interval, int timeout, Clock clock
    ) {
        this.root = root;
        this.lockChannel = channel;
        this.fileLock = fileLock;
        this.publisher = publisher;
        this.idGenerator = idGenerator;
        this.metadataPublisher = metadataPublisher;
        this.ticker = ticker;
        this.heartbeatIntervalSeconds = interval;
        this.heartbeatTimeoutSeconds = timeout;
        this.heartbeatTimeoutNanos = timeout * 1_000_000_000L;
        this.clock = Objects.requireNonNull(clock);
    }

    public static WorldStore open(Path directory) throws IOException {
        return open(directory, 10, 30);
    }

    public static WorldStore open(Path directory, int interval, int timeout) throws IOException {
        return open(directory, WorldStore::atomicMove, UUID::randomUUID, WorldStore::atomicMove,
            System::nanoTime, interval, timeout);
    }

    static WorldStore open(Path directory, DirectoryPublisher publisher) throws IOException {
        return open(directory, publisher, UUID::randomUUID);
    }

    static WorldStore open(Path directory, DirectoryPublisher publisher, Supplier<UUID> idGenerator) throws IOException {
        return open(directory, publisher, idGenerator, WorldStore::atomicMove, System::nanoTime, 10, 30);
    }

    // 显式注入发布器和单调时钟，验证不确定写盘结果及超时，无需真实等待或反射。
    static WorldStore open(
        Path directory, DirectoryPublisher publisher, Supplier<UUID> idGenerator,
        DirectoryPublisher metadataPublisher, LongSupplier ticker, int interval, int timeout
    ) throws IOException {
        return open(directory, publisher, idGenerator, metadataPublisher, ticker, interval, timeout, Clock.systemUTC());
    }

    static WorldStore open(
        Path directory, DirectoryPublisher publisher, Supplier<UUID> idGenerator,
        DirectoryPublisher metadataPublisher, LongSupplier ticker, int interval, int timeout, Clock clock
    ) throws IOException {
        if (interval < 1 || timeout <= interval) throw new IllegalArgumentException("Invalid heartbeat timing");
        Objects.requireNonNull(ticker);
        Files.createDirectories(directory.toAbsolutePath().normalize());
        Path root = directory.toRealPath();
        Path lockFile = root.resolve(".lock");
        if (Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) requireLocalPath(lockFile, false);
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
        try {
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException failure) {
                throw new IOException("World store is already in use");
            }
            if (lock == null) throw new IOException("World store is already in use");
            WorldStore store = new WorldStore(root, channel, lock, publisher, idGenerator, metadataPublisher,
                ticker, interval, timeout, clock);
            store.load();
            return store;
        } catch (IOException | RuntimeException | Error failure) {
            try {
                channel.close();
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    public synchronized List<WorldSummary> list() {
        ensureOpen();
        expireReservations();
        return worlds.values().stream().map(this::summary).toList();
    }

    public synchronized void expireReservations() {
        if (!closed) worlds.values().forEach(this::expireReservation);
    }

    // 与确认、续约和下一次获取共用同一把锁；后台扫描间隙的迟到请求也不能复活过期任期。
    private void expireReservation(Entry entry) {
        var state = entry.metadata.state();
        if (entry.unavailable || !state.phase().provisional()
            || ticker.getAsLong() - entry.lastSeen < heartbeatTimeoutNanos) return;
        try {
            revokeReservation(entry);
        } catch (IOException | RuntimeException failure) {
            entry.unavailable = true;
            System.getLogger(getClass().getName()).log(System.Logger.Level.ERROR,
                "Could not persist expired reservation, blocking world " + entry.metadata.worldId(), failure);
        }
    }

    record AdminState(WorldMetadata metadata, String status, boolean online, boolean unavailable,
                      Instant lastContactAt, boolean restoring, Integer players) {

    }

    synchronized List<AdminState> adminStates() {
        ensureOpen();
        return worlds.values().stream().map(this::adminState).toList();
    }

    synchronized AdminState adminState(String worldId) throws WorldAccessException {
        ensureOpen();
        validateId(worldId);
        Entry entry = worlds.get(worldId);
        if (entry == null) throw new WorldAccessException(404, "WORLD_NOT_FOUND", "World not found");
        return adminState(entry);
    }

    private AdminState adminState(Entry entry) {
        expireReservation(entry);
        boolean online = entry.metadata.state().owner() != null && online(entry, ticker.getAsLong());
        return new AdminState(entry.metadata, status(entry), online, entry.unavailable, entry.lastContactAt,
            entry.restore != null, entry.players);
    }

    public synchronized void rename(String worldId, String expectedName, String name) throws IOException, WorldAccessException {
        validateName(expectedName);
        validateName(name);
        Entry entry = entry(worldId);
        if (entry.metadata.name().equals(name)) return;
        if (!entry.metadata.name().equals(expectedName)) throw conflict("WORLD_CHANGED", "World name changed; query it again");
        if (names.contains(name)) throw conflict("WORLD_NAME_EXISTS", "World name already exists");
        var old = entry.metadata;
        try {
            persist(entry, new WorldMetadata(worldId, name, old.createdAt(), old.state(), old.cancellations(), old.commits(), old.allowOfflinePlayers()));
        } catch (IOException | RuntimeException | Error failure) {
            if (entry.unavailable) names.add(name); // 不确定是否发布成功时，两种名称都不能分配给另一世界。
            throw failure;
        }
        names.remove(expectedName);
        names.add(name);
    }

    private Entry deletable(String worldId) throws WorldAccessException {
        Entry entry = entry(worldId);
        if (entry.metadata.state().owner() != null) throw conflict("WORLD_OWNED", "Owned worlds cannot be deleted");
        if (entry.restore != null) throw conflict("RESTORE_IN_PROGRESS", "A backup restore is in progress");
        return entry;
    }

    public record Deletion(String worldId, String deleteId, String expectedName, long expectedEpoch,
                           Long expectedVersion, String metadataHash) {

        public Deletion {
            validateId(worldId);
            validateId(deleteId);
            validateName(expectedName);
            if (expectedEpoch < 0 || expectedVersion != null && expectedVersion < 1
                || metadataHash == null || !metadataHash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid deletion preview");
        }

    }

    synchronized Deletion previewDeletion(String worldId) throws IOException, WorldAccessException {
        var metadata = deletable(worldId).metadata;
        return new Deletion(worldId, UUID.randomUUID().toString(), metadata.name(), metadata.state().epoch(),
            metadata.state().committedVersion(), metadataHash(root.resolve(worldId)));
    }

    private String metadataHash(Path directory) throws IOException {
        requireLocalPath(directory, true);
        Path file = directory.resolve("world.json");
        requireLocalPath(file, false);
        return SnapshotFiles.hashFile(file);
    }

    /** 在所有权锁内原子撤下目录；回收目录继续由既有临时目录保留策略管理。 */
    synchronized Instant delete(Deletion request) throws IOException, WorldAccessException {
        ensureOpen();
        Path source = root.resolve(request.worldId());
        Path target = root.resolve(".deleted-" + request.worldId() + "-" + request.deleteId());
        Entry existing = worlds.get(request.worldId());
        if (existing == null && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!metadataHash(target).equals(request.metadataHash())) throw conflict("DELETE_CONFLICT", "Deletion request differs");
            var archived = WorldMetadata.parse(Files.readString(target.resolve("world.json"), StandardCharsets.UTF_8));
            if (deletionDiffers(archived, request)) throw conflict("DELETE_CONFLICT", "Deletion request differs");
            SnapshotFiles.forceDirectory(root);
            return Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toInstant();
        }
        Entry entry = deletable(request.worldId());
        var metadata = entry.metadata;
        if (deletionDiffers(metadata, request)
            || !metadataHash(source).equals(request.metadataHash())) throw conflict("WORLD_CHANGED", "World changed; preview deletion again");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw conflict("DELETE_CONFLICT", "Deletion ID is already used");
        // 在移动前刷新回收起点，避免旧目录的修改时间导致它被立即清理。
        Files.setLastModifiedTime(source, java.nio.file.attribute.FileTime.from(clock.instant()));
        try {
            publisher.publish(source, target);
            SnapshotFiles.forceDirectory(root);
        } catch (IOException | RuntimeException | Error failure) {
            if (Files.notExists(source, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                worlds.remove(request.worldId());
                names.remove(metadata.name());
            } else if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) entry.unavailable = true;
            throw failure;
        }
        worlds.remove(request.worldId());
        names.remove(metadata.name());
        tunnelInvalidated.accept(request.worldId());
        return Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toInstant();
    }

    private static boolean deletionDiffers(WorldMetadata metadata, Deletion request) {
        return !metadata.worldId().equals(request.worldId()) || !metadata.name().equals(request.expectedName())
            || metadata.state().epoch() != request.expectedEpoch()
            || !Objects.equals(metadata.state().committedVersion(), request.expectedVersion());
    }

    /** 创建、原子发布和内存更新在同一个同步边界中。 */
    public synchronized WorldSummary create(String name) throws IOException {
        return create(name, false);
    }

    /** 登录模式只在登记时指定，之后的状态、版本变更均保留该值。 */
    public synchronized WorldSummary create(String name, boolean allowOfflinePlayers) throws IOException {
        ensureOpen();
        validateName(name);
        if (names.contains(name)) return null;
        String id;
        do {
            id = idGenerator.get().toString();
        }
        while (worlds.containsKey(id) || Files.exists(root.resolve(id), LinkOption.NOFOLLOW_LINKS));
        Entry entry = new Entry(new WorldMetadata(id, name, Instant.now().toString(), WorldMetadata.State.free(), List.of(), List.of(), allowOfflinePlayers));
        Path temporary = Files.createTempDirectory(root, ".creating-");
        try {
            writeForced(temporary.resolve("world.json"), entry.metadata.toJson(), StandardOpenOption.CREATE_NEW);
            publisher.publish(temporary, root.resolve(id));
        } catch (IOException | RuntimeException | Error failure) {
            try {
                Files.deleteIfExists(temporary.resolve("world.json"));
                Files.deleteIfExists(temporary);
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        worlds.put(id, entry);
        names.add(name);
        return summary(entry);
    }

    public synchronized Acquisition acquire(String worldId, String username, String deviceId, String requestId)
        throws IOException, WorldAccessException {
        return acquire(worldId, username, deviceId, requestId, null, null);
    }

    /** 预览只读；真正授予本地存档的新任期时还须在 acquire 的同一原子边界内复核。 */
    public synchronized boolean canReuseLocal(String worldId, String username, String deviceId, long sourceEpoch, Long baseVersion)
        throws WorldAccessException {
        UserStore.validateUsername(username);
        checkUserAccess(username);
        validateId(deviceId);
        return canReuseLocal(entry(worldId), username, deviceId, sourceEpoch, baseVersion);
    }

    private static boolean canReuseLocal(Entry entry, String username, String deviceId, long sourceEpoch, Long baseVersion) {
        var state = entry.metadata.state();
        if (sourceEpoch < 1 || sourceEpoch > Long.MAX_VALUE - 2 || entry.restore != null || state.phase() != WorldPhase.FREE
            || state.epoch() != sourceEpoch + 1 || !Objects.equals(baseVersion, state.committedVersion())
            || entry.metadata.cancellations().isEmpty()) return false;
        var last = entry.metadata.cancellations().getLast();
        return (last.phase() == null || !last.phase().provisional()) && last.epoch() == sourceEpoch && last.owner().username().equals(username)
            && last.owner().deviceId().equals(deviceId);
    }

    public synchronized Acquisition acquire(
        String worldId, String username, String deviceId, String requestId,
        Long sourceEpoch, Long sourceBaseVersion
    )
        throws IOException, WorldAccessException {
        return acquire(worldId, username, deviceId, requestId, sourceEpoch, sourceBaseVersion, WorldPhase.PREPARING);
    }

    public synchronized Acquisition reserve(String worldId, String username, String deviceId, String requestId)
        throws IOException, WorldAccessException {
        return acquire(worldId, username, deviceId, requestId, null, null, WorldPhase.RESERVED);
    }

    private Acquisition acquire(String worldId, String username, String deviceId, String requestId,
                                Long sourceEpoch, Long sourceBaseVersion, WorldPhase initial)
        throws IOException, WorldAccessException {
        UserStore.validateUsername(username);
        checkUserAccess(username);
        validateId(deviceId);
        validateId(requestId);
        Entry entry = entry(worldId);
        var state = entry.metadata.state();
        if (entry.restore != null) throw conflict("RESTORE_IN_PROGRESS", "A backup restore is in progress");
        for (var committed : entry.metadata.commits()) {
            if (committed.checkpoint()) continue;
            var owner = committed.owner();
            if (owner.username().equals(username) && owner.deviceId().equals(deviceId) && owner.requestId().equals(requestId)) {
                throw conflict("ACQUISITION_COMPLETED", "Acquisition has already committed");
            }
        }
        for (var cancelled : entry.metadata.cancellations()) {
            var owner = cancelled.owner();
            if (owner.username().equals(username) && owner.deviceId().equals(deviceId) && owner.requestId().equals(requestId)) {
                throw conflict("ACQUISITION_CANCELLED", "Acquisition was cancelled");
            }
        }
        if (state.owner() != null) {
            var owner = state.owner();
            if (owner.username().equals(username) && owner.deviceId().equals(deviceId) && owner.requestId().equals(requestId)) {
                return new Acquisition(false, view(entry));
            }
            throw conflict("WORLD_OWNED", "World already has an owner");
        }
        if (sourceEpoch != null && !canReuseLocal(entry, username, deviceId, sourceEpoch, sourceBaseVersion))
            throw conflict("LOCAL_REUSE_NOT_ALLOWED", "World has another hosting term or its committed version changed");
        if (state.epoch() == Long.MAX_VALUE || initial.provisional() && state.epoch() == Long.MAX_VALUE - 1)
            throw conflict("EPOCH_EXHAUSTED", "World epoch is exhausted");
        var owner = new WorldMetadata.Owner(username, deviceId, UUID.randomUUID().toString(), requestId);
        persist(entry, new WorldMetadata.State(state.epoch() + 1, initial, owner,
            state.committedVersion(), state.committedVersion(), state.lastCommittedAt(), null));
        touch(entry);
        return new Acquisition(true, view(entry));
    }

    /** 恢复前只查任期，反复点击旧会话不能为未确认的启动续期。 */
    public synchronized OwnershipView inspect(String worldId, Identity identity) throws WorldAccessException {
        return view(owned(worldId, identity));
    }

    /** 与启动确认互斥。正式任期原样恢复，临时预约的撤销与重新获取只写一次元数据。 */
    public synchronized OwnershipView reopen(String worldId, Identity identity, Long baseVersion)
        throws IOException, WorldAccessException {
        checkUserAccess(identity.username());
        Entry entry = entry(worldId);
        var state = entry.metadata.state();
        var history = entry.metadata.cancellations();
        // 旧会话号作为新预约的请求号。回包丢失时仅允许原客户端取回尚未启动的同一份预约。
        if (state.phase() == WorldPhase.RESERVED && state.epoch() - 2 == identity.epoch()
            && state.owner().requestId().equals(identity.sessionId())
            && state.owner().username().equals(identity.username()) && state.owner().deviceId().equals(identity.deviceId())
            && !history.isEmpty() && history.getLast().matches(identity) && history.getLast().abandonId() == null) {
            checkBase(state, baseVersion);
            return view(entry);
        }
        checkOwner(state, identity);
        checkBase(state, baseVersion);
        if (!state.phase().provisional()) return view(entry);
        // 撤销、获取各占一个任期号，并为新预约到期保留一次撤销。
        if (state.epoch() > Long.MAX_VALUE - 3) throw conflict("EPOCH_EXHAUSTED", "World epoch is exhausted");
        var owner = new WorldMetadata.Owner(identity.username(), identity.deviceId(), UUID.randomUUID().toString(), identity.sessionId());
        replaceReservation(entry, new WorldMetadata.State(state.epoch() + 2, WorldPhase.RESERVED, owner,
            state.committedVersion(), state.committedVersion(), state.lastCommittedAt(), null));
        touch(entry);
        return view(entry);
    }

    public synchronized OwnershipView heartbeat(String worldId, Identity identity, Integer players) throws WorldAccessException {
        if (players != null && players < 0) throw new IllegalArgumentException("Invalid player count");
        Entry entry = owned(worldId, identity);
        touch(entry);
        if (players != null) entry.players = players;
        return view(entry);
    }

    /** 仅取消未确认的预约或旧版尚未生成的首次创建；与 ready 共用同步边界。 */
    public synchronized void cancelCreation(String worldId, Identity identity) throws IOException, WorldAccessException {
        Entry entry = entry(worldId);
        for (var cancellation : entry.metadata.cancellations()) {
            if (cancellation.abandonId() == null && cancellation.matches(identity)) return; // 不影响后来取得的所有权。
        }
        entry = owned(worldId, identity);
        var state = entry.metadata.state();
        if (!state.phase().provisional() && (state.phase() != WorldPhase.PREPARING || state.committedVersion() != null)) {
            throw conflict("INVALID_PHASE", "Only a provisional session or an unstarted new world can be cancelled");
        }
        if (state.epoch() == Long.MAX_VALUE) throw conflict("EPOCH_EXHAUSTED", "World epoch is exhausted");
        revokeReservation(entry);
    }

    private void revokeReservation(Entry entry) throws IOException {
        var state = entry.metadata.state();
        replaceReservation(entry, new WorldMetadata.State(Math.incrementExact(state.epoch()), WorldPhase.FREE, null, null,
            state.committedVersion(), state.lastCommittedAt(), null));
    }

    private void replaceReservation(Entry entry, WorldMetadata.State next) throws IOException {
        var state = entry.metadata.state();
        var history = new ArrayList<>(entry.metadata.cancellations());
        history.add(new WorldMetadata.Cancellation(state.owner(), state.epoch(), clock.instant().toString(),
            null, null, null, state.phase().provisional() ? state.phase() : null, null));
        persist(entry, new WorldMetadata(entry.metadata.worldId(), entry.metadata.name(), entry.metadata.createdAt(),
            next, history, entry.metadata.commits(), entry.metadata.allowOfflinePlayers()));
        entry.seen = false;
        entry.joinReady = false;
        entry.players = null;
    }

    public synchronized WorldAbandonment.Request previewAbandon(String worldId) throws WorldAccessException {
        Entry entry = entry(worldId);
        var state = entry.metadata.state();
        if (entry.restore != null) throw conflict("RESTORE_IN_PROGRESS", "A backup restore is in progress");
        if (state.owner() == null) throw conflict("WORLD_NOT_OWNED", "World has no progress owner to abandon");
        if (state.epoch() == Long.MAX_VALUE) throw conflict("EPOCH_EXHAUSTED", "Ownership epoch is exhausted");
        return new WorldAbandonment.Request(worldId, UUID.randomUUID().toString(), state.epoch(), state.committedVersion(),
            state.phase(), state.owner().username(), state.lastCommittedAt(), "");
    }

    /** 管理员二次确认后原子撤销旧任期；回执和审计先落盘，才能重新接受获取请求。 */
    public synchronized WorldAbandonment.Result abandon(WorldAbandonment.Request request) throws IOException, WorldAccessException {
        Entry entry = entry(request.worldId());
        for (var audit : entry.metadata.cancellations()) {
            if (!request.abandonId().equals(audit.abandonId())) continue;
            if (audit.epoch() != request.expectedEpoch() || !Objects.equals(audit.committedVersion(), request.expectedVersion())
                || audit.phase() != request.expectedPhase() || !audit.owner().username().equals(request.ownerUsername())
                || !Objects.equals(audit.lastCommittedAt(), request.lastCommittedAt()) || !audit.reason().equals(request.reason()))
                throw conflict("ABANDON_CONFLICT", "Abandonment ID was used for a different request");
            return abandonmentResult(request.worldId(), audit);
        }
        var state = entry.metadata.state();
        if (entry.restore != null) throw conflict("RESTORE_IN_PROGRESS", "A backup restore is in progress");
        if (state.owner() == null) throw conflict("WORLD_NOT_OWNED", "World has no progress owner to abandon");
        if (state.epoch() != request.expectedEpoch() || !Objects.equals(state.committedVersion(), request.expectedVersion())
            || state.phase() != request.expectedPhase() || !state.owner().username().equals(request.ownerUsername())
            || !Objects.equals(state.lastCommittedAt(), request.lastCommittedAt()))
            throw conflict("WORLD_CHANGED", "Owner or world state changed since the abandonment preview");
        var audit = new WorldMetadata.Cancellation(state.owner(), state.epoch(), clock.instant().toString(), request.abandonId(),
            state.committedVersion(), state.lastCommittedAt(), state.phase(), request.reason());
        var history = new ArrayList<>(entry.metadata.cancellations());
        history.add(audit);
        var free = new WorldMetadata.State(Math.addExact(state.epoch(), 1), WorldPhase.FREE, null, null,
            state.committedVersion(), state.lastCommittedAt(), null);
        persist(entry, new WorldMetadata(entry.metadata.worldId(), entry.metadata.name(), entry.metadata.createdAt(), free,
            history, entry.metadata.commits(), entry.metadata.allowOfflinePlayers()));
        entry.seen = false;
        entry.joinReady = false;
        entry.players = null;
        System.getLogger(getClass().getName()).log(System.Logger.Level.INFO,
            "Local admin abandoned world {0}, owner={1}, revokedEpoch={2}, retainedVersion={3}, abandonId={4}",
            request.worldId(), audit.owner().username(), audit.epoch(), audit.committedVersion(), audit.abandonId());
        return abandonmentResult(request.worldId(), audit);
    }

    private static WorldAbandonment.Result abandonmentResult(String worldId, WorldMetadata.Cancellation audit) {
        return new WorldAbandonment.Result(worldId, audit.abandonId(), audit.owner().username(), audit.epoch(), audit.epoch() + 1,
            audit.committedVersion(), audit.lastCommittedAt(), audit.cancelledAt());
    }

    public synchronized OwnershipView ready(
        String worldId, Identity identity, ReadyStage stage,
        Long baseVersion, HostEndpoint endpoint
    ) throws IOException, WorldAccessException {
        Objects.requireNonNull(stage);
        Entry entry = owned(worldId, identity);
        var state = entry.metadata.state();
        if (stage == ReadyStage.START_CONFIRMED) {
            if (endpoint != null) throw new IllegalArgumentException("Unexpected endpoint");
            checkBase(state, baseVersion);
            if (state.phase() == WorldPhase.TRIAL) {
                // 持久化确认后才应答。尚未登记实际端点，访客仍不能加入。
                persist(entry, state.transition(WorldPhase.STARTING, null));
            } else if (state.phase() != WorldPhase.STARTING && state.phase() != WorldPhase.RUNNING) {
                throw conflict("INVALID_PHASE", "World is not awaiting start confirmation");
            }
            touch(entry);
            return view(entry);
        }
        if (stage == ReadyStage.RESUME) {
            if (state.phase().provisional()) throw conflict("START_UNCONFIRMED", "Start has not been confirmed");
            if (endpoint != null) throw new IllegalArgumentException("Unexpected endpoint");
            checkBase(state, baseVersion);
            // 已进入上传阶段的世界只允许重试提交，不能重开可写副本。
            if (state.phase() == WorldPhase.COMMITTING) throw conflict("INVALID_PHASE", "World is already committing");
            if (state.phase() != WorldPhase.STARTING) persist(entry, state.transition(WorldPhase.STARTING, null));
            tunnelInvalidated.accept(worldId);
            entry.joinReady = false;
            entry.players = null;
            touch(entry);
            return view(entry);
        }
        if (state.phase() == WorldPhase.STOPPING || state.phase() == WorldPhase.COMMITTING) {
            throw conflict("INVALID_PHASE", "World is already stopping");
        }
        if (stage == ReadyStage.SAVE_SYNCED) {
            if (endpoint != null) throw new IllegalArgumentException("Unexpected endpoint");
            checkBase(state, baseVersion);
            if (state.phase() == WorldPhase.RESERVED) persist(entry, state.transition(WorldPhase.TRIAL, null));
            if (state.phase() == WorldPhase.PREPARING) persist(entry, state.transition(WorldPhase.STARTING, null));
            // STARTING/RUNNING 的迟到重试不改变阶段，也不恢复端点。
            touch(entry);
        } else {
            Objects.requireNonNull(endpoint);
            if (state.phase() != WorldPhase.STARTING && state.phase() != WorldPhase.RUNNING) {
                throw conflict("INVALID_PHASE", "Save must be ready before opening the port");
            }
            if (state.phase() == WorldPhase.RUNNING && !endpoint.equals(state.endpoint())) {
                throw conflict("ENDPOINT_CONFLICT", "Host endpoint differs from the registered endpoint");
            }
            if (state.phase() == WorldPhase.STARTING) persist(entry, state.transition(WorldPhase.RUNNING, endpoint));
            touch(entry);
            entry.joinReady = true;
        }
        return view(entry);
    }

    public synchronized OwnershipView stop(String worldId, Identity identity, StopStage stage, Long baseVersion)
        throws IOException, WorldAccessException {
        Objects.requireNonNull(stage);
        Entry entry = owned(worldId, identity);
        var state = entry.metadata.state();
        if (state.phase().provisional()) throw conflict("START_UNCONFIRMED", "Start has not been confirmed");
        boolean stopping = state.phase() == WorldPhase.STOPPING || state.phase() == WorldPhase.COMMITTING;
        if (stage == StopStage.BEGIN) {
            if (!stopping) {
                persist(entry, state.transition(WorldPhase.STOPPING, null));
            }
        } else {
            checkBase(state, baseVersion);
            if (!stopping) {
                throw conflict("INVALID_PHASE", "Stop must begin before upload completion");
            }
            // 这里只持久化客户端上传完成的声明，没有校验、发布或解锁副作用。
            if (state.phase() == WorldPhase.STOPPING) persist(entry, state.transition(WorldPhase.COMMITTING, null));
        }
        touch(entry);
        entry.joinReady = false;
        return view(entry);
    }

    private Entry entry(String worldId) throws WorldAccessException {
        ensureOpen();
        validateId(worldId);
        Entry entry = worlds.get(worldId);
        if (entry == null) throw new WorldAccessException(404, "WORLD_NOT_FOUND", "World not found");
        expireReservation(entry);
        if (entry.unavailable) throw new WorldAccessException(503, "WORLD_STATE_UNAVAILABLE", "World state requires server recovery");
        return entry;
    }

    public record SnapshotSource(Path directory, String manifestHash) {

    }

    /** 只有本存储能创建下载授权，路径固定为当前世界的已提交版本。每把密钥独立保护一份引用。 */
    public final class Download {
        private final String username;
        private final String worldId;
        private final Path directory;

        private Download(String username, String worldId, Path directory) {
            this.username = username;
            this.worldId = worldId;
            this.directory = directory;
        }

        public String username() { return username; }
        public String worldId() { return worldId; }
        public Path directory() { return directory; }

        // 撤销密钥时持有 UserStore 锁，不能再反向获取 WorldStore 锁。
        public void release() { downloads.remove(this); }
    }

    synchronized Download pinDownload(String worldId, Identity owner, Long base, SnapshotSource verified)
        throws IOException, WorldAccessException {
        var current = prepareTransfer(worldId, owner, base, false);
        if (current == null || !current.equals(verified)) throw conflict("SNAPSHOT_UNAVAILABLE", "Download snapshot changed");
        var download = new Download(owner.username(), worldId, current.directory());
        downloads.add(download);
        return download;
    }

    /** 只在很短的同步边界中检查任期；复制、摘要计算不持有全局所有权锁。 */
    public synchronized SnapshotSource prepareTransfer(String worldId, Identity identity, Long baseVersion, boolean upload)
        throws IOException, WorldAccessException {
        return prepareTransfer(worldId, identity, baseVersion, upload, false);
    }

    synchronized SnapshotSource prepareTransfer(String worldId, Identity identity, Long baseVersion, boolean upload, boolean checkpoint)
        throws IOException, WorldAccessException {
        Entry entry = owned(worldId, identity);
        var state = entry.metadata.state();
        checkBase(state, baseVersion);
        if (checkpoint) {
            if (state.phase() != WorldPhase.RUNNING) throw conflict("INVALID_PHASE", "A checkpoint requires a running world");
        } else if (upload) {
            if (state.phase() != WorldPhase.STOPPING && state.phase() != WorldPhase.COMMITTING) {
                throw conflict("INVALID_PHASE", "World must be stopped before upload");
            }
            if (state.phase() == WorldPhase.STOPPING) persist(entry, state.transition(WorldPhase.COMMITTING, null));
        } else if (!state.phase().provisional() && state.phase() != WorldPhase.PREPARING && state.phase() != WorldPhase.STARTING) {
            throw conflict("INVALID_PHASE", "World cannot be downloaded in this phase");
        }
        touch(entry);
        if (baseVersion == null) return null;
        if (entry.metadata.commits().isEmpty()) throw conflict("SNAPSHOT_UNAVAILABLE", "Committed snapshot is unavailable");
        var receipt = entry.metadata.commits().getLast();
        Path path = root.resolve(worldId).resolve("snapshots").resolve(receipt.uploadId());
        requireLocalPath(path, true);
        return new SnapshotSource(path, receipt.manifestHash());
    }

    /** 响应丢失后即使已有下一位房主，也能用原身份和原摘要查询幂等结果。 */
    public synchronized Long committedResult(String worldId, Identity identity, String uploadId, String hash, Long base)
        throws WorldAccessException {
        return committedResult(worldId, identity, uploadId, hash, base, false);
    }

    synchronized Long committedResult(String worldId, Identity identity, String uploadId, String hash, Long base, boolean checkpoint)
        throws WorldAccessException {
        validateId(uploadId);
        for (var receipt : entry(worldId).metadata.commits()) {
            if (!receipt.uploadId().equals(uploadId)) continue;
            if (!receipt.matches(identity)) throw new WorldAccessException(403, "OWNER_MISMATCH", "Commit identity does not match");
            if (receipt.checkpoint() != checkpoint || !receipt.manifestHash().equals(hash) || !Objects.equals(receipt.baseVersion(), base)) {
                throw conflict("COMMIT_CONFLICT", "Commit request differs from published snapshot");
            }
            return receipt.version();
        }
        return null;
    }

    public synchronized Path candidateDirectory(String worldId, Identity identity) throws IOException, WorldAccessException {
        owned(worldId, identity);
        return Files.createTempDirectory(root.resolve(worldId), ".candidate-");
    }

    record RetentionWorld(WorldMetadata metadata, boolean unavailable) {

    }

    synchronized List<RetentionWorld> retentionWorlds() {
        ensureOpen();
        return worlds.values().stream().map(entry -> new RetentionWorld(entry.metadata, entry.unavailable)).toList();
    }

    Path directory() {
        return root;
    }

    record BackupState(WorldMetadata metadata, boolean canRestore) {

    }

    synchronized BackupState backupState(String worldId) throws WorldAccessException {
        Entry entry = entry(worldId);
        return new BackupState(entry.metadata, entry.metadata.state().owner() == null && entry.restore == null);
    }

    synchronized WorldBackups.Result restoreResult(WorldBackups.Restore request) throws WorldAccessException {
        for (var commit : entry(request.worldId()).metadata.commits()) {
            if (!commit.uploadId().equals(request.restoreId())) continue;
            if (!Objects.equals(commit.restoredFromVersion(), request.backupVersion())
                || !Objects.equals(commit.baseVersion(), request.expectedVersion())
                || commit.epoch() != request.expectedEpoch() + 1 || !commit.manifestHash().equals(request.manifestHash()))
                throw conflict("RESTORE_CONFLICT", "Restore ID was used for a different operation");
            return new WorldBackups.Result(request.worldId(), request.restoreId(), commit.restoredFromVersion(),
                commit.baseVersion(), commit.version(), commit.epoch(), commit.committedAt());
        }
        return null;
    }

    synchronized void checkRestore(WorldBackups.Restore request) throws WorldAccessException {
        if (restoreResult(request) != null) return;
        Entry entry = entry(request.worldId());
        if (entry.restore != null) {
            if (!entry.restore.equals(request)) throw conflict("RESTORE_IN_PROGRESS", "Another backup restore is in progress");
            return;
        }
        var state = entry.metadata.state();
        if (state.owner() != null) throw conflict("WORLD_NOT_FREE", "World must be unowned before restoring a backup");
        if (state.epoch() != request.expectedEpoch() || !Objects.equals(state.committedVersion(), request.expectedVersion()))
            throw conflict("WORLD_CHANGED", "World changed since the restore preview; request a new preview");
    }

    /** 这是本进程私有复制的短期互斥，不改变玩家所有权；进程退出后权威指针仍以磁盘元数据为准。 */
    synchronized boolean beginRestore(WorldBackups.Restore request, String source) throws IOException, WorldAccessException {
        if (restoreResult(request) != null) return false;
        checkRestore(request);
        Entry entry = entry(request.worldId());
        if (entry.restore != null) throw conflict("RESTORE_IN_PROGRESS", "This restore is already running");
        requireLocalPath(root.resolve(request.worldId()).resolve("snapshots").resolve(source), true);
        entry.restore = request;
        entry.restoreSource = source;
        return true;
    }

    synchronized Path restoreCandidate(WorldBackups.Restore request) throws IOException, WorldAccessException {
        requireRestore(request);
        return Files.createTempDirectory(root.resolve(request.worldId()), ".candidate-").resolve("payload");
    }

    private Entry requireRestore(WorldBackups.Restore request) throws WorldAccessException {
        Entry entry = entry(request.worldId());
        if (!request.equals(entry.restore)) throw conflict("RESTORE_NOT_RUNNING", "Restore reservation is no longer active");
        return entry;
    }

    synchronized void endRestore(WorldBackups.Restore request) {
        Entry entry = worlds.get(request.worldId());
        if (entry != null && !entry.unavailable && request.equals(entry.restore)) {
            entry.restore = null;
            entry.restoreSource = null;
        }
    }

    synchronized WorldBackups.Result publishRestore(WorldBackups.Restore request, Path candidate) throws IOException, WorldAccessException {
        Entry entry = requireRestore(request);
        var state = entry.metadata.state();
        long version = Math.addExact(request.expectedVersion(), 1), epoch = Math.addExact(state.epoch(), 1);
        String at = clock.instant().toString();
        var owner = new WorldMetadata.Owner("local-admin", request.restoreId(), request.restoreId(), request.restoreId());
        var commits = new ArrayList<>(entry.metadata.commits());
        commits.add(new WorldMetadata.Commit(request.restoreId(), owner, epoch, request.expectedVersion(), version,
            request.manifestHash(), at, request.backupVersion()));
        var free = new WorldMetadata.State(epoch, WorldPhase.FREE, null, null, version, at, null);
        var next = boundedMetadata(new WorldMetadata(request.worldId(), entry.metadata.name(), entry.metadata.createdAt(),
            free, entry.metadata.cancellations(), commits, entry.metadata.allowOfflinePlayers()));
        Path world = root.resolve(request.worldId());
        if (!candidate.getParent().getParent().equals(world) || !candidate.getParent().getFileName().toString().startsWith(".candidate-"))
            throw new IOException("Restore candidate must be private to world store");
        Path snapshots = world.resolve("snapshots"), target = snapshots.resolve(request.restoreId());
        requireLocalPath(snapshots, true);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            SnapshotPayload.verify(target, request.manifestHash());
        } else Files.move(candidate, target, StandardCopyOption.ATOMIC_MOVE);
        SnapshotFiles.forceDirectory(snapshots);
        SnapshotFiles.forceDirectory(world);
        persist(entry, next);
        entry.seen = false;
        entry.joinReady = false;
        entry.players = null;
        endRestore(request);
        return new WorldBackups.Result(request.worldId(), request.restoreId(), request.backupVersion(),
            request.expectedVersion(), version, epoch, at);
    }

    /** 备份索引与近期提交回执合并；读取不占用全局所有权锁，旧索引先于回执淘汰持久化。 */
    List<SnapshotReference> snapshotReferences(WorldMetadata metadata) throws IOException {
        Map<String, SnapshotReference> references = new HashMap<>();
        Path index = root.resolve(metadata.worldId()).resolve("snapshot-index");
        if (Files.exists(index, LinkOption.NOFOLLOW_LINKS)) {
            requireLocalPath(index, true);
            try (var files = Files.newDirectoryStream(index, "*.json")) {
                for (Path file : files) {
                    String id = file.getFileName().toString().replaceFirst("\\.json$", "");
                    if (isNotId(id)) continue;
                    requireLocalPath(file, false);
                    var reference = SnapshotReference.read(file);
                    if (!id.equals(reference.uploadId())) throw new IOException("Snapshot index ID mismatch");
                    if (metadata.state().committedVersion() != null && reference.version() <= metadata.state().committedVersion())
                        references.put(id, reference);
                }
            }
        }
        metadata.commits().forEach(commit -> references.put(commit.uploadId(), SnapshotReference.from(commit)));
        return references.values().stream().sorted(Comparator.comparingLong(SnapshotReference::version)).toList();
    }

    private Path snapshotIndex(String worldId, String uploadId) {
        return root.resolve(worldId).resolve("snapshot-index").resolve(uploadId + ".json");
    }

    synchronized void forgetMissingSnapshotIndex(String worldId, String uploadId) throws IOException {
        ensureOpen();
        Entry entry = worlds.get(worldId);
        if (entry == null || entry.unavailable
            || !Files.notExists(root.resolve(worldId).resolve("snapshots").resolve(uploadId), LinkOption.NOFOLLOW_LINKS)) return;
        Path file = snapshotIndex(worldId, uploadId);
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            requireLocalPath(file, false);
            Files.delete(file);
            SnapshotFiles.forceDirectory(file.getParent());
        }
    }

    /** 在元数据锁内重新判断，避免清理与发布或不确定写盘结果交错。 */
    synchronized Path retireBackup(WorldRetention.BackupDeletion request) throws IOException, WorldAccessException {
        Entry entry = entry(request.worldId());
        Path path = root.resolve(request.worldId()).resolve("snapshots").resolve(request.snapshotId());
        // 快照 ID 永不复用；已撤出的同一备份可安全重试，不会误删后续版本。
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        var state = entry.metadata.state();
        if (state.epoch() != request.expectedEpoch() || !Objects.equals(state.committedVersion(), request.expectedVersion())
            || state.owner() != null || entry.restore != null)
            throw conflict("WORLD_CHANGED", "World changed after backup deletion preview");
        var reference = snapshotReferences(entry.metadata).stream().filter(item -> item.uploadId().equals(request.snapshotId())
            && item.version() == request.backupVersion()).findFirst();
        if (reference.isEmpty()) throw conflict("BACKUP_CHANGED", "Backup no longer matches the deletion preview");
        Path trash = retireSnapshot(request.worldId(), request.snapshotId());
        if (trash == null) throw conflict("BACKUP_PROTECTED", "Current or pinned snapshots cannot be deleted");
        return trash;
    }

    /** 在元数据锁内重新判断，避免清理与发布或不确定写盘结果交错。 */
    synchronized Path retireSnapshot(String worldId, String uploadId) throws IOException {
        ensureOpen();
        Entry entry = worlds.get(worldId);
        if (entry == null || entry.unavailable) return null;
        var commits = entry.metadata.commits();
        if (commits.isEmpty() || commits.getLast().uploadId().equals(uploadId) || uploadId.equals(entry.restoreSource)) return null;
        Path snapshots = root.resolve(worldId).resolve("snapshots");
        Path snapshot = snapshots.resolve(uploadId);
        if (downloads.stream().anyMatch(download -> download.directory.equals(snapshot))) return null;
        if (commits.stream().noneMatch(commit -> commit.uploadId().equals(uploadId))) {
            Path index = snapshotIndex(worldId, uploadId);
            if (Files.notExists(index, LinkOption.NOFOLLOW_LINKS)) return null;
            requireLocalPath(index, false);
            var reference = SnapshotReference.read(index);
            if (!reference.uploadId().equals(uploadId) || reference.version() >= entry.metadata.state().committedVersion()) return null;
        }
        requireLocalPath(snapshots, true);
        Path trash = retire(snapshot);
        forgetMissingSnapshotIndex(worldId, uploadId);
        return trash;
    }

    synchronized Path retireTemporary(String worldId, Long epoch, Path path, boolean preserveOwned) throws IOException {
        ensureOpen();
        if (worldId != null) {
            Entry entry = worlds.get(worldId);
            if (entry == null) {
                if (Files.exists(root.resolve(worldId), LinkOption.NOFOLLOW_LINKS)) return null;
                return retire(path); // 删除世界遗留的孤立传输目录也受临时保留策略管理。
            }
            if (entry.unavailable) return null;
            var state = entry.metadata.state();
            // 未上传工作副本仍属有效任期时，离线或超过 TTL 也不能破坏恢复能力。
            if (preserveOwned && state.owner() != null && (epoch == null || epoch == state.epoch())) return null;
            if (path.getParent().equals(root.resolve(worldId).resolve("snapshots"))
                && (entry.metadata.commits().stream().anyMatch(commit -> commit.uploadId().equals(path.getFileName().toString()))
                || Files.exists(snapshotIndex(worldId, path.getFileName().toString()), LinkOption.NOFOLLOW_LINKS))) return null;
        }
        return retire(path);
    }

    private static Path retire(Path path) throws IOException {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        requireLocalPath(path, Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS));
        Path trash = path.resolveSibling(".retention-trash-" + UUID.randomUUID());
        Files.move(path, trash, StandardCopyOption.ATOMIC_MOVE);
        SnapshotFiles.forceDirectory(path.getParent());
        return trash;
    }

    /** candidate 由协调服务私有持有，SSH 从未获得此路径。 */
    public synchronized long publishSnapshot(
        String worldId, Identity identity, Long baseVersion,
        String uploadId, String hash, Path candidate
    ) throws IOException, WorldAccessException {
        return publishSnapshot(worldId, identity, baseVersion, uploadId, hash, candidate, false);
    }

    synchronized long publishSnapshot(String worldId, Identity identity, Long baseVersion, String uploadId,
                                      String hash, Path candidate, boolean checkpoint) throws IOException, WorldAccessException {
        Long completed = committedResult(worldId, identity, uploadId, hash, baseVersion, checkpoint);
        if (completed != null) return completed;
        if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Snapshot publication interrupted");
        Entry entry = owned(worldId, identity);
        var state = entry.metadata.state();
        checkBase(state, baseVersion);
        if (state.phase() != (checkpoint ? WorldPhase.RUNNING : WorldPhase.COMMITTING))
            throw conflict("INVALID_PHASE", "World phase no longer permits publication");
        long version = baseVersion == null ? 1 : Math.addExact(baseVersion, 1);
        var commits = new ArrayList<>(entry.metadata.commits());
        String committedAt = clock.instant().toString();
        commits.add(new WorldMetadata.Commit(uploadId, state.owner(), state.epoch(), baseVersion, version, hash, committedAt, null, checkpoint));
        var published = checkpoint
            ? new WorldMetadata.State(state.epoch(), WorldPhase.RUNNING, state.owner(), version, version, committedAt, state.endpoint())
            : new WorldMetadata.State(state.epoch(), WorldPhase.FREE, null, null, version, committedAt, null);
        var next = new WorldMetadata(worldId, entry.metadata.name(), entry.metadata.createdAt(), published, entry.metadata.cancellations(), commits, entry.metadata.allowOfflinePlayers());
        // 先淘汰超出容量的旧历史，再移动候选；备份的最小索引必须先落盘。
        next = boundedMetadata(next);
        Path world = root.resolve(worldId);
        if (!candidate.getParent().getParent().equals(world) || !candidate.getParent().getFileName().toString().startsWith(".candidate-")) {
            throw new IOException("Candidate must be private to world store");
        }
        Path snapshots = world.resolve("snapshots");
        Files.createDirectories(snapshots);
        requireLocalPath(snapshots, true);
        Path target = snapshots.resolve(uploadId);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            // 上次可能在快照落盘后、元数据提交前崩溃。旧候选只能按完全相同清单复用。
            SnapshotPayload.verify(target, hash);
        } else Files.move(candidate, target, StandardCopyOption.ATOMIC_MOVE);
        SnapshotFiles.forceDirectory(snapshots);
        SnapshotFiles.forceDirectory(world);
        persist(entry, next);
        if (!checkpoint) {
            entry.seen = false;
            entry.joinReady = false;
            entry.players = null;
        }
        return version;
    }

    private Entry owned(String worldId, Identity identity) throws WorldAccessException {
        checkUserAccess(identity.username());
        Entry entry = entry(worldId);
        checkOwner(entry.metadata.state(), identity);
        return entry;
    }

    private static void checkOwner(WorldMetadata.State state, Identity identity) throws WorldAccessException {
        var owner = state.owner();
        if (owner == null) {
            if (identity.epoch() < state.epoch()) throw conflict("STALE_EPOCH", "Ownership epoch was revoked");
            throw conflict("WORLD_NOT_OWNED", "World has no owner");
        }
        if (!owner.username().equals(identity.username()) || !owner.deviceId().equals(identity.deviceId())) {
            throw new WorldAccessException(403, "OWNER_MISMATCH", "Request does not belong to the owner");
        }
        if (state.epoch() != identity.epoch()) throw conflict("STALE_EPOCH", "Ownership epoch does not match");
        if (!owner.sessionId().equals(identity.sessionId())) throw conflict("SESSION_MISMATCH", "Ownership session does not match");
    }

    private static void checkBase(WorldMetadata.State state, Long version) throws WorldAccessException {
        if (!Objects.equals(state.baseVersion(), version)) throw conflict("BASE_VERSION_MISMATCH", "Base version does not match");
    }

    private static WorldAccessException conflict(String code, String message) {
        return new WorldAccessException(409, code, message);
    }

    private void touch(Entry entry) {
        long now = ticker.getAsLong();
        online(entry, now); // 超时后旧端点不能靠心跳恢复。
        entry.seen = true;
        entry.lastSeen = now;
        entry.lastContactAt = clock.instant();
    }

    private boolean online(Entry entry, long now) {
        if (!entry.seen || now - entry.lastSeen >= heartbeatTimeoutNanos) {
            entry.joinReady = false;
            entry.players = null;
            return false;
        }
        return true;
    }

    private String status(Entry entry) {
        var state = entry.metadata.state();
        if (entry.unavailable) return "RECOVERY_REQUIRED";
        if (entry.restore != null) return "COMMITTING";
        if (state.phase() == WorldPhase.RESERVED) return "PREPARING";
        if (state.phase() == WorldPhase.TRIAL) return "STARTING";
        if (state.owner() != null && (!online(entry, ticker.getAsLong())
            || (state.phase() == WorldPhase.RUNNING && (!entry.joinReady || !tunnelAvailable.test(entry.metadata.worldId())))))
            return "RECOVERY_REQUIRED";
        return state.phase().name();
    }

    private WorldSummary summary(Entry entry) {
        var metadata = entry.metadata;
        var state = metadata.state();
        String status = status(entry);
        return new WorldSummary(metadata.worldId(), metadata.name(), status,
            state.owner() == null ? null : state.owner().username(),
            state.owner() == null && !entry.unavailable ? Integer.valueOf(0) : entry.players, state.lastCommittedAt(),
            status.equals("RUNNING") ? state.endpoint() : null, metadata.allowOfflinePlayers());
    }

    private OwnershipView view(Entry entry) {
        var state = entry.metadata.state();
        String status = status(entry);
        var commits = entry.metadata.commits();
        return new OwnershipView(entry.metadata.worldId(), state.epoch(), state.owner().sessionId(), state.phase(), status,
            state.baseVersion(), state.committedVersion(), status.equals("RUNNING") ? state.endpoint() : null,
            heartbeatIntervalSeconds, heartbeatTimeoutSeconds, entry.metadata.allowOfflinePlayers(),
            commits.isEmpty() ? null : commits.getLast().manifestHash());
    }

    private void persist(Entry entry, WorldMetadata.State state) throws IOException {
        persist(entry, entry.metadata.withState(state));
    }

    private void persist(Entry entry, WorldMetadata next) throws IOException {
        Path directory = root.resolve(next.worldId());
        Path target = directory.resolve("world.json");
        try {
            requireLocalPath(directory, true);
            requireLocalPath(target, false);
        } catch (IOException failure) {
            entry.unavailable = true;
            throw failure;
        }
        next = boundedMetadata(next);
        Path temporary = Files.createTempFile(directory, ".world-", ".tmp");
        try {
            writeForced(temporary, next.toJson(), StandardOpenOption.TRUNCATE_EXISTING);
            try {
                metadataPublisher.publish(temporary, target);
                SnapshotFiles.forceDirectory(directory);
            } catch (IOException | RuntimeException | Error failure) {
                // 原子移动的异常可能意味着结果不确定，不能继续用旧内存授予或修改所有权。
                entry.unavailable = true;
                entry.joinReady = false;
                entry.players = null;
                throw failure;
            }
            boolean ownershipChanged = next.state().epoch() != entry.metadata.state().epoch()
                || !Objects.equals(next.state().owner(), entry.metadata.state().owner());
            entry.metadata = next;
            if (ownershipChanged || next.state().phase() != WorldPhase.STARTING && next.state().phase() != WorldPhase.RUNNING)
                tunnelInvalidated.accept(next.worldId());
        } finally {
            // 发布成功后的临时路径已消失；清理失败不能掩盖已完成的元数据提交。
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) { /* 遗留临时文件不参与加载。 */ }
        }
    }

    private record HistoryCut(int cancellations, int commits) {

        WorldMetadata apply(WorldMetadata metadata) {
            return metadata.withHistory(metadata.cancellations().subList(cancellations, metadata.cancellations().size()),
                metadata.commits().subList(commits, metadata.commits().size()));
        }

    }

    private static List<HistoryCut> historyCuts(WorldMetadata metadata) {
        var commits = metadata.commits();
        var cancellations = metadata.cancellations();
        int removableCommits = Math.max(0, commits.size() - 1);
        int removableCancellations = Math.max(0, cancellations.size() - 1);
        var cuts = new ArrayList<HistoryCut>(removableCommits + removableCancellations);
        int removedCommits = 0, removedCancellations = 0;
        // 两类历史分别保留连续的新记录；最新回执和审计不参与淘汰。
        while (removedCommits < removableCommits || removedCancellations < removableCancellations) {
            if (removedCancellations < removableCancellations && (removedCommits == removableCommits
                || cancellations.get(removedCancellations).epoch() <= commits.get(removedCommits).epoch())) {
                removedCancellations++;
            } else removedCommits++;
            cuts.add(new HistoryCut(removedCancellations, removedCommits));
        }
        return cuts;
    }

    private WorldMetadata boundedMetadata(WorldMetadata metadata) throws IOException {
        if (metadata.toJson().getBytes(StandardCharsets.UTF_8).length <= MAX_METADATA_BYTES) return metadata;
        var cuts = historyCuts(metadata);
        if (cuts.isEmpty() || cuts.getLast().apply(metadata).toJson().getBytes(StandardCharsets.UTF_8).length > MAX_METADATA_BYTES)
            throw new IOException("World metadata exceeds limit without removable history");
        // 二分寻找最小淘汰数量，避免一次积累大量历史时反复序列化造成平方级开销。
        int low = 0, high = cuts.size() - 1;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (cuts.get(middle).apply(metadata).toJson().getBytes(StandardCharsets.UTF_8).length
                <= MAX_METADATA_BYTES) high = middle;
            else low = middle + 1;
        }
        var cut = cuts.get(low);
        for (var commit : metadata.commits().subList(0, cut.commits())) {
            preserveSnapshotReference(metadata.worldId(), commit);
        }
        return cut.apply(metadata);
    }

    private void preserveSnapshotReference(String worldId, WorldMetadata.Commit commit) throws IOException {
        Path snapshot = root.resolve(worldId).resolve("snapshots").resolve(commit.uploadId());
        if (Files.notExists(snapshot, LinkOption.NOFOLLOW_LINKS)) return;
        requireLocalPath(snapshot, true);
        Path target = snapshotIndex(worldId, commit.uploadId());
        Files.createDirectories(target.getParent());
        requireLocalPath(target.getParent(), true);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) requireLocalPath(target, false);
        Path temporary = Files.createTempFile(target.getParent(), ".index-", ".tmp");
        try {
            writeForced(temporary, SnapshotReference.from(commit).toJson(), StandardOpenOption.TRUNCATE_EXISTING);
            atomicMove(temporary, target);
            SnapshotFiles.forceDirectory(target.getParent());
            SnapshotFiles.forceDirectory(target.getParent().getParent());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void writeForced(Path path, String json, StandardOpenOption option) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_METADATA_BYTES) throw new IOException("World metadata exceeds size limit");
        try (FileChannel output = FileChannel.open(path, StandardOpenOption.WRITE, option, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                //noinspection ResultOfMethodCallIgnored
                output.write(buffer);
            }
            output.force(true);
        }
    }

    private static void atomicMove(Path source, Path target) throws IOException {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private void load() throws IOException {
        try (DirectoryStream<Path> directories = Files.newDirectoryStream(root)) {
            for (Path directory : directories) {
                String id = directory.getFileName().toString();
                if (isNotId(id)) continue;
                requireLocalPath(directory, true);
                Path file = directory.resolve("world.json");
                requireLocalPath(file, false);
                byte[] bytes;
                try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                    bytes = input.readNBytes(MAX_METADATA_BYTES + 1);
                }
                if (bytes.length > MAX_METADATA_BYTES) throw new IOException("World metadata exceeds size limit: " + id);
                try {
                    String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                    WorldMetadata metadata = WorldMetadata.parse(json);
                    if (!id.equals(metadata.worldId())) throw new IllegalArgumentException("World ID mismatch");
                    if (!names.add(metadata.name())) throw new IOException("Duplicate world name in metadata: " + id);
                    Entry entry = new Entry(metadata);
                    // 重启时临时预约获得一个续约窗口，不恢复在线状态或可加入标记。
                    if (metadata.state().phase().provisional()) entry.lastSeen = ticker.getAsLong();
                    worlds.put(id, entry);
                } catch (IllegalArgumentException | DateTimeException | NullPointerException failure) {
                    throw new IOException("Invalid world metadata: " + id);
                }
            }
        }
    }

    /** 拒绝符号链接、junction 或指向不同位置的路径。 */
    private static void requireLocalPath(Path path, boolean directory) throws IOException {
        boolean correctType = directory ? Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
            : Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
        if (!correctType || Files.isSymbolicLink(path) || !path.toRealPath().equals(path)) {
            throw new IOException("World store path must be a local " + (directory ? "directory" : "file") + ": " + path);
        }
    }

    public static void validateName(String name) {
        if (name == null || name.isBlank() || !name.equals(name.strip()) || name.codePointCount(0, name.length()) > 64
            || name.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE)) {
            throw new IllegalArgumentException("Invalid world name");
        }
    }

    public static void validateId(String id) {
        if (id == null || isNotId(id)) throw new IllegalArgumentException("Expected a canonical UUID");
    }

    private static boolean isNotId(String id) {
        return !id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("World store is closed");
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            fileLock.release();
        } finally {
            lockChannel.close();
        }
    }

    @FunctionalInterface
    interface DirectoryPublisher {

        void publish(Path source, Path target) throws IOException;

    }

}
