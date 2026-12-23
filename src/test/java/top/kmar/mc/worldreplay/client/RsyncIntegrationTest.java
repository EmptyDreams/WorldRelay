package top.kmar.mc.worldreplay.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import top.kmar.mc.worldreplay.sync.RsyncMode;
import top.kmar.worldrelay.snapshot.SnapshotPayload;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 显式提供隔离测试服务及 SSH 端口后，运行真实的 Windows ↔ Linux rsync/rrsync A→B→A 交接。 */
@EnabledIfEnvironmentVariable(named = "WORLDRELAY_SYNC_TEST_API_PORT", matches = "[0-9]+")
@Timeout(180)
class RsyncIntegrationTest {

    @TempDir
    Path fixture;

    private Path game;

    /** 通过真实 SSH/rsync 验证 A→B→A 增量交接、路径恢复、删除同步及同一文件复用。 */
    @Test
    void handsOverCompleteWorldWithRealSshIncrementalTransfersAndCachedDownload() throws Exception {
        game = Files.createDirectories(fixture.resolve("长路径 O'Brien " + "nested/".repeat(37)));
        String suffix = UUID.randomUUID().toString();
        String alice = "SyncAlice-" + suffix, bob = "SyncBob-" + suffix;
        int registrationPort = Integer.parseInt(System.getenv("WORLDRELAY_SYNC_TEST_REGISTRATION_PORT"));
        var aliceRegistration = manage(registrationPort, "register", "username", alice);
        var bobRegistration = manage(registrationPort, "register", "username", bob);
        String world = manage(registrationPort, "worlds", "name", "RsyncIntegration-" + suffix).get("worldId").getAsString();
        var settingsA = settings(aliceRegistration.get("token").getAsString());
        var settingsB = settings(bobRegistration.get("token").getAsString());
        UUID profileA = UUID.randomUUID(), profileB = UUID.randomUUID();
        var storeA = new LocalWorldSessionStore(game, settingsA.serverUri().toString(), alice, profileA, world);
        var storeB = new LocalWorldSessionStore(game, settingsB.serverUri().toString(), bob, profileB, world);
        var a = acquire(settingsA, alice, world);
        Path original = Files.createDirectory(storeA.saves(a.epoch()).resolve("world"));
        Files.writeString(original.resolve("level.dat"), "synthetic-level-not-a-playable-world");
        Files.writeString(original.resolve("worldrelay.shared"), "");
        Files.createDirectories(original.resolve("region"));
        byte[] chunks = new byte[4 * 1024 * 1024];
        new SecureRandom().nextBytes(chunks);
        Files.write(original.resolve("region/r.0.0.mca"), chunks);
        Files.createDirectories(original.resolve("模组数据/空目录"));
        Files.writeString(original.resolve("模组数据/列车.dat"), "train-one");
        Files.writeString(original.resolve("delete-on-next-handover.dat"), "obsolete");
        String overflow = "data/" + "存".repeat(86) + ".nbt";
        Files.createDirectories(original.resolve("data"));
        Path identity = Files.createLink(fixture.resolve("identity"), Files.writeString(original.resolve(overflow), "oversized"));
        Files.writeString(original.resolve("session.lock"), "old");
        confirm(settingsA, alice, a);
        var uploadA = SharedWorldSync.prepareUpload(a.with(LocalWorldSession.Stage.STOPPED, "world"), storeA);
        storeA.write(uploadA);
        // 用拒绝 rsync 参数的本地程序模拟子进程失败。归还同一个世界，且只恢复已映射的文件。
        String failing = Path.of(System.getProperty("java.home"), "bin/java.exe").toString();
        var broken = new ClientConnectionSettings(settingsA.serverAddress(), settingsA.serverPort(), settingsA.token(),
            RsyncMode.CUSTOM, failing, failing, settingsA.temporaryDirectory());
        var progress = new WorldTransferProgress();
        var failure = assertThrows(IOException.class, () -> SharedWorldSync.upload(game, broken, alice, uploadA, storeA, progress));
        assertEquals(WorldTransferProgress.Phase.TRANSFERRING, progress.state().phase(), failure::toString);
        assertEquals(uploadA, storeA.read());
        assertNull(storeA.cache());
        assertTrue(Files.isSameFile(identity, original.resolve(overflow)));
        assertFalse(Files.exists(storeA.transfer(a.epoch(), "upload").resolve("mapped")));
        SharedWorldSync.upload(game, settingsA, alice, uploadA, storeA);

        var cache = storeA.cache();
        assertNotNull(cache);
        assertTrue(Files.isSameFile(identity, cache.payload().resolve("world").resolve(overflow)));
        assertFalse(Files.exists(cache.payload().resolve("mapped")));

        var b = acquire(settingsB, bob, world);
        assertEquals(1L, b.baseVersion());
        b = b.with(LocalWorldSession.Stage.DOWNLOADING, "world");
        storeB.write(b);
        Path bWorld = SharedWorldSync.download(game, settingsB, bob, b, storeB);
        assertArrayEquals(chunks, Files.readAllBytes(bWorld.resolve("region/r.0.0.mca")));
        assertEquals("oversized", Files.readString(bWorld.resolve(overflow)));
        assertFalse(Files.exists(bWorld.resolve("session.lock")));
        assertEquals("train-one", Files.readString(bWorld.resolve("模组数据/列车.dat")));
        assertTrue(Files.isDirectory(bWorld.resolve("模组数据/空目录")));
        // 收到完整存档后重试可直接校验工作目录，绝不能向已经打开过的世界下载。
        assertFalse(SnapshotPayload.hasFiles(storeB.transfer(b.epoch(), "download")));
        assertEquals(bWorld, SharedWorldSync.download(game, settingsB, bob, b, storeB));
        for (int index = 1024 * 1024; index < 1024 * 1024 + 4096; index++) {
            chunks[index] ^= 0x5a;
        }
        Files.write(bWorld.resolve("region/r.0.0.mca"), chunks);
        Files.writeString(bWorld.resolve("模组数据/列车.dat"), "train-two");
        Files.delete(bWorld.resolve("delete-on-next-handover.dat"));
        confirm(settingsB, bob, b);
        var uploadB = SharedWorldSync.prepareUpload(b.with(LocalWorldSession.Stage.STOPPED, "world"), storeB);
        storeB.write(uploadB);
        SharedWorldSync.upload(game, settingsB, bob, uploadB, storeB);
        // 成功响应丢失后的旧提交重试仍能确认，并且不会重新取得任何所有权。
        SharedWorldSync.upload(game, settingsA, alice, uploadA, storeA);

        var nextA = acquire(settingsA, alice, world).with(LocalWorldSession.Stage.DOWNLOADING, "world");
        assertEquals(2L, nextA.baseVersion());
        storeA.write(nextA);
        Path latest = SharedWorldSync.download(game, settingsA, alice, nextA, storeA);
        assertArrayEquals(chunks, Files.readAllBytes(latest.resolve("region/r.0.0.mca")));
        assertEquals("train-two", Files.readString(latest.resolve("模组数据/列车.dat")));
        assertFalse(Files.exists(latest.resolve("delete-on-next-handover.dat")));
        assertFalse(Files.exists(original));
        assertTrue(Files.isSameFile(identity, latest.resolve(overflow)));
        assertFalse(SnapshotPayload.hasFiles(storeA.transfer(nextA.epoch(), "download")));
        // 最后从未启动游戏，仅在这个隔离服务中提交已下载的完整快照以完成清理。
        confirm(settingsA, alice, nextA);
        var finalUpload = SharedWorldSync.prepareUpload(nextA.with(LocalWorldSession.Stage.STOPPED, "world"), storeA);
        storeA.write(finalUpload);
        SharedWorldSync.upload(game, settingsA, alice, finalUpload, storeA);
    }

    private void confirm(ClientConnectionSettings settings, String user, LocalWorldSession session) throws Exception {
        assertEquals("TRIAL", WorldOwnershipClient.command(settings, user, session, "ready", "SAVE_SYNCED").phase());
        assertEquals("STARTING", WorldOwnershipClient.command(settings, user, session, "ready", "START_CONFIRMED").phase());
    }

    private ClientConnectionSettings settings(String token) {
        return new ClientConnectionSettings("http://127.0.0.1", Integer.parseInt(System.getenv("WORLDRELAY_SYNC_TEST_API_PORT")), token,
            RsyncMode.BUNDLED, "", "", fixture.resolve("temp").toString());
    }

    private LocalWorldSession acquire(ClientConnectionSettings settings, String user, String world) throws Exception {
        var request = new LocalWorldSession(world, LocalWorldSessionStore.device(game), UUID.randomUUID().toString(),
            null, 0, LocalWorldSession.Stage.ACQUIRING, null);
        return request.owned(WorldOwnershipClient.acquire(settings, user, request));
    }

    private static JsonObject manage(int port, String route, String key, String value) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty(key, value);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/" + route))
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(201, response.statusCode());
            return JsonParser.parseString(response.body()).getAsJsonObject();
        }
    }

}
