package com.lucky.scheduler;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lucky.constant.RedisKeys;
import com.lucky.entity.LotteryRound;
import com.lucky.entity.Winner;
import com.lucky.mapper.LotteryRoundMapper;
import com.lucky.mapper.WinnerMapper;
import com.lucky.mq.MessageProducer;
import com.lucky.service.SeckillService;
import com.lucky.websocket.LuckyWebSocketHandler;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scripting.support.ResourceScriptSource;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 抢奖在途补偿
 *
 * 解决的问题：Redis 名额已经扣了，但 winner 表里没有对应记录，业务没人做。
 *
 * 典型成因不是「重复投递」，而是「只投递了一次，但那一次没做完」：
 *   消费端拿到消息、写完幂等标记、还没落库，进程就被 kill / 重启 / OOM 了。
 *   broker 把未 ack 的消息重新投递，重投时如果幂等标记是「进队即占位」的写法，
 *   消息会被误判成重复而 ack 丢弃，业务永久丢失。
 *   （幂等标记的写法已在 MessageConsumer 里改成「完成才标记」，这里是第二道防线。）
 *
 * 数据来源是 seckill.lua 里原子写入的 pending ZSET：
 *   只要名额被扣，就一定有对应记录，所以不存在「扣了名额但不知道该补偿谁」。
 *
 * 裁决顺序（每一步都必须先排除，再动手）：
 *   1. DB 已有 winner 记录  → 业务其实履约了，只是收尾没做完，清理记录即可
 *   2. 名额已被释放（不在 roundWinners 里） → 消费端已经回滚过，再补发会造成「DB 有记录但名额已还」
 *   3. 补发次数用尽 → 回滚名额 + 通知当事人
 *   4. 其余情况 → 用新的 messageId 补发一条
 *
 * 补发和回滚是串行降级，不是并行：一个名额在任一时点只会被「保留」或「归还」其中一个动作处理，
 * 不会出现「还一次 + 又占一次」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillCompensationScheduler {

    private static final String LOCK_NAME = "seckill-compensate";

    /** 扣减后多久开始怀疑「业务没做」：给正常消费留足时间，200 条消息通常 1 秒内就消费完 */
    private static final long CHECK_DELAY_MS = 30_000L;

    /** 单批处理条数，避免一次扫太多把定时任务线程占住 */
    private static final int BATCH_SIZE = 200;

    private final StringRedisTemplate stringRedisTemplate;
    private final WinnerMapper winnerMapper;
    private final LotteryRoundMapper lotteryRoundMapper;
    private final MessageProducer messageProducer;
    private final SeckillService seckillService;
    private final LuckyWebSocketHandler webSocketHandler;
    private final MeterRegistry meterRegistry;
    private final RedissonClient redissonClient;

    /**
     * 补偿策略
     *   resend   —— 优先补发（默认）。用户已经看到「抢奖成功」，系统欠他一条记录，先想办法履约。
     *   rollback —— 直接回滚名额。适合宁可让用户重抢、也不接受延迟发放的场景。
     */
    @Value("${lucky.seckill.compensate.mode:resend}")
    private String mode;

    /** 补发次数上限，用尽后降级为回滚 */
    @Value("${lucky.seckill.compensate.max-resend:3}")
    private int maxResend;

    private DefaultRedisScript<Long> restoreScript;

    @PostConstruct
    public void init() {
        restoreScript = new DefaultRedisScript<>();
        restoreScript.setScriptSource(new ResourceScriptSource(
                new ClassPathResource("lua/seckill_restore.lua")));
        restoreScript.setResultType(Long.class);
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void compensate() {
        RLock lock;
        try {
            lock = redissonClient.getLock(RedisKeys.schedulerLock(LOCK_NAME));
            if (!lock.tryLock()) {
                // 其他实例正在补偿，本次跳过
                return;
            }
        } catch (Exception e) {
            log.warn("抢奖补偿任务获取分布式锁失败，本次跳过: {}", e.getMessage());
            return;
        }

        try {
            doCompensate();
        } catch (Exception e) {
            log.error("抢奖补偿任务执行异常", e);
        } finally {
            try {
                lock.unlock();
            } catch (Exception ignored) {
                // 锁已过期自动释放，unlock 失败无需处理
            }
        }
    }

    private void doCompensate() {
        long now = System.currentTimeMillis();
        Set<String> due;
        try {
            due = stringRedisTemplate.opsForZSet()
                    .rangeByScore(RedisKeys.joinPending(), 0, now, 0, BATCH_SIZE);
        } catch (Exception e) {
            log.warn("读取在途记录失败，本次跳过: {}", e.getMessage());
            return;
        }
        if (due == null || due.isEmpty()) {
            return;
        }

        int confirmed = 0;
        int resent = 0;
        int rolledBack = 0;
        int discarded = 0;

        for (String member : due) {
            try {
                Outcome outcome = handleOne(member, now);
                switch (outcome) {
                    case CONFIRMED -> confirmed++;
                    case RESENT -> resent++;
                    case ROLLED_BACK -> rolledBack++;
                    case DISCARDED -> discarded++;
                }
            } catch (Exception e) {
                // 单条失败不影响整批，下个周期还会扫到它
                log.error("补偿单条失败: member={}", member, e);
            }
        }

        if (confirmed + resent + rolledBack + discarded > 0) {
            log.info("抢奖补偿完成: 已履约={}, 补发={}, 回滚={}, 放弃={}", confirmed, resent, rolledBack, discarded);
        }
    }

    private Outcome handleOne(String member, long now) {
        long[] ids = parseMember(member);
        if (ids == null) {
            clear(member);
            log.warn("在途记录格式非法，已清理: member={}", member);
            return Outcome.DISCARDED;
        }
        Long roundId = ids[0];
        Long participantId = ids[1];

        // 1. 已经落库：说明业务履约了，只是收尾没做完（confirm 丢了 / 进程死在 ack 前）
        //    但要注意名额可能被误还过：publisher confirm 超时会被上层按「未送达」回滚，
        //    而消息其实已经到了 broker 并被消费。这一格不补，Redis 就会永远多一个抢不掉的名额。
        if (hasWinner(roundId, participantId)) {
            if (!isQuotaStillHeld(roundId, participantId)) {
                RoundContext ctx = resolveContext(roundId);
                if (ctx != null && restoreQuota(roundId, participantId, ctx.activityId()) > 0) {
                    count("quota_restored");
                    log.error("中奖记录已存在但名额被误还，已扣回: roundId={}, participantId={}",
                            roundId, participantId);
                }
            }
            clear(member);
            count("confirmed");
            log.info("在途记录对应的中奖记录已存在，仅清理标记: roundId={}, participantId={}", roundId, participantId);
            return Outcome.CONFIRMED;
        }

        // 2. 名额已经被释放：消费端走过回滚（库存不足 / 落库异常）。
        //    此时再补发，落库成功就变成「DB 有记录、Redis 名额已还」，是反方向的幻影。
        //    key 不存在（轮次缓存已清）也走这条，语义是「轮次已收尾，不再补发」。
        if (!isQuotaStillHeld(roundId, participantId)) {
            clear(member);
            count("discarded");
            log.warn("名额已释放或轮次已收尾，放弃补偿: roundId={}, participantId={}", roundId, participantId);
            return Outcome.DISCARDED;
        }

        RoundContext ctx = resolveContext(roundId);
        if (ctx == null) {
            clear(member);
            count("discarded");
            log.error("轮次信息缺失，无法补偿: roundId={}, participantId={}", roundId, participantId);
            return Outcome.DISCARDED;
        }

        // 3. 回滚模式，或补发次数用尽 → 归还名额并通知当事人
        long retried = increaseRetry(member);
        if ("rollback".equalsIgnoreCase(mode) || retried > maxResend) {
            doRollback(roundId, participantId, ctx.activityId(), retried);
            clear(member);
            return Outcome.ROLLED_BACK;
        }

        // 4. 补发：必须换新的 messageId，否则会被上一条的幂等标记挡住
        try {
            messageProducer.sendJoin(buildJoinMessage(roundId, participantId, ctx));
        } catch (Exception e) {
            // 发送失败不改 score，下个周期重试；次数已经计过，不会无限重试
            log.warn("补发抢奖消息失败: roundId={}, participantId={}, {}", roundId, participantId, e.getMessage());
            count("resend_failed");
            return Outcome.RESENT;
        }

        // 发送成功，把检查时间推后一个窗口，给消费者留出落库时间
        stringRedisTemplate.opsForZSet()
                .add(RedisKeys.joinPending(), member, now + CHECK_DELAY_MS);
        count("resent");
        log.warn("抢奖在途记录已补发: roundId={}, participantId={}, 第 {} 次", roundId, participantId, retried);
        return Outcome.RESENT;
    }

    /**
     * 归还名额 + 通知当事人 + 检查是否留下了没人能抢的「搁浅名额」
     */
    private void doRollback(Long roundId, Long participantId, Long activityId, long retried) {
        seckillService.rollback(roundId, participantId, activityId);
        count("rolled_back");
        notifyFailure(roundId, participantId, retried);
        log.error("抢奖补偿放弃履约，已归还名额: roundId={}, participantId={}, 此前已补发 {} 次",
                roundId, participantId, Math.max(0, retried - 1));

        // 名额还回去的时候，本轮可能已经因为「抢完」收尾了：
        // join 里 remaining<=0 会立刻结束轮次，而这次回滚发生在收尾之后。
        // 名额虽然回到了 Redis，但轮次 status 已经是 2，没人能再抢它。
        // 这里只告警不自动重开 —— 现场重开轮次会让大屏闪一下，交给人判断更稳妥。
        try {
            LotteryRound round = lotteryRoundMapper.selectById(roundId);
            Integer remaining = seckillService.getRemaining(roundId);
            if (round != null && round.getStatus() != null && round.getStatus() == 2
                    && remaining != null && remaining > 0) {
                count("stranded_quota");
                log.error("轮次已结束但仍有剩余名额，该名额当前无人可抢，需人工确认是否补发: roundId={}, remaining={}",
                        roundId, remaining);
            }
        } catch (Exception e) {
            log.warn("检查轮次收尾状态失败: roundId={}, {}", roundId, e.getMessage());
        }
    }

    private Map<String, Object> buildJoinMessage(Long roundId, Long participantId, RoundContext ctx) {
        Map<String, Object> message = new HashMap<>();
        message.put("messageId", UUID.randomUUID().toString().replace("-", ""));
        message.put("activityId", ctx.activityId());
        message.put("roundId", roundId);
        message.put("participantId", participantId);
        message.put("prizeId", ctx.prizeId());
        message.put("joinTime", System.currentTimeMillis());
        message.put("compensated", true);
        return message;
    }

    /**
     * 通知当事人这次抢奖没能履约
     * 只推给他一个人，不推全场 —— 这是个体失败，不是轮次事件。
     */
    private void notifyFailure(Long roundId, Long participantId, long retried) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("roundId", roundId);
            payload.put("reason", "本轮名额确认失败，已为你释放，可以重新抢");
            payload.put("attempts", retried);
            webSocketHandler.sendToUser(participantId, "lottery_join_failed", payload);
        } catch (Exception e) {
            log.warn("推送补偿失败通知失败: participantId={}, {}", participantId, e.getMessage());
        }
    }

    // ==================== 辅助 ====================

    private boolean hasWinner(Long roundId, Long participantId) {
        Long count = winnerMapper.selectCount(new LambdaQueryWrapper<Winner>()
                .eq(Winner::getRoundId, roundId)
                .eq(Winner::getParticipantId, participantId));
        return count != null && count > 0;
    }

    /**
     * 名额是否仍被这个人占着
     * roundWinners 由 Lua 在扣减时 SADD，只有回滚脚本会 SREM，所以「在集合里」等价于「名额还没还」。
     */
    private boolean isQuotaStillHeld(Long roundId, Long participantId) {
        try {
            return Boolean.TRUE.equals(stringRedisTemplate.opsForSet()
                    .isMember(RedisKeys.roundWinners(roundId), participantId.toString()));
        } catch (Exception e) {
            // Redis 抖一下就补发是危险的，宁可这次不处理，等下个周期
            throw new IllegalStateException("查询名额占用状态失败", e);
        }
    }

    /**
     * 扣回被误还的名额
     *
     * 「剩余名额 > 0」和「扣减」必须在同一个脚本里判断，否则并发下可能扣成负数。
     *
     * @return 1 已扣回；0 无需处理（剩余已是 0，幻影名额已被别人抢走并消耗）
     */
    private long restoreQuota(Long roundId, Long participantId, Long activityId) {
        Long result = stringRedisTemplate.execute(
                restoreScript,
                List.of(RedisKeys.roundStock(roundId),
                        RedisKeys.roundWinners(roundId),
                        RedisKeys.activityWinners(activityId)),
                participantId.toString());
        return result == null ? 0 : result;
    }

    private RoundContext resolveContext(Long roundId) {
        try {
            Map<Object, Object> meta = stringRedisTemplate.opsForHash()
                    .entries(RedisKeys.roundMeta(roundId));
            if (!meta.isEmpty()) {
                Long activityId = asLong(meta.get("activityId"));
                Long prizeId = asLong(meta.get("prizeId"));
                if (activityId != null && prizeId != null) {
                    return new RoundContext(activityId, prizeId);
                }
            }
        } catch (Exception e) {
            log.warn("读取轮次元信息失败，回落到数据库: roundId={}, {}", roundId, e.getMessage());
        }

        LotteryRound round = lotteryRoundMapper.selectById(roundId);
        return round == null ? null : new RoundContext(round.getActivityId(), round.getPrizeId());
    }

    private long increaseRetry(String member) {
        Long value = stringRedisTemplate.opsForHash()
                .increment(RedisKeys.joinPendingRetry(), member, 1);
        stringRedisTemplate.expire(RedisKeys.joinPendingRetry(), 2, TimeUnit.HOURS);
        return value == null ? 1 : value;
    }

    private void clear(String member) {
        stringRedisTemplate.opsForZSet().remove(RedisKeys.joinPending(), member);
        stringRedisTemplate.opsForHash().delete(RedisKeys.joinPendingRetry(), member);
    }

    private long[] parseMember(String member) {
        if (member == null) {
            return null;
        }
        int sep = member.indexOf(':');
        if (sep <= 0 || sep == member.length() - 1) {
            return null;
        }
        try {
            return new long[]{
                    Long.parseLong(member.substring(0, sep)),
                    Long.parseLong(member.substring(sep + 1))
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void count(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter("lucky.seckill.compensate", "outcome", outcome).increment();
        }
    }

    private Long asLong(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 补偿时需要的轮次上下文，优先取 Redis 缓存，缺失时回落数据库 */
    private record RoundContext(Long activityId, Long prizeId) {
    }

    private enum Outcome {
        /** DB 已有记录，业务其实履约了 */
        CONFIRMED,
        /** 已发起补发 */
        RESENT,
        /** 补发次数用尽，名额已归还 */
        ROLLED_BACK,
        /** 无需处理（名额已释放 / 轮次信息缺失 / 记录非法） */
        DISCARDED
    }
}
