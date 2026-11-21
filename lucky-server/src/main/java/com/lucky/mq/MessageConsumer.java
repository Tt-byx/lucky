package com.lucky.mq;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.lucky.config.RabbitConfig;
import org.springframework.transaction.support.TransactionTemplate;
import com.lucky.constant.RedisKeys;
import com.lucky.entity.Danmaku;
import com.lucky.entity.Participant;
import com.lucky.entity.Winner;
import com.lucky.mapper.ParticipantMapper;
import com.lucky.mapper.PrizeMapper;
import com.lucky.mapper.WinnerMapper;
import com.lucky.service.SeckillService;
import com.lucky.websocket.LuckyWebSocketHandler;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 消息消费者（场次定向广播 + 幂等消费 + 有限重试 + 死信兜底）
 *
 * 相比初版修正了四处：
 * 1. 重试计数改用业务 messageId，不再用 deliveryTag —— deliveryTag 是 channel 级自增序号，
 *    会复用、重启归零，用它当 Redis key 会让重试计数互相污染。
 * 2. 抢奖的幂等改成「业务做完才标记完成」。原来是进队就 SETNX 24 小时，
 *    留下一个致命窗口：标记写完、业务没做、进程崩溃 → 消息重投 → 标记命中 → ack 丢弃 → 业务永久丢失。
 * 3. 抢奖落库失败时回滚 Redis 预扣并回补 DB 库存，保证 Redis / DB 两侧库存一致。
 * 4. 唯一索引冲突按「同轮次」和「跨轮次」分开处理，不再一律回滚（一律回滚会把已中奖者的名额还回去）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MessageConsumer {

    private final LuckyWebSocketHandler webSocketHandler;
    private final DanmakuBatchPersister danmakuBatchPersister;
    private final PrizeMapper prizeMapper;
    private final WinnerMapper winnerMapper;
    private final ParticipantMapper participantMapper;
    private final SeckillService seckillService;
    private final TransactionTemplate transactionTemplate;
    private final StringRedisTemplate stringRedisTemplate;

    /** MQ 消费重试计数 Redis key 前缀 */
    private static final String MQ_RETRY_KEY_PREFIX = "lucky:mq:retry:";

    /** 最大重试次数 */
    private static final int MAX_RETRY_COUNT = 3;

    private static final String FIELD_ACTIVITY_ID = "activityId";
    private static final String FIELD_PARTICIPANT_ID = "participantId";
    private static final String FIELD_CONTENT = "content";
    private static final String FIELD_STATUS = "status";

    // ==================== 抢奖消费（核心） ====================

    /**
     * 消费抢奖消息：异步落库 + 广播中奖结果
     *
     * 顺序是刻意设计的：
     *   先扣 DB 库存（条件更新，库存为 0 时不会扣成功）
     *   → 再插中奖记录（唯一索引兜底）
     *   → 最后广播
     * 任何一步失败都要把 Redis 预扣和 DB 库存回滚掉，让用户可以重新抢。
     *
     * 每个「有结论」的分支都必须做三件事：清理在途记录、写完成标记、ack。
     * 漏掉完成标记，消息会被重复消费；漏掉在途记录清理，补偿任务会白跑一趟。
     */
    @RabbitListener(queues = RabbitConfig.LOTTERY_JOIN_QUEUE)
    public void handleJoin(Map<String, Object> data,
                           Channel channel,
                           @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        String messageId = asString(data.get("messageId"));

        // 幂等只看「已完成」标记：只有真正落库成功的消息才会留下它。
        // 进程在「已消费、未落库」之间崩溃时标记不存在，broker 重投会重做，
        // 由 winner 表的唯一索引保证不会重复中奖。
        if (isProcessed(messageId)) {
            channel.basicAck(deliveryTag, false);
            log.debug("抢奖消息已处理过，跳过: messageId={}", messageId);
            return;
        }

        Long activityId = asLong(data.get(FIELD_ACTIVITY_ID));
        Long roundId = asLong(data.get("roundId"));
        Long participantId = asLong(data.get(FIELD_PARTICIPANT_ID));
        Long prizeId = asLong(data.get("prizeId"));

        Winner winner = new Winner();
        winner.setActivityId(activityId);
        winner.setRoundId(roundId);
        winner.setParticipantId(participantId);
        winner.setPrizeId(prizeId);
        winner.setStatus(0);
        winner.setClaimCode(generateClaimCode());
        winner.setCreatedAt(LocalDateTime.now());

        // 1+2. 库存扣减 + 写中奖记录：必须在同一事务里
        // 原来是两步独立操作，进程在中间崩溃会导致「库存扣了但中奖记录没写」
        Integer affected;
        try {
            affected = transactionTemplate.execute(status -> {
                int a = prizeMapper.decreaseStock(prizeId);
                if (a == 0) {
                    return 0;
                }
                winnerMapper.insert(winner);
                return 1;
            });
        } catch (DuplicateKeyException e) {
            // 唯一索引冲突要分两种情况，绝不能一律回滚：
            //   uk_round_participant 冲突 → 本人本轮的记录已经在库里，名额本来就该扣着。
            //     此时回滚会凭空造出一个幻影名额，所以什么都不做。
            //   uk_activity_participant 冲突 → 他在别的轮次中过奖，本轮名额确实该还。
            boolean sameRound = isWinnerInRound(roundId, participantId);
            if (!sameRound) {
                seckillService.rollback(roundId, participantId, activityId);
            }
            finish(roundId, participantId, messageId);
            channel.basicAck(deliveryTag, false);
            log.warn("重复中奖记录，{}: roundId={}, participantId={}",
                    sameRound ? "本轮的记录已存在，保留名额" : "跨轮次重复，已回滚名额",
                    roundId, participantId);
            return;
        } catch (Exception e) {
            // 事务回滚了：库存没扣、记录没写，名额该还，让用户可以重抢
            seckillService.rollback(roundId, participantId, activityId);
            finish(roundId, participantId, messageId);
            channel.basicAck(deliveryTag, false);
            log.error("抢奖落库失败，已回滚并丢弃消息: roundId={}, participantId={}, 错误={}",
                    roundId, participantId, e.getMessage(), e);
            return;
        }

        if (affected == null || affected == 0) {
            // 扣库存返回 0 有两种完全不同的含义，混在一起处理就会造幻影名额：
            //   1. 真的没库存了（Redis 与 DB 不一致）→ 名额该还，让用户重抢。
            //   2. 这条消息是重做，本人本轮的记录上次已经落库、库存上次也扣过了，
            //      此时库存本来就该是 0 → 名额必须保留，还回去就是多一个抢不掉的幻影。
            // 光靠 DuplicateKeyException 挡不住第 2 种：decreaseStock 先返回 0，
            // 根本走不到 insert，唯一索引没机会生效。
            boolean alreadyWon = isWinnerInRound(roundId, participantId);
            if (!alreadyWon) {
                seckillService.rollback(roundId, participantId, activityId);
                log.error("DB 库存不足，Redis 预扣与 DB 不一致: roundId={}, prizeId={}, participantId={}",
                        roundId, prizeId, participantId);
            } else {
                log.warn("重做时 DB 库存已耗尽，但本轮中奖记录已存在，名额保留: roundId={}, participantId={}",
                        roundId, participantId);
            }
            finish(roundId, participantId, messageId);
            channel.basicAck(deliveryTag, false);
            return;
        }

        // 到这里中奖已经成立：库存扣了、记录写了、事务提交了。
        // 后续任何失败都不能撤销它 —— 广播只是附带动作，失败顶多大屏晚一点看到。
        // 原来这里把异常抛给外层 catch，外层会「补回库存 + 回滚名额」但记录留着，
        // 结果是库存和 winner 数对不上，比广播失败本身严重得多。
        try {
            // 大屏要直接显示「谁抢到了」，所以把姓名学号一起带出去
            Map<String, Object> payload = new HashMap<>();
            payload.put("roundId", roundId);
            payload.put("participantId", participantId);

            Participant p = participantMapper.selectById(participantId);
            payload.put("participantName", p != null ? p.getName() : "幸运儿");
            payload.put("studentId", p != null ? p.getStudentId() : "");

            payload.put("prizeId", prizeId);
            payload.put("claimCode", winner.getClaimCode());
            payload.put("remaining", seckillService.getRemaining(roundId));

            webSocketHandler.broadcastToActivity(activityId, "lottery_winner", payload);
        } catch (Exception e) {
            log.error("中奖广播失败（不影响中奖有效性）: roundId={}, participantId={}, {}",
                    roundId, participantId, e.getMessage(), e);
        }

        finish(roundId, participantId, messageId);
        channel.basicAck(deliveryTag, false);
        log.info("抢奖落库成功: roundId={}, participantId={}, 领奖码={}",
                roundId, participantId, winner.getClaimCode());
    }

    // ==================== 弹幕消费 ====================

    @RabbitListener(queues = RabbitConfig.DANMAKU_QUEUE)
    public void handleDanmaku(Map<String, Object> danmakuData,
                              Channel channel,
                              @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        String messageId = asString(danmakuData.get("messageId"));

        // 弹幕走「进队即占位」的轻量幂等：丢一条弹幕不影响主流程，
        // 不需要抢奖那套「完成才标记」的强语义。
        if (!tryMarkConsumed(messageId)) {
            channel.basicAck(deliveryTag, false);
            return;
        }

        try {
            Long activityId = asLong(danmakuData.get(FIELD_ACTIVITY_ID));

            Object statusObj = danmakuData.get(FIELD_STATUS);
            int status = statusObj != null ? Integer.parseInt(statusObj.toString()) : 1;

            // 只有审核通过的弹幕才推送。
            // 被敏感词命中的消息也会进这个队列（status=2，用来留审计记录），
            // 原来这里无条件广播，等于「用户收到『已被拒绝』的提示，但违规内容照样打在 2000 人的大屏上」，
            // 敏感词过滤对整个现场是失效的。
            if (status == 1) {
                // 弹幕只推大屏（手机端不接收，理由见 batchBroadcastDanmaku 的注释）。
                // activityId 缺失也统一走这里，handler 内部会按「只推大屏」处理，
                // 不能用 broadcast（那会推给所有手机连接）。
                webSocketHandler.batchBroadcastDanmaku(activityId, "danmaku", danmakuData);
            } else {
                log.info("弹幕未通过审核，仅入库不广播: activityId={}, status={}, content={}",
                        activityId, status, danmakuData.get(FIELD_CONTENT));
            }

            Danmaku danmaku = new Danmaku();
            danmaku.setActivityId(activityId);
            Long pid = asLong(danmakuData.get(FIELD_PARTICIPANT_ID));
            if (pid != null) {
                danmaku.setParticipantId(pid);
            }
            danmaku.setContent((String) danmakuData.get(FIELD_CONTENT));
            danmaku.setStatus(status);

            danmakuBatchPersister.submit(danmaku);

            channel.basicAck(deliveryTag, false);
            removeDedup(messageId);

            log.debug("弹幕消息消费成功: activityId={}, content={}",
                    activityId, danmakuData.get(FIELD_CONTENT));

        } catch (Exception e) {
            removeDedup(messageId);
            handleConsumeFailure(channel, deliveryTag, messageId, "danmaku", e);
        }
    }

    // ==================== 抽奖结果广播 ====================

    @RabbitListener(queues = RabbitConfig.LOTTERY_RESULT_QUEUE)
    public void handleLotteryResult(Object winners,
                                    Channel channel,
                                    @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        try {
            webSocketHandler.broadcast("lottery_result", winners);
            channel.basicAck(deliveryTag, false);
            log.debug("抽奖结果消息消费成功");
        } catch (Exception e) {
            handleConsumeFailure(channel, deliveryTag, "lottery-result", "lottery", e);
        }
    }

    // ==================== 在线人数 ====================

    @RabbitListener(queues = RabbitConfig.ONLINE_COUNT_QUEUE)
    public void handleOnlineCount(Integer count,
                                  Channel channel,
                                  @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        try {
            webSocketHandler.broadcast("online_update", count);
            channel.basicAck(deliveryTag, false);
            log.debug("在线人数消息消费成功: count={}", count);
        } catch (Exception e) {
            handleConsumeFailure(channel, deliveryTag, "online", "online", e);
        }
    }

    // ==================== 幂等与重试 ====================

    /**
     * 抢奖幂等：判断这条消息是否已经真正处理完成
     *
     * 只认「完成标记」，不认「占位标记」。
     * 这是整个补偿链路能成立的前提：如果进队就占位，
     * 一旦进程在占位之后、落库之前崩溃，重投会被自己的占位挡掉，业务永远不做。
     */
    private boolean isProcessed(String messageId) {
        if (messageId == null || messageId.isEmpty()) {
            return false;
        }
        return Boolean.TRUE.equals(
                stringRedisTemplate.hasKey(RedisKeys.mqDedupDone(messageId)));
    }

    /**
     * 写入抢奖「已完成」标记（成功、失败、重复三种结论都算完成，都不该再重做）
     */
    private void markProcessed(String messageId) {
        if (messageId == null || messageId.isEmpty()) {
            return;
        }
        try {
            stringRedisTemplate.opsForValue()
                    .set(RedisKeys.mqDedupDone(messageId), "1", 24, TimeUnit.HOURS);
        } catch (Exception e) {
            // 标记写失败只会导致消息被重复消费一次，由唯一索引兜底，不影响正确性
            log.warn("写入抢奖完成标记失败: messageId={}, {}", messageId, e.getMessage());
        }
    }

    /**
     * 一次消费收尾：清掉在途记录 + 写完成标记
     */
    private void finish(Long roundId, Long participantId, String messageId) {
        removePending(roundId, participantId);
        markProcessed(messageId);
    }

    /**
     * 移除补偿任务的在途记录
     *
     * 移除失败不影响正确性：补偿任务查到 DB 已有 winner 会自己清掉。
     */
    private void removePending(Long roundId, Long participantId) {
        if (roundId == null || participantId == null) {
            return;
        }
        try {
            stringRedisTemplate.opsForZSet()
                    .remove(RedisKeys.joinPending(), roundId + ":" + participantId);
        } catch (Exception e) {
            log.warn("清理在途记录失败: roundId={}, participantId={}, {}", roundId, participantId, e.getMessage());
        }
    }

    /**
     * 该用户在本轮是否已有中奖记录
     *
     * 用来区分唯一索引冲突的两种来源，决定名额该保留还是该归还。
     */
    private boolean isWinnerInRound(Long roundId, Long participantId) {
        if (roundId == null || participantId == null) {
            return false;
        }
        Long count = winnerMapper.selectCount(new LambdaQueryWrapper<Winner>()
                .eq(Winner::getRoundId, roundId)
                .eq(Winner::getParticipantId, participantId));
        return count != null && count > 0;
    }

    /**
     * 弹幕幂等：标记消息已消费（进队即占位）
     *
     * @return true 首次消费；false 重复投递
     */
    private boolean tryMarkConsumed(String messageId) {
        if (messageId == null || messageId.isEmpty()) {
            return true;
        }
        Boolean first = stringRedisTemplate.opsForValue()
                .setIfAbsent(RedisKeys.mqDedup(messageId), "1", 24, TimeUnit.HOURS);
        return Boolean.TRUE.equals(first);
    }

    /**
     * 移除幂等标记（消费失败时用，让消息重投后还能被处理）
     */
    private void removeDedup(String messageId) {
        if (messageId != null && !messageId.isEmpty()) {
            stringRedisTemplate.delete(RedisKeys.mqDedup(messageId));
        }
    }

    /**
     * 消费失败：有限重试 + 死信兜底
     */
    private void handleConsumeFailure(Channel channel, long deliveryTag, String messageId,
                                      String messageType, Exception e) throws IOException {
        String retryKey = MQ_RETRY_KEY_PREFIX + messageType + ":" + messageId;

        int retryCount = 0;
        String cached = stringRedisTemplate.opsForValue().get(retryKey);
        if (cached != null) {
            try {
                retryCount = Integer.parseInt(cached);
            } catch (NumberFormatException ignored) {
                retryCount = 0;
            }
        }
        retryCount++;
        stringRedisTemplate.opsForValue().set(retryKey, String.valueOf(retryCount), 10, TimeUnit.MINUTES);

        if (retryCount <= MAX_RETRY_COUNT) {
            log.warn("{}消息消费失败，第 {}/{} 次重试: {}", messageType, retryCount, MAX_RETRY_COUNT, e.getMessage());
            channel.basicNack(deliveryTag, false, true);
        } else {
            log.error("{}消息消费失败，重试 {} 次超限，进入死信队列: {}",
                    messageType, MAX_RETRY_COUNT, e.getMessage(), e);
            channel.basicNack(deliveryTag, false, false);
            stringRedisTemplate.delete(retryKey);
        }
    }

    // ==================== 工具方法 ====================

    private String asString(Object value) {
        return value == null ? null : value.toString();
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

    private String generateClaimCode() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
    }
}
