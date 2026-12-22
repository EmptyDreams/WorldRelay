package top.kmar.mc.worldreplay.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** 有界、无重定向的协调请求；仅在后台调用，不记录凭据或服务端正文。 */
final class WorldOwnershipClient {

    static final class RequestException extends IOException {

        private final int status;
        private final String code;

        RequestException(int status, String code) {
            super("Coordination request failed: HTTP " + status + " (" + code + ")");
            this.status = status;
            this.code = code;
        }

        int status() {
            return status;
        }

        String code() {
            return code;
        }

    }

    private static final Set<String> PHASES = Set.of("RESERVED", "TRIAL", "PREPARING", "STARTING", "RUNNING", "STOPPING", "COMMITTING");

    record View(String worldId, long epoch, String sessionId, String phase, boolean hasSave,
                Long baseVersion, Long committedVersion, int heartbeatIntervalSeconds, boolean allowOfflinePlayers) {

        boolean provisional() {
            return phase.equals("RESERVED") || phase.equals("TRIAL");
        }

        LocalWorldSession reopenedSession(LocalWorldSession previous) throws IOException {
            if (!provisional()) {
                checkSession(previous);
                return previous;
            }
            if (!phase.equals("RESERVED") || !worldId.equals(previous.worldId()) || epoch - 2 != previous.epoch()
                || sessionId.equals(previous.sessionId()) || !Objects.equals(baseVersion, previous.baseVersion())) {
                throw new IOException("Invalid replacement reservation");
            }
            // 与服务端约定用旧会话号重试新预约。清除旧工作目录及本地复用来源，从权威版本重新准备。
            return new LocalWorldSession(worldId, previous.deviceId(), previous.sessionId(), sessionId, epoch,
                LocalWorldSession.Stage.PREPARING, null, baseVersion, null, null);
        }

        void checkSession(LocalWorldSession session) throws IOException {
            checkSession(session, false);
        }

        void checkIdentity(LocalWorldSession session) throws IOException {
            if (!worldId.equals(session.worldId()) || (session.sessionId() != null
                && (!sessionId.equals(session.sessionId()) || epoch != session.epoch()))) {
                throw new IOException("Ownership response does not match session");
            }
        }

        void checkSession(LocalWorldSession session, boolean allowPendingCheckpoint) throws IOException {
            checkIdentity(session);
            if (session.sessionId() != null && !Objects.equals(session.baseVersion(), baseVersion)
                && !(allowPendingCheckpoint && session.checkpoint() != null && Objects.equals(session.nextVersion(), baseVersion))) {
                throw new IOException("Ownership base version changed within session");
            }
        }

    }

    static View acquire(ClientConnectionSettings settings, String user, LocalWorldSession session) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("worldId", session.worldId());
        body.addProperty("deviceId", session.deviceId());
        body.addProperty("requestId", session.requestId());
        var source = session.localSource();
        if (source != null) {
            body.addProperty("sourceEpoch", source.epoch());
            addBase(body, source.baseVersion());
        }
        // 旧服务不支持临时预约时明确失败，不能静默退回不可超时的正式获取。
        View view = parse(post(settings, user, source == null ? "reserve" : "acquire", body, false));
        view.checkSession(session);
        return view;
    }

    static View reopen(ClientConnectionSettings settings, String user, LocalWorldSession session) throws IOException {
        JsonObject body = identity(session);
        addBase(body, session.baseVersion());
        return parse(post(settings, user, "reopen", body, false));
    }

    static View command(
        ClientConnectionSettings settings, String user, LocalWorldSession session,
        String action, String stage
    ) throws IOException {
        JsonObject body = identity(session);
        if (stage != null) body.addProperty("stage", stage);
        boolean confirming = "START_CONFIRMED".equals(stage);
        if (confirming || "SAVE_SYNCED".equals(stage) || "RESUME".equals(stage) || "UPLOAD_COMPLETE".equals(stage))
            addBase(body, session.baseVersion());
        String response = post(settings, user, action, body, false, confirming ? 1500 : 10000);
        View view = parse(response);
        view.checkSession(session, action.equals("heartbeat") || action.equals("stop") && "BEGIN".equals(stage));
        return view;
    }

    record Heartbeat(boolean republish, int autoCheckpointIntervalMinutes) {
    }

    static Heartbeat heartbeat(ClientConnectionSettings settings, String user, LocalWorldSession session, Integer players) throws IOException {
        JsonObject body = identity(session);
        if (players != null) body.addProperty("playerCount", players);
        String response = post(settings, user, "heartbeat", body, false);
        View view = parse(response);
        view.checkSession(session, true);
        if (!view.phase().equals("RUNNING")) return new Heartbeat(false, 0);
        try {
            var reply = JsonParser.parseString(response).getAsJsonObject();
            String status = ClientJson.requiredString(reply, "status");
            int minutes = 0;
            if (status.equals("RUNNING") && reply.has("autoCheckpointIntervalMinutes")) {
                var interval = reply.getAsJsonPrimitive("autoCheckpointIntervalMinutes");
                if (!interval.isNumber()) throw new IllegalArgumentException();
                minutes = interval.getAsBigDecimal().intValueExact();
                if (minutes < 0) throw new IllegalArgumentException();
            }
            return new Heartbeat(status.equals("RECOVERY_REQUIRED"), minutes);
        } catch (RuntimeException failure) {
            throw new IOException("Invalid heartbeat status");
        }
    }

    /** 取消成功返回 204，没有所有权视图；与必须返回视图的协调操作分开。 */
    static void cancelCreation(ClientConnectionSettings settings, String user, LocalWorldSession session) throws IOException {
        post(settings, user, "cancel-creation", identity(session), true);
    }

    static JsonObject identity(LocalWorldSession session) {
        JsonObject body = new JsonObject();
        body.addProperty("worldId", session.worldId());
        body.addProperty("deviceId", session.deviceId());
        body.addProperty("sessionId", Objects.requireNonNull(session.sessionId()));
        body.addProperty("epoch", session.epoch());
        return body;
    }

    static void addBase(JsonObject body, Long base) {
        if (base == null) body.add("baseVersion", com.google.gson.JsonNull.INSTANCE);
        else body.addProperty("baseVersion", base);
    }

    static String post(
        ClientConnectionSettings settings, String user, String action,
        JsonObject body, boolean noContent
    ) throws IOException {
        return post(settings, user, action, body, noContent, 10000);
    }

    private static String post(ClientConnectionSettings settings, String user, String action,
                               JsonObject body, boolean noContent, int timeoutMillis) throws IOException {
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build()) {
            String credentials = Base64.getEncoder().encodeToString((user + ":" + settings.token()).getBytes(StandardCharsets.UTF_8));
            var request = HttpRequest.newBuilder(settings.serverUri().resolve("/api/v1/worlds/" + action))
                .timeout(Duration.ofMillis(timeoutMillis)).header("Authorization", "Basic " + credentials)
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).build();
            var pending = client.sendAsync(request, info -> new BoundedBody());
            try {
                // 覆盖完整响应体；ofInputStream 的 send 返回后，普通 read 没有请求超时保护。
                var response = pending.get(timeoutMillis, TimeUnit.MILLISECONDS);
                byte[] bytes = response.body();
                int status = response.statusCode();
                if (noContent ? status != 204 : status != 200 && status != 201 && status != 202) {
                    String code = "REQUEST_FAILED";
                    try {
                        String candidate = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject().get("code").getAsString();
                        if (candidate.matches("[A-Z_]{1,64}")) code = candidate;
                    } catch (RuntimeException ignored) { /* 错误正文不进入日志。 */ }
                    throw new RequestException(status, code);
                }
                if (noContent && bytes.length != 0) throw new IOException("Unexpected cancellation response");
                return new String(bytes, StandardCharsets.UTF_8);
            } finally {
                pending.cancel(true);
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("Ownership request interrupted");
        } catch (ExecutionException | TimeoutException failure) {
            throw new IOException("Ownership request failed or timed out");
        } catch (RuntimeException failure) {
            throw new IOException("Invalid ownership request or settings");
        }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {

        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int size;
        private boolean done;

        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            delegate.onSubscribe(value);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (done) return;
            for (var item : items) {
                if (item.remaining() > 65536 - size) {
                    done = true;
                    subscription.cancel();
                    delegate.onError(new IOException("Ownership response exceeds limit"));
                    return;
                }
                size += item.remaining();
            }
            delegate.onNext(items);
        }

        @Override
        public void onError(Throwable failure) {
            if (!done) {
                done = true;
                delegate.onError(failure);
            }
        }

        @Override
        public void onComplete() {
            if (!done) {
                done = true;
                delegate.onComplete();
            }
        }

    }

    static View parse(String json) throws IOException {
        try {
            JsonObject body = JsonParser.parseString(json).getAsJsonObject();
            String world = uuid(body, "worldId"), session = uuid(body, "sessionId");
            long epoch = positiveLong(body, "epoch");
            String phase = ClientJson.requiredString(body, "phase");
            if (!PHASES.contains(phase) || !body.getAsJsonPrimitive("hasSave").isBoolean()) throw new IllegalArgumentException();
            boolean hasSave = body.get("hasSave").getAsBoolean();
            Long base = version(body, "baseVersion"), committed = version(body, "committedVersion");
            boolean hasCommittedSave = committed != null;
            if (hasSave != hasCommittedSave || !Objects.equals(base, committed)) throw new IllegalArgumentException();
            int interval = Math.toIntExact(positiveLong(body, "heartbeatIntervalSeconds"));
            long timeout = positiveLong(body, "heartbeatTimeoutSeconds");
            if (timeout <= interval) throw new IllegalArgumentException();
            return new View(world, epoch, session, phase, hasSave, base, committed, interval, ClientJson.optionalBoolean(body, "allowOfflinePlayers"));
        } catch (RuntimeException failure) {
            throw new IOException("Invalid ownership response");
        }
    }

    private static Long version(JsonObject body, String key) {
        return body.get(key).isJsonNull() ? null : positiveLong(body, key);
    }

    private static long positiveLong(JsonObject body, String key) {
        var value = body.getAsJsonPrimitive(key);
        if (!value.isNumber()) throw new IllegalArgumentException();
        long result = value.getAsBigDecimal().longValueExact();
        if (result < 1) throw new IllegalArgumentException();
        return result;
    }

    private static String uuid(JsonObject body, String key) {
        String value = ClientJson.requiredString(body, key);
        if (!UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException();
        return value;
    }

}
