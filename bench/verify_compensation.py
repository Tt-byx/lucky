"""补偿链路端到端验证

不复现「进程崩溃」这个瞬时窗口，而是直接构造它留下的最终状态：
  Redis 名额已扣、pending 有记录、winner 表没有记录、DB 库存已回补
这是消息丢失后系统真正所处的形态，补偿任务要能把它救回来。

跑法：python bench/verify_compensation.py
"""
import subprocess
import sys
import time

import requests

BASE = "http://localhost:8081"
MYSQL = ["docker", "exec", "lucky-mysql", "mysql", "-uroot", "-p123456", "lucky", "-N", "-B", "-e"]
REDIS = ["docker", "exec", "lucky-redis", "redis-cli", "-a", "lucky-dev-redis", "--no-auth-warning"]


def sql(statement):
    out = subprocess.run(MYSQL + [statement], capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(f"SQL 失败: {out.stderr.strip()}")
    return out.stdout.strip()


def redis(*args):
    out = subprocess.run(REDIS + list(args), capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(f"Redis 失败: {out.stderr.strip()}")
    return out.stdout.strip()


def check(name, ok, detail=""):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}{(' | ' + detail) if detail else ''}")
    return ok


def main():
    results = []
    suffix = str(int(time.time()))[-6:]

    # ---------- 准备：活动 / 奖品 / 轮次 ----------
    r = requests.post(f"{BASE}/api/auth/login", json={"username": "admin", "password": "admin123"})
    token = r.json()["data"]["token"]
    admin = {"Authorization": f"Bearer {token}"}

    r = requests.post(f"{BASE}/api/activity", headers=admin, json={
        "name": f"补偿验证-{suffix}",
        "startTime": "2026-11-21 00:00:00",
        "endTime": "2026-11-30 23:59:59",
    })
    aid = r.json()["data"]["id"]

    r = requests.post(f"{BASE}/api/prize", headers=admin, json={
        "activityId": aid, "name": f"验证奖品-{suffix}", "totalStock": 5, "stock": 5,
    })
    prize = r.json()["data"]
    pid = prize["id"]

    r = requests.post(f"{BASE}/api/lottery/round", headers=admin, json={
        "activityId": aid, "prizeId": pid, "roundName": f"补偿轮-{suffix}", "winnerCount": 3,
    })
    rid = r.json()["data"]["id"]

    requests.post(f"{BASE}/api/lottery/round/{rid}/start", headers=admin)
    print(f"轮次已开: activityId={aid}, prizeId={pid}, roundId={rid}")

    # ---------- 用户抢奖 ----------
    r = requests.post(f"{BASE}/api/scan/login", json={
        "activityId": aid, "studentId": f"S{suffix}", "name": "补偿甲", "phone": "13800000001",
    })
    body = r.json()["data"]
    ptoken, ptid = body["token"], body["participantId"]
    user = {"Authorization": ptoken}

    r = requests.post(f"{BASE}/api/lottery/join/{rid}", headers=user)
    join = r.json()["data"]
    results.append(check("抢奖返回成功", join.get("code") == 1, f"code={join.get('code')}"))

    time.sleep(2)
    r = requests.get(f"{BASE}/api/lottery/result?roundId={rid}", headers=user)
    winner = r.json().get("data")
    results.append(check("消息正常消费并落库", winner is not None,
                         f"claimCode={winner.get('claimCode') if winner else 'None'}"))

    stock_after_join = int(sql(f"SELECT stock FROM prize WHERE id={pid}"))
    results.append(check("DB 库存已扣 1", stock_after_join == 4, f"stock={stock_after_join}"))

    pending_before = redis("ZSCORE", "lucky:join:pending", f"{rid}:{ptid}")
    results.append(check("消费成功后已清理在途记录", pending_before == "", f"score={pending_before or '空'}"))

    # ---------- 故障注入：还原成「消息丢失」的最终状态 ----------
    print("\n注入故障：删除 winner + 回补 DB 库存 + 恢复在途记录")
    sql(f"DELETE FROM winner WHERE round_id={rid} AND participant_id={ptid}")
    sql(f"UPDATE prize SET stock = stock + 1 WHERE id={pid}")
    redis("ZADD", "lucky:join:pending", "0", f"{rid}:{ptid}")
    redis("HSET", "lucky:join:pending:retry", f"{rid}:{ptid}", "0")

    results.append(check("winner 记录已抹除",
                         sql(f"SELECT COUNT(*) FROM winner WHERE round_id={rid}") == "0"))
    results.append(check("在途记录已恢复",
                         redis("ZSCORE", "lucky:join:pending", f"{rid}:{ptid}") != ""))
    results.append(check("名额仍占着（roundWinners 有该用户）",
                         redis("SISMEMBER", f"lucky:round:winners:{rid}", str(ptid)) == "1"))

    # ---------- 等补偿任务 ----------
    print("\n等待补偿任务（最长 75 秒）...")
    recovered = False
    for _ in range(25):
        time.sleep(3)
        if sql(f"SELECT COUNT(*) FROM winner WHERE round_id={rid} AND participant_id={ptid}") == "1":
            recovered = True
            break

    results.append(check("补偿任务补发并重建中奖记录", recovered))
    if recovered:
        results.append(check("补发后 DB 库存重新扣回 1",
                             int(sql(f"SELECT stock FROM prize WHERE id={pid}")) == 4,
                             f"stock={sql(f'SELECT stock FROM prize WHERE id={pid}')}"))
        results.append(check("补发后清理在途记录",
                             redis("ZSCORE", "lucky:join:pending", f"{rid}:{ptid}") == ""))
        r = requests.get(f"{BASE}/api/lottery/result?roundId={rid}", headers=user)
        w = r.json().get("data")
        results.append(check("用户 /result 能查到结果", w is not None,
                             f"claimCode={w.get('claimCode') if w else 'None'}"))

    # ---------- 联动验证：名额已释放时不得补发 ----------
    print("\n联动验证：名额已被释放时必须放弃补偿")
    r = requests.post(f"{BASE}/api/scan/login", json={
        "activityId": aid, "studentId": f"R{suffix}", "name": "补偿乙", "phone": "13800000002",
    })
    body2 = r.json()["data"]
    ptoken2, ptid2 = body2["token"], body2["participantId"]
    requests.post(f"{BASE}/api/lottery/join/{rid}", headers={"Authorization": ptoken2})
    time.sleep(2)

    sql(f"DELETE FROM winner WHERE round_id={rid} AND participant_id={ptid2}")
    redis("SREM", f"lucky:round:winners:{rid}", str(ptid2))
    redis("ZADD", "lucky:join:pending", "0", f"{rid}:{ptid2}")

    time.sleep(35)
    results.append(check("名额已释放时不补发（不制造反方向幻影）",
                         sql(f"SELECT COUNT(*) FROM winner WHERE round_id={rid} AND participant_id={ptid2}") == "0"))
    results.append(check("放弃后清理在途记录",
                         redis("ZSCORE", "lucky:join:pending", f"{rid}:{ptid2}") == ""))

    # ---------- 联动验证 2：中奖记录存在但名额被误还，必须扣回 ----------
    print("\n联动验证：中奖记录存在但名额被误还，必须扣回幻影")
    r = requests.post(f"{BASE}/api/scan/login", json={
        "activityId": aid, "studentId": f"Q{suffix}", "name": "补偿丙", "phone": "13800000003",
    })
    body3 = r.json()["data"]
    ptoken3, ptid3 = body3["token"], body3["participantId"]
    requests.post(f"{BASE}/api/lottery/join/{rid}", headers={"Authorization": ptoken3})
    time.sleep(2)

    stock_before_bad_rollback = int(redis("GET", f"lucky:round:stock:{rid}"))
    # 模拟 publisher confirm 超时走了回滚：名额还回去，但消息其实到了、记录也在
    redis("SREM", f"lucky:round:winners:{rid}", str(ptid3))
    redis("INCR", f"lucky:round:stock:{rid}")
    redis("ZADD", "lucky:join:pending", "0", f"{rid}:{ptid3}")

    results.append(check("注入后 Redis 名额比实际多 1",
                         int(redis("GET", f"lucky:round:stock:{rid}")) == stock_before_bad_rollback + 1,
                         f"stock={redis('GET', f'lucky:round:stock:{rid}')}"))

    time.sleep(35)
    stock_after = int(redis("GET", f"lucky:round:stock:{rid}"))
    results.append(check("补偿任务扣回幻影名额", stock_after == stock_before_bad_rollback,
                         f"{stock_before_bad_rollback} -> {stock_after}"))
    results.append(check("扣回时不影响已落库的中奖记录",
                         sql(f"SELECT COUNT(*) FROM winner WHERE round_id={rid} AND participant_id={ptid3}") == "1"))
    results.append(check("扣回后清理在途记录",
                         redis("ZSCORE", "lucky:join:pending", f"{rid}:{ptid3}") == ""))

    print(f"\n通过 {sum(results)}/{len(results)}")
    return 0 if all(results) else 2


if __name__ == "__main__":
    sys.exit(main())
