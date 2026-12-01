package cn.fivecats.worldstage;

/** All times are Unix epoch milliseconds. Zero means a deadline or pause is absent. */
public record CoreState(long season, int stage, String phase, long started,
                        long due, long pausedAt, long revision) {
    public CoreState {
        if (season < 1 || stage < 1 || started < 0 || due < 0 || pausedAt < 0 || revision < 0) {
            throw new IllegalArgumentException("阶段状态包含无效的序号或时间");
        }
        if (!"ACTIVE".equals(phase) && !"NOTICE".equals(phase) && !"RITUAL".equals(phase)) {
            throw new IllegalArgumentException("未知的阶段状态 " + phase);
        }
    }
}
