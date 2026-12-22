package top.kmar.mc.worldreplay.client;

/** 客户端 tick 驱动计时，IO 线程报告确认结果，服务器线程在停服时封闭本次确认。 */
final class HostingStart {
    enum Action { WAIT, CONFIRM, PUBLISH, DISCONNECT }

    private enum State { LOADING, PLAYING, REQUESTING, RETRY, CONFIRMED, CLOSED }

    private State state;
    private long enteredAt, requestedAt, retryAt;

    HostingStart(boolean provisional) {
        state = provisional ? State.LOADING : State.CONFIRMED;
    }

    synchronized Action tick(long now, boolean playable) {
        if (state == State.CONFIRMED) return Action.PUBLISH;
        if (state == State.LOADING && playable) {
            enteredAt = now;
            state = State.PLAYING;
        }
        if (state == State.PLAYING && now - enteredAt >= 2_000) {
            requestedAt = now;
            state = State.REQUESTING;
            return Action.CONFIRM;
        }
        if ((state == State.REQUESTING || state == State.RETRY) && now - requestedAt >= 5_000) state = State.CLOSED;
        if (state == State.RETRY && now >= retryAt) {
            state = State.REQUESTING;
            return Action.CONFIRM;
        }
        return state == State.CLOSED ? Action.DISCONNECT : Action.WAIT;
    }

    synchronized boolean isNotAwaiting(long now) {
        return state != State.REQUESTING || now - requestedAt >= 5_000;
    }

    synchronized void reply(long now, boolean confirmed, boolean retryable) {
        if (isNotAwaiting(now)) return;
        if (confirmed) state = State.CONFIRMED;
        else if (retryable) {
            retryAt = now + 250;
            state = State.RETRY;
        } else state = State.CLOSED;
    }

    synchronized boolean confirmed() {
        return state == State.CONFIRMED;
    }

    /** 停服与应答只能有一方先到。未确认退出保留 STARTED 恢复记录，不发送 stop 或上传。 */
    synchronized boolean stopAndShouldUpload() {
        if (!confirmed()) state = State.CLOSED;
        return confirmed();
    }
}