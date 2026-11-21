package com.lucky.mq;

import com.lucky.entity.Winner;
import com.lucky.mapper.ParticipantMapper;
import com.lucky.mapper.PrizeMapper;
import com.lucky.mapper.WinnerMapper;
import com.lucky.service.SeckillService;
import com.lucky.websocket.LuckyWebSocketHandler;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 抢奖消费端分支单测
 *
 * 这里测的不是「正常落库」，而是各种异常路径下「名额该不该还」。
 * 每一条判错都会凭空多出或少掉一个名额，且现场只表现为「明明还有奖，谁都抢不到」，
 * 很难从事后日志反推，所以必须逐条钉死。
 *
 * 另：两阶段幂等之后，「重做」成为常态路径（崩溃后重投），
 * 下面每个用例都隐含了「这条消息可能是第二次执行」这个前提。
 */
@ExtendWith(MockitoExtension.class)
class MessageConsumerTest {

    @Mock
    private LuckyWebSocketHandler webSocketHandler;
    @Mock
    private DanmakuBatchPersister danmakuBatchPersister;
    @Mock
    private PrizeMapper prizeMapper;
    @Mock
    private WinnerMapper winnerMapper;
    @Mock
    private ParticipantMapper participantMapper;
    @Mock
    private SeckillService seckillService;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private ZSetOperations<String, String> zSetOperations;
    @Mock
    private Channel channel;

    private MessageConsumer consumer;

    private static final Long ROUND_ID = 1L;
    private static final Long ACTIVITY_ID = 10L;
    private static final Long PRIZE_ID = 20L;
    private static final Long PARTICIPANT_ID = 100L;
    private static final String MESSAGE_ID = "abc123";

    @BeforeEach
    void setUp() {
        consumer = new MessageConsumer(webSocketHandler, danmakuBatchPersister, prizeMapper,
                winnerMapper, participantMapper, seckillService, transactionTemplate, stringRedisTemplate);

        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(stringRedisTemplate.opsForZSet()).thenReturn(zSetOperations);
    }

    private Map<String, Object> message() {
        Map<String, Object> data = new HashMap<>();
        data.put("messageId", MESSAGE_ID);
        data.put("activityId", ACTIVITY_ID);
        data.put("roundId", ROUND_ID);
        data.put("participantId", PARTICIPANT_ID);
        data.put("prizeId", PRIZE_ID);
        return data;
    }

    /** 首次消费：没有完成标记 */
    private void stubNotProcessed() {
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(false);
    }

    @Test
    @DisplayName("已写完成标记的消息直接 ack，不再执行业务")
    void skipWhenAlreadyProcessed() throws Exception {
        when(stringRedisTemplate.hasKey(anyString())).thenReturn(true);

        consumer.handleJoin(message(), channel, 1L);

        verify(channel).basicAck(1L, false);
        verify(transactionTemplate, never()).execute(any());
        verify(seckillService, never()).rollback(any(), any(), any());
    }

    @Test
    @DisplayName("重做时库存已耗尽但本轮记录已存在：保留名额，绝不回滚")
    void keepQuotaWhenRetryAndStockExhausted() throws Exception {
        stubNotProcessed();
        // decreaseStock 返回 0，说明事务里根本走不到 insert，唯一索引没机会兜底
        when(transactionTemplate.execute(any())).thenReturn(0);
        when(winnerMapper.selectCount(any())).thenReturn(1L);

        consumer.handleJoin(message(), channel, 1L);

        verify(seckillService, never()).rollback(any(), any(), any());
        verify(channel).basicAck(1L, false);
    }

    @Test
    @DisplayName("库存耗尽且本轮无记录：回滚名额，让用户重抢")
    void rollbackWhenStockExhaustedWithoutWinner() throws Exception {
        stubNotProcessed();
        when(transactionTemplate.execute(any())).thenReturn(0);
        when(winnerMapper.selectCount(any())).thenReturn(0L);

        consumer.handleJoin(message(), channel, 1L);

        verify(seckillService).rollback(ROUND_ID, PARTICIPANT_ID, ACTIVITY_ID);
        verify(channel).basicAck(1L, false);
    }

    @Test
    @DisplayName("唯一索引冲突且本轮的记录已在库里：保留名额")
    void keepQuotaWhenDuplicateInSameRound() throws Exception {
        stubNotProcessed();
        when(transactionTemplate.execute(any()))
                .thenThrow(new DuplicateKeyException("Duplicate entry for key 'uk_round_participant'"));
        when(winnerMapper.selectCount(any())).thenReturn(1L);

        consumer.handleJoin(message(), channel, 1L);

        verify(seckillService, never()).rollback(any(), any(), any());
        verify(channel).basicAck(1L, false);
    }

    @Test
    @DisplayName("唯一索引冲突且是跨轮次中奖：归还本轮名额")
    void rollbackWhenDuplicateInAnotherRound() throws Exception {
        stubNotProcessed();
        when(transactionTemplate.execute(any()))
                .thenThrow(new DuplicateKeyException("Duplicate entry for key 'uk_activity_participant'"));
        when(winnerMapper.selectCount(any())).thenReturn(0L);

        consumer.handleJoin(message(), channel, 1L);

        verify(seckillService).rollback(ROUND_ID, PARTICIPANT_ID, ACTIVITY_ID);
    }

    @Test
    @DisplayName("事务本身失败：库存和记录都没写，归还名额")
    void rollbackWhenTransactionFails() throws Exception {
        stubNotProcessed();
        when(transactionTemplate.execute(any())).thenThrow(new RuntimeException("db down"));

        consumer.handleJoin(message(), channel, 1L);

        verify(seckillService).rollback(ROUND_ID, PARTICIPANT_ID, ACTIVITY_ID);
        // 事务回滚已经把库存还原了，这里再补一次就是多加
        verify(prizeMapper, never()).increaseStock(any());
        verify(channel).basicAck(1L, false);
    }

    @Test
    @DisplayName("落库成功但广播失败：中奖有效，不得回滚")
    void broadcastFailureDoesNotRollbackWinner() throws Exception {
        stubNotProcessed();
        when(transactionTemplate.execute(any())).thenReturn(1);
        doThrow(new RuntimeException("redis publish down"))
                .when(webSocketHandler).broadcastToActivity(any(), anyString(), any());

        consumer.handleJoin(message(), channel, 1L);

        // 中奖已经成立，广播失败只是大屏晚看到，撤销中奖反而制造库存与记录不一致
        verify(seckillService, never()).rollback(any(), any(), any());
        verify(prizeMapper, never()).increaseStock(any());
        verify(channel).basicAck(1L, false);
    }

    @Test
    @DisplayName("落库成功后清理在途记录并写完成标记")
    void clearPendingAndMarkProcessedAfterSuccess() throws Exception {
        stubNotProcessed();
        when(transactionTemplate.execute(any())).thenReturn(1);

        consumer.handleJoin(message(), channel, 1L);

        verify(zSetOperations).remove("lucky:join:pending", ROUND_ID + ":" + PARTICIPANT_ID);
        verify(valueOperations).set("lucky:mq:dedup:done:" + MESSAGE_ID, "1", 24,
                java.util.concurrent.TimeUnit.HOURS);
        verify(channel).basicAck(1L, false);
    }
}
