# power-collector

能源电力设备采集监控平台。Java 21 + Spring Boot 3 + Netty + TDengine + Redis + H2。

## 架构

```
Modbus 从站(模拟器) ──TCP──▶ Netty 采集网关 ──┬─▶ TDengine  power.yc / power.yx（历史）
                                              ├─▶ Redis     dev:dev01:yc / :yx（实时）
                                              └─▶ H2        measurement / alarm（台账与告警）
```

读写边界：**实时值走 Redis，历史值走 TDengine**，H2 只做降级与业务台账。只有 `GOOD` 质量码的数据才落 TDengine。

## 启动

```bash
# 1) 基础设施（宿主机端口 6380 / 6030 / 6041，避开已有容器）
docker-compose up -d tdengine redis

# 2) 应用
mvn -s .mvn/settings.xml -Dmaven.repo.local=.m2repo -DskipTests package
java -jar target/power-collector-0.1.0.jar
```

## 接口

| 接口 | 数据来源 | 说明 |
|---|---|---|
| `GET /api/status` | - | 连接状态、点数、Redis 在线 |
| `GET /api/realtime` | Redis | 实时值（降级内存） |
| `GET /api/history?code=Ua&limit=100` | TDengine | 历史值（降级 H2） |
| `GET /api/trend?code=Ua&minutes=30&interval=1m` | TDengine | INTERVAL 降采样 |
| `GET /api/points` | H2 | 点表 |
| `GET /api/alarms?limit=20` | H2 | 活动告警 + 最近历史 |
| `GET /api/rules` | H2 | 告警规则 |
| `POST /api/sim/stop`、`/start` | - | 模拟拔网线/插回 |
| `POST /api/sim/set?addr=0&value=2500` | - | 人工置值触发越限 |
| `POST /api/sim/auto` | - | 恢复随机刷新 |
| `GET /` | - | 监控大屏（静态页 + ECharts） |

## 点表

| code | 类型 | Modbus | 说明 |
|---|---|---|---|
| Ua | YC | HR0 | 电压 ×10（k=0.1） |
| Ia | YC | HR1 | 电流 ×10（k=0.1） |
| P | YC | HR2 | 有功 W（k=0.001） |
| SOC | YC | HR3 | 电池 SOC |
| Breaker1 | YX | DI0/DI1 | 双点遥信 |

工程值 = `k × raw + b`。

## 质量码

| 值 | 含义 | 显示 | 告警 | 入库 |
|---|---|---|---|---|
| 0 GOOD | 可信 | 正常 | 参与 | ✅ |
| 1 STALE | 最后有效值，链路已断 | 标黄 | ❌ | ❌ |
| 2 BAD | 单点读取失败 | 标灰 | ❌ | ❌ |

## 告警状态机

`NORMAL → PENDING（越限开始）→ ALARM（持续时间达标）→ 恢复`。

- 只有 `GOOD` 参与判定，STALE/BAD 一律跳过；
- 规则表 `alarm_rule`：`GT / LT / OUT` + `duration_ms`；
- 活动告警落 H2 `alarm` 表，状态 `ACTIVE / RECOVERED`，记录触发值与峰值。

## 验收

**W1 采集与断线**

1. 启动后 `/api/realtime` 5 个点 `quality=0`；
2. `POST /api/sim/stop` → 日志 `link down: 5 points marked STALE`，`quality=1`；
3. `POST /api/sim/start` → 自动重连，恢复 `quality=0`。

**W2 存储**

4. `/api/history` 返回 TDengine 数据；`select count(*) from power.yc` 持续增长；
5. `/api/trend` 返回按分钟聚合的曲线；
6. 链路断开期间 TDengine 不新增 `q<>0` 的记录。

**W3 告警**

7. `POST /api/sim/set?addr=0&value=2500` 后持续 3 秒，`/api/alarms` 出现 ACTIVE 的“电压越限”；
8. `POST /api/sim/auto` 后 5 秒内变为 RECOVERED；
9. 越限后立刻 `POST /api/sim/stop`（断线），**不会**产生告警——STALE 不参与判定。

## 大屏

浏览器打开 `http://127.0.0.1:8080/`：5 个测点卡片（按质量码着色）、电压趋势、活动告警、演示按钮。

> `/` 是唯一页面；`6041` 是 TDengine REST（不是网页），`6380` 是 Redis（不是 HTTP），浏览器直接打开会空白或报错，属正常。

## IEC104 从站

端口 `2404`，把采集到的数据按 104 规约转发给主站：

| 项 | 实现 |
|---|---|
| APCI | I / S / U 三种帧；STARTDT、STOPDT、TESTFR 握手 |
| 总召唤 | `C_IC_NA_1(100)`：确认 COT=7 → 全量 COT=20 → 终止 COT=10 |
| 突发上送 | 遥信变位、遥测越死区，COT=3 |
| 遥测 | `M_ME_NC_1(13)` 短浮点，4 字节 IEEE754 |
| 遥信 | `M_DP_NA_1(3)` 双点，DIQ 低两位 |

IOA 映射：Ua=1、Ia=2、P=3、SOC=4、Breaker1=5。

```bash
# 探测：握手 + 总召唤 + 收 5 秒突发帧
powershell -NoProfile -ExecutionPolicy Bypass -File tools/iec104_probe.ps1 -Seconds 5
```

预期输出：`U-frame 0x0B` → `TI=100 COT=7` → 4 个 `TI=13 COT=20` + 1 个 `TI=3 COT=20` → `TI=100 COT=10` → 持续 `COT=3` 突发。

**未实现**（面试要主动说明边界）：k/w 窗口流控（只记录 S 帧、不阻塞发送）、时钟同步、遥控/遥调、分段 ASDU、单点遥信。

## 压测

```bash
# 504 测点（5 个真实点 + 500 个虚拟点 HR100..599），关闭 H2 单条写
java -jar target/power-collector-0.1.0.jar --stress.points=500 --store.h2-enabled=false
curl http://127.0.0.1:8080/api/metrics
```

实测（i7 / 单机 Docker，模拟器与采集同进程）：

| 版本 | 策略 | 稳态吞吐 | 失败 |
|---|---|---|---|
| v1 逐点轮询 | 每点一个请求，每秒 504 个请求 | **240 点/秒** | 36 次超时 |
| v2 批量读 + 多表插入 | 7 个批量请求/周期，1 条多表 INSERT/100 点 | **475 点/秒** | ~3 次 |
| v2 倍速（interval=500ms） | 同上，压力翻倍 | 615 点/秒 | 8600 次超时 |

结论：504 测点 @1Hz 稳定；容量边界约 600 点/秒，再往上开始批量超时。

## Docker

```bash
mvn -s .mvn/settings.xml -Dmaven.repo.local=.m2repo -DskipTests package
docker-compose up -d --build      # tdengine / redis / app
curl http://127.0.0.1:8080/api/status
```

| 容器 | 宿主机端口 | 说明 |
|---|---|---|
| power-app | 8080 | 应用（含模拟器） |
| power-tdengine | 6030 / 6041 | 时序库 + REST |
| power-redis | 6380 | 实时值缓存 |

容器内通过服务名互访（`redis:6379`、`tdengine:6041`），应用启动会等 TDengine 就绪（最多 30 秒重试）。

## 已知取舍

- Modbus 解码用 `LengthFieldBasedFrameDecoder(260, 4, 2, 0, 0)`，标准写法，不要改；仅当设备 length 不含 unitId 才用 `lengthAdjustment=+1`。
- 关监听端口不会断开已建立的连接，模拟器必须显式关闭活动 socket，否则测不出 STALE。
- TDengine 走 REST（6041），避免 JDBC 驱动的版本问题；批量写按点聚合多行 INSERT。
- 大屏的 ECharts 走 CDN，离线打不开图表（卡片和告警仍可用）。
- 点表变更后必须 `prune` Redis，否则实时接口会返回已删除的测点（压测种子切回 5 点时踩过）。
- 调度线程池调成 4：默认单线程时，慢速的 TDengine 写入会把采集轮询一起拖慢。
