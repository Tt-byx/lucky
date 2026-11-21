-- 抢奖名额回收脚本（补偿用）
--
-- 场景：中奖记录已经落库，但 Redis 名额被误还过一次。
-- 典型成因：publisher confirm 超时，上层按「未送达」走了回滚，消息其实已经到了 broker 并被消费。
-- 后果：Redis 比 DB 多一个名额，这个名额永远抢不掉（抢到就因 DB 库存不足被回滚），
--       表现为「明明还有名额，每个人点了都提示系统繁忙」，且本轮永远不会自动结束。
--
-- 动作：把多还的那一个名额扣回来，并把去重标记补上。
--
-- KEYS[1] = 本轮剩余名额        lucky:round:stock:{roundId}
-- KEYS[2] = 本轮已抢到集合      lucky:round:winners:{roundId}
-- KEYS[3] = 本活动已中奖集合    lucky:activity:winners:{activityId}
-- ARGV[1] = participantId
--
-- 返回：1 已回收 / 0 无需处理（名额已是 0，说明这个幻影名额已经被别人抢走并消耗）

local stockKey = KEYS[1]
local roundSetKey = KEYS[2]
local activitySetKey = KEYS[3]
local participantId = ARGV[1]

local stock = redis.call('GET', stockKey)
if not stock then
    return 0
end
if tonumber(stock) <= 0 then
    return 0
end

-- 只在名额还有剩余时扣回：剩余为 0 说明幻影已经被别人抢掉，
-- 再扣就会变成负数，反而制造新的不一致。
redis.call('DECR', stockKey)
redis.call('SADD', roundSetKey, participantId)
redis.call('SADD', activitySetKey, participantId)

return 1
