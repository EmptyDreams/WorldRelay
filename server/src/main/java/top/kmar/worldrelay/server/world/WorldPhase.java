package top.kmar.worldrelay.server.world;

/** 持久化阶段；离线是展示状态，不是所有权阶段。 */
public enum WorldPhase {
    FREE, RESERVED, TRIAL, PREPARING, STARTING, RUNNING, STOPPING, COMMITTING;

    /** 仅新协议明确预约的任期允许超时撤销。旧版及恢复中的 STARTING 始终是正式所有权。 */
    public boolean provisional() {
        return this == RESERVED || this == TRIAL;
    }
}
