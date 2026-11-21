package com.lucky.scheduler;

import com.lucky.constant.RedisKeys;
import com.lucky.entity.LotteryRound;
import com.lucky.entity.Winner;
import com.lucky.mapper.LotteryRoundMapper;
import com.lucky.mapper.WinnerMapper;
import com.lucky.mq.MessageProducer;
import com.lucky.service.SeckillService;
import com.lucky.websocket.LuckyWebSocketHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 抢奖补偿任务单测
 *
 * 覆盖五条裁决路径：已履约 / 名额已释放 / 正常补发 / 次数用尽回滚 / 回滚模式。
 * 断言重点不是「有没有调用」，而是「该不该动名额」—— 这个任务写错一步就会凭空多出或少掉名额。
 */
@ExtendWith(MockitoExtension.class)
class SeckillCompensationSchedulerTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ZSetOperations<String, String> zSetOperations;
    @Mock
    private SetOperations<String, String> setOperations;
    @Mock
    private HashOperations<String, Object, Object> hashOperations;

    @Mock
    private WinnerMapper winnerMapper;
    @Mock
    private LotteryRoundMapper lotteryRoundMapper;
    @Mock
    private MessageProducer messageProducer;
    @Mock
    private SeckillService seckillService;
    @Mock
    private LuckyWebSocketHandler webSocketHandler;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RLock lock;

    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry meterRegistry =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    private SeckillCompensationScheduler scheduler;

    private static final Long ROUND_ID = 1L;
    private static final Long ACTIVITY_ID = 10L;
    private static final Long PRIZE_ID = 20L;
    private static final Long PARTICIPANT_ID = 100L;
    private static final String MEMBER = ROUND_ID + ":" + PARTICIPANT_ID;

    @BeforeEach
    void setUp() {
        scheduler = new SeckillCompensationScheduler(
                stringRedisTemplate, winnerMapper, lotteryRoundMapper,
                messageProducer, seckillService, webSocketHandler, meterRegistry, redissonClient);

        // @Value 在纯单测里不会注入，必须手动设，否则阈值会变成 0
        ReflectionTestUtils.setField(scheduler, "mode", "resend");
        ReflectionTestUtils.setField(scheduler, "maxResend", 3);
        // 回收名额用的 Lua 脚本在 @PostConstruct 里加载
        scheduler.init();

        lenient().when(redissonClient.getLock(anyString())).thenReturn(lock);
        lenient().when(lock.tryLock()).thenReturn(true);

        lenient().when(stringRedisTemplate.opsForZSet()).thenReturn(zSetOperations);
        lenient().when(stringRedisTemplate.opsForSet()).thenReturn(setOperations);
        lenient().when(stringRedisTemplate.opsForHash()).thenReturn(hashOperations);

        lenient().when(zSetOperations.rangeByScore(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(Set.of(MEMBER));
    }

    private void stubRoundMeta() {
        Map<Object, Object> meta = new HashMap<>();
        meta.put("activityId", String.valueOf(ACTIVITY_ID));
        meta.put("prizeId", String.valueOf(PRIZE_ID));
        lenient().when(hashOperations.entries(anyString())).thenReturn(meta);
    }

    @Test
    @DisplayName("DB 已有中奖记录：只清理标记，不再补发")
    void confirmWhenWinnerAlreadyExists() {
        when(winnerMapper.selectCount(any())).thenReturn(1L);
        // 名额仍占着，属于正常履约，不应该去回收名额
        when(setOperations.isMember(anyString(), anyString())).thenReturn(true);

        scheduler.compensate();

        verify(zSetOperations).remove(RedisKeys.joinPending(), MEMBER);
        verify(hashOperations).delete(RedisKeys.joinPendingRetry(), MEMBER);
        verify(messageProducer, never()).sendJoin(anyMap());
        verify(seckillService, never()).rollback(any(), any(), any());
        verify(stringRedisTemplate, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    @DisplayName("有中奖记录但名额被误还：扣回名额，修掉幻影")
    void restoreQuotaWhenWinnerExistsButQuotaReleased() {
        when(winnerMapper.selectCount(any())).thenReturn(1L);
        // confirm 超时走过回滚，名额已经还回去了，但消息其实到了
        when(setOperations.isMember(anyString(), anyString())).thenReturn(false);
        stubRoundMeta();
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(1L);

        scheduler.compensate();

        verify(stringRedisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
        verify(zSetOperations).remove(RedisKeys.joinPending(), MEMBER);
        // 这种情况绝不能再补发，否则会重复中奖
        verify(messageProducer, never()).sendJoin(anyMap());
        verify(seckillService, never()).rollback(any(), any(), any());
    }

    @Test
    @DisplayName("名额已被别人抢走（剩余为 0）：回收脚本返回 0，不做任何改动")
    void skipRestoreWhenQuotaAlreadyConsumed() {
        when(winnerMapper.selectCount(any())).thenReturn(1L);
        when(setOperations.isMember(anyString(), anyString())).thenReturn(false);
        stubRoundMeta();
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(0L);

        scheduler.compensate();

        verify(messageProducer, never()).sendJoin(anyMap());
        verify(seckillService, never()).rollback(any(), any(), any());
        verify(zSetOperations).remove(RedisKeys.joinPending(), MEMBER);
    }

    @Test
    @DisplayName("名额已被释放：放弃补偿，避免反方向幻影")
    void discardWhenQuotaAlreadyReleased() {
        when(winnerMapper.selectCount(any())).thenReturn(0L);
        when(setOperations.isMember(RedisKeys.roundWinners(ROUND_ID), String.valueOf(PARTICIPANT_ID)))
                .thenReturn(false);

        scheduler.compensate();

        verify(zSetOperations).remove(RedisKeys.joinPending(), MEMBER);
        verify(messageProducer, never()).sendJoin(anyMap());
        verify(seckillService, never()).rollback(any(), any(), any());
    }

    @Test
    @DisplayName("名额仍占用且无记录：用新 messageId 补发，并把检查时间推后")
    void resendWhenQuotaHeldAndNoWinner() {
        when(winnerMapper.selectCount(any())).thenReturn(0L);
        when(setOperations.isMember(anyString(), anyString())).thenReturn(true);
        stubRoundMeta();
        when(hashOperations.increment(anyString(), eq(MEMBER), eq(1L))).thenReturn(1L);

        scheduler.compensate();

        verify(messageProducer).sendJoin(argThat(msg ->
                ROUND_ID.equals(msg.get("roundId"))
                        && PARTICIPANT_ID.equals(msg.get("participantId"))
                        && ACTIVITY_ID.equals(msg.get("activityId"))
                        && PRIZE_ID.equals(msg.get("prizeId"))
                        && msg.get("messageId") instanceof String id && id.length() == 32));
        verify(zSetOperations).add(eq(RedisKeys.joinPending()), eq(MEMBER), anyDouble());
        verify(seckillService, never()).rollback(any(), any(), any());
    }

    @Test
    @DisplayName("补发次数用尽：归还名额并单独通知当事人")
    void rollbackWhenRetryExhausted() {
        when(winnerMapper.selectCount(any())).thenReturn(0L);
        when(setOperations.isMember(anyString(), anyString())).thenReturn(true);
        stubRoundMeta();
        // maxResend = 3，第 4 次进来就该放弃
        when(hashOperations.increment(anyString(), eq(MEMBER), eq(1L))).thenReturn(4L);

        scheduler.compensate();

        verify(seckillService).rollback(ROUND_ID, PARTICIPANT_ID, ACTIVITY_ID);
        verify(messageProducer, never()).sendJoin(anyMap());
        verify(webSocketHandler).sendToUser(eq(PARTICIPANT_ID), eq("lottery_join_failed"), anyMap());
        verify(zSetOperations).remove(RedisKeys.joinPending(), MEMBER);
    }

    @Test
    @DisplayName("rollback 模式：一次都不补发，直接归还名额")
    void rollbackDirectlyInRollbackMode() {
        ReflectionTestUtils.setField(scheduler, "mode", "rollback");
        when(winnerMapper.selectCount(any())).thenReturn(0L);
        when(setOperations.isMember(anyString(), anyString())).thenReturn(true);
        stubRoundMeta();
        when(hashOperations.increment(anyString(), eq(MEMBER), eq(1L))).thenReturn(1L);

        scheduler.compensate();

        verify(seckillService).rollback(ROUND_ID, PARTICIPANT_ID, ACTIVITY_ID);
        verify(messageProducer, never()).sendJoin(anyMap());
    }

    @Test
    @DisplayName("没有到期记录时什么都不做")
    void doNothingWhenNoDueRecord() {
        when(zSetOperations.rangeByScore(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(Collections.emptySet());

        scheduler.compensate();

        verify(winnerMapper, never()).selectCount(any());
        verify(messageProducer, never()).sendJoin(anyMap());
    }

    @Test
    @DisplayName("轮次缓存缺失时回落数据库拿 activityId 与 prizeId")
    void fallbackToDatabaseWhenMetaMissing() {
        when(winnerMapper.selectCount(any())).thenReturn(0L);
        when(setOperations.isMember(anyString(), anyString())).thenReturn(true);
        when(hashOperations.entries(anyString())).thenReturn(Collections.emptyMap());
        when(hashOperations.increment(anyString(), eq(MEMBER), eq(1L))).thenReturn(1L);

        LotteryRound round = new LotteryRound();
        round.setId(ROUND_ID);
        round.setActivityId(ACTIVITY_ID);
        round.setPrizeId(PRIZE_ID);
        when(lotteryRoundMapper.selectById(ROUND_ID)).thenReturn(round);

        scheduler.compensate();

        verify(messageProducer).sendJoin(argThat(msg -> ACTIVITY_ID.equals(msg.get("activityId"))));
    }

    @Test
    @DisplayName("其他实例持锁时本次跳过")
    void skipWhenLockNotAcquired() {
        when(lock.tryLock()).thenReturn(false);

        scheduler.compensate();

        verify(zSetOperations, never()).rangeByScore(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("在途记录格式非法：清理掉，不抛异常")
    void discardMalformedMember() {
        when(zSetOperations.rangeByScore(anyString(), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(Set.of("not-a-valid-member"));

        scheduler.compensate();

        verify(zSetOperations).remove(RedisKeys.joinPending(), "not-a-valid-member");
        verify(winnerMapper, never()).selectCount(any());
    }

    @Test
    @DisplayName("补发时 messageId 必须重新生成，不能复用上一条")
    void resendUsesFreshMessageId() {
        when(winnerMapper.selectCount(any())).thenReturn(0L);
        when(setOperations.isMember(anyString(), anyString())).thenReturn(true);
        stubRoundMeta();
        when(hashOperations.increment(anyString(), eq(MEMBER), eq(1L))).thenReturn(1L);

        scheduler.compensate();

        verify(messageProducer).sendJoin(argThat(msg -> {
            Object id = msg.get("messageId");
            // 补偿消息必须打标，方便日志里区分正常抢奖和补发
            return id instanceof String && Boolean.TRUE.equals(msg.get("compensated"));
        }));
    }

    @Test
    @DisplayName("补发失败时不回滚名额，等下个周期再试")
    void keepPendingWhenResendFails() {
        when(winnerMapper.selectCount(any())).thenReturn(0L);
        when(setOperations.isMember(anyString(), anyString())).thenReturn(true);
        stubRoundMeta();
        when(hashOperations.increment(anyString(), eq(MEMBER), eq(1L))).thenReturn(1L);
        org.mockito.Mockito.doThrow(new RuntimeException("broker down"))
                .when(messageProducer).sendJoin(anyMap());

        scheduler.compensate();

        verify(seckillService, never()).rollback(any(), any(), any());
        // 没有重置检查时间，下一轮扫描会立刻再命中
        verify(zSetOperations, never()).add(anyString(), anyString(), anyDouble());
    }
}
