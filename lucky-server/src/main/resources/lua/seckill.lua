-- 抢奖原子脚本
-- 一次 Redis 调用内完成：频率限制 → 库存判断 → 本轮去重 → 跨轮次去重 → 扣减 → 记录 → 登记待确认
--
-- KEYS[1] = 本轮剩余名额        lucky:round:stock:{roundId}
-- KEYS[2] = 本轮已抢到集合      lucky:round:winners:{roundId}
-- KEYS[3] = 本活动已中奖集合    lucky:activity:winners:{activityId}
-- KEYS[4] = 该用户点击频率计数   lucky:join:rate:{participantId}
-- KEYS[5] = 待确认集合（ZSET）   lucky:join:pending
-- ARGV[1] = participantId
-- ARGV[2] = 每秒最大点击次数
-- ARGV[3] = 当前时间戳（毫秒），作为待确认记录的首次检查时间
-- ARGV[4] = roundId，用于拼待确认记录的 member
--
-- 返回值：
--   1  抢奖成功
--   0  本轮名额已抢完
--  -1  本轮已抢到（重复点击）
--  -2  本活动已中过奖（跨轮次限一次）
--  -3  本轮未预热（库存 key 不存在，通常表示轮次未开始）
--  -6  点击过于频繁（疑似脚本连点）

local stockKey = KEYS[1]
local roundSetKey = KEYS[2]
local activitySetKey = KEYS[3]
local rateKey = KEYS[4]
local pendingKey = KEYS[5]
local participantId = ARGV[1]
local maxPerSecond = tonumber(ARGV[2]) or 5
local nowMillis = tonumber(ARGV[3]) or 0
local roundId = ARGV[4]

-- 0. 频率限制
--    放在最前面：脚本连点时，请求在扣减之前就被挡掉，不浪费库存判断和后续的 MQ 投递。
--    阈值按「正常手点根本到不了」来定，1 秒 5 次已经非常宽容。
local clicks = redis.call('INCR', rateKey)
if clicks == 1 then
    redis.call('PEXPIRE', rateKey, 1000)
end
if clicks > maxPerSecond then
    return -6
end

local stock = redis.call('GET', stockKey)
if not stock then
    return -3
end

if tonumber(stock) <= 0 then
    return 0
end

if redis.call('SISMEMBER', roundSetKey, participantId) == 1 then
    return -1
end

if redis.call('SISMEMBER', activitySetKey, participantId) == 1 then
    return -2
end

redis.call('DECR', stockKey)
redis.call('SADD', roundSetKey, participantId)
redis.call('SADD', activitySetKey, participantId)

-- 登记「在途」记录：名额已经扣了，但中奖记录还没落库。
-- 这条记录是补偿任务唯一的信息来源 —— 没有它，一旦消息丢了，
-- 系统只知道「名额少了」，不知道「该补发给谁」。
-- 放在脚本内写，保证「扣名额」和「登记在途」不可能只成功一半。
redis.call('ZADD', pendingKey, nowMillis, roundId .. ':' .. participantId)

return 1
