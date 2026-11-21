package com.lucky.constant;

/**
 * Redis Key 统一管理
 *
 * 集中定义避免前缀散落在各个 Service 里，也方便按活动/轮次做批量清理。
 */
public final class RedisKeys {

    private RedisKeys() {
    }

    /** 本轮剩余名额（String，值是整数） */
    public static String roundStock(Long roundId) {
        return "lucky:round:stock:" + roundId;
    }

    /** 本轮已抢到的人（Set，预扣阶段的抢到者，最终以 DB winner 表为准） */
    public static String roundWinners(Long roundId) {
        return "lucky:round:winners:" + roundId;
    }

    /** 本活动已中奖的人（Set，跨轮次去重） */
    public static String activityWinners(Long activityId) {
        return "lucky:activity:winners:" + activityId;
    }

    /** 轮次元信息（Hash：activityId / prizeId / status / quota / roundName） */
    public static String roundMeta(Long roundId) {
        return "lucky:round:meta:" + roundId;
    }

    /** 轮次结束操作的互斥标记 */
    public static String roundFinishLock(Long roundId) {
        return "lucky:round:finish:lock:" + roundId;
    }

    /** 参与者抽奖资格缓存（String，1 可参与 / 0 不可参与） */
    public static String participantQualification(Long participantId) {
        return "lucky:participant:qual:" + participantId;
    }

    /** 参与者禁言/移出状态缓存（String，normal / muted / banned） */
    public static String participantStatus(Long participantId) {
        return "lucky:participant:status:" + participantId;
    }

    /**
     * 参与者对象缓存（Jackson 序列化的 Participant）
     *
     * 弹幕链路每条消息都要拿发送者姓名，原先每次都 selectById。
     * 姓名是几乎不变的静态数据，缓存住可以把这条高频路径的 DB 查询降到 0。
     * 禁言/踢人时必须删除该 key，否则状态变更要等缓存过期才生效。
     */
    public static String participantObject(Long participantId) {
        return "lucky:participant:obj:" + participantId;
    }

    /** MQ 消费幂等标记（弹幕用：进队即占位，丢一条无所谓） */
    public static String mqDedup(String messageId) {
        return "lucky:mq:dedup:" + messageId;
    }

    /**
     * MQ 消费「已完成」标记（抢奖用：业务真正做完才写）
     *
     * 为什么抢奖不能沿用进队即占位的写法：
     *   占位标记写在业务之前，一旦进程在「已占位、未落库」之间崩溃，
     *   broker 重投时标记命中、消息被 ack 丢弃，业务就永久丢失了。
     *   拆成「完成才写」之后，重投一定会重做，由 winner 表的唯一索引保证不重复中奖。
     */
    public static String mqDedupDone(String messageId) {
        return "lucky:mq:dedup:done:" + messageId;
    }

    /**
     * 抢奖在途待确认集合（ZSET）
     *
     * member = roundId:participantId，score = 下一次检查时间戳（毫秒）。
     *
     * 写入放在 seckill.lua 里，和 DECR 原子完成 —— 只要名额被扣了，
     * 就一定有对应的待确认记录，不会出现「扣了名额但没人知道该补偿谁」。
     * 消费端落库成功后 ZREM；超过阈值仍查不到 winner 记录的由补偿任务裁决。
     */
    public static String joinPending() {
        return "lucky:join:pending";
    }

    /** 待确认记录的补发次数（Hash，field = roundId:participantId） */
    public static String joinPendingRetry() {
        return "lucky:join:pending:retry";
    }

    /**
     * 抢奖点击频率限制（String 计数器，1 秒窗口，自动过期）
     *
     * 放在 Lua 脚本里做，零额外网络往返：
     * 抢奖按钮被脚本连点时，靠它把请求挡在扣减之前，避免白白消耗 Redis 和 MQ。
     */
    public static String joinRate(Long participantId) {
        return "lucky:join:rate:" + participantId;
    }

    /**
     * 管理端登录失败计数（String 计数器，15 分钟窗口）
     *
     * 同一用户名连续失败 5 次锁定 15 分钟，防暴力破解。
     * 成功登录后必须删除该 key。
     */
    public static String loginFailCount(String username) {
        return "lucky:login:fail:" + username;
    }

    /**
     * 定时任务分布式锁（跨实例互斥）
     *
     * 多实例部署时 @Scheduled 会在每个实例都跑一遍，
     * 跨实例任务（活动状态推进、库存对账）必须用这把锁保证只跑一份。
     */
    public static String schedulerLock(String taskName) {
        return "lucky:scheduler:lock:" + taskName;
    }
}
