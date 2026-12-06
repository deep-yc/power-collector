# power-collector

[![build](https://github.com/deep-yc/power-collector/actions/workflows/build.yml/badge.svg)](https://github.com/deep-yc/power-collector/actions/workflows/build.yml)
![Java](https://img.shields.io/badge/Java-21-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.3-6DB33F)
![TDengine](https://img.shields.io/badge/TDengine-3.3-1f6feb)
![Redis](https://img.shields.io/badge/Redis-7-red)
![IEC104](https://img.shields.io/badge/IEC%2060870--5--104-slave-8b5cf6)

> 面向能源电力场景的设备采集监控平台。注重于解决三类现场问题：
> **链路断了怎么办、数据抖了怎么判、几百个测点怎么不把系统压垮。**

| 维度 | 说明 |
|---|---|
| 技术栈 | Java 21 · Spring Boot 3.3 · Netty · TDengine · Redis · H2 · IEC 60870-5-104 |
| 规模 | 22 个类 / 1764 行 |
| 验证 | 5 个单元测试 · GitHub Actions 通过 |
| 实测 | 504 测点稳态 475 点/秒；批量读把 504 个请求降到 7 个 |

![监控大屏](docs/dashboard.png)

## 这个项目做了什么

一条完整链路：

```
Modbus 从站 ──▶ Netty 采集网关 ──┬──▶ TDengine（历史，双超级表）
                                 ├──▶ Redis（实时值）
                                 └──▶ 告警状态机 ──▶ ECharts 大屏
                                        │
                                        └──▶ IEC 60870-5-104 从站 ──▶ 调度主站
```

四个关键设计：

1. **三档质量码** `GOOD / STALE / BAD`：区分「链路断了」和「单点读失败」。STALE 只用于显示，**不参与告警、不落库**，这是断线不误报的关键。
2. **批量采集**：按功能码把连续地址合并，504 个测点从 504 个请求降到 7 个。
3. **写入聚合**：一条多表 `INSERT ... USING ... VALUES`，500 个点的落库语句从 504 条降到 6 条。
4. **自实现 104 从站**：APCI 的 I/S/U 帧、STARTDT 握手、总召唤 7/20/10、COT=3 突发上送。

## 实测

| 场景 | 结果 |
|---|---|
| 504 测点 @1Hz | **475 点/秒**，失败率 < 0.5% |
| 优化前（逐点轮询） | 240 点/秒 |
| 2 倍压力（500ms 周期） | 615 点/秒，开始批量超时 → 容量边界约 600 点/秒 |
| 断线时 | 全部测点转 STALE，告警**不**误报 |
| 总召唤 | 4 个浮点遥测 + 1 个双点遥信，7→20→10 时序完整 |

> 数据为单机单进程、模拟器与采集同进程的实测值，不是估算。

## 快速开始

**Windows 一键启动**：双击 `start.bat`（自动拉起 Docker Desktop、构建 jar、启动容器、打开大屏）。停止用 `stop.bat`。

手动方式：

```bash
# 1) 起基础设施（宿主机端口 6380 / 6030 / 6041 / 2404）
docker-compose up -d tdengine redis

# 2) 构建并启动应用
mvn -s .mvn/settings.xml -Dmaven.repo.local=.m2repo -DskipTests package
java -jar target/power-collector-0.1.0.jar

# 3) 打开大屏
#    http://127.0.0.1:8080/
```

一键全栈（含应用容器）：

```bash
docker-compose up -d --build
```

单元测试：`mvn -s .mvn/settings.xml test`（JUnit 5 + Mockito，覆盖告警状态机、质量码等纯逻辑）。

## 接口

| 接口 | 数据来源 | 说明 |
|---|---|---|
| `GET /api/status` | - | 连接状态、点数、Redis 在线 |
| `GET /api/realtime` | Redis | 实时值（降级内存） |
| `GET /api/history?code=Ua&limit=100` | TDengine | 历史值（降级 H2） |
| `GET /api/trend?code=Ua&minutes=30&interval=1m` | TDengine | INTERVAL 降采样 |
| `GET /api/alarms?limit=20` | H2 | 活动告警 + 最近历史 |
| `GET /api/rules` | H2 | 告警规则 |
| `GET /api/metrics` | - | 采集吞吐指标 |
| `POST /api/sim/stop`、`/start` | - | 模拟拔网线 / 插回 |
| `POST /api/sim/set?addr=0&value=2500` | - | 人工置值触发越限 |
| `POST /api/sim/auto` | - | 恢复随机刷新 |

## 点表

| code | 类型 | Modbus | 说明 |
|---|---|---|---|
| Ua | YC | HR0 | 电压 ×10（k=0.1） |
| Ia | YC | HR1 | 电流 ×10（k=0.1） |
| P | YC | HR2 | 有功 W（k=0.001） |
| SOC | YC | HR3 | 电池 SOC |
| Breaker1 | YX | DI0/DI1 | 双点遥信 |

工程值 = `k × raw + b`，系数与基准全部放点表，不写死在代码里。

## 质量码

| 值 | 含义 | 显示 | 告警 | 入库 |
|---|---|---|---|---|
| 0 GOOD | 可信 | 正常 | 参与 | ✅ |
| 1 STALE | 最后有效值，链路已断 | 标黄 | ❌ | ❌ |
| 2 BAD | 单点读取失败 | 标灰 | ❌ | ❌ |

## 告警状态机

`NORMAL → PENDING（越限开始）→ ALARM（持续时间达标）→ 恢复`

- 只有 `GOOD` 参与判定，STALE/BAD 一律跳过；
- 规则表 `alarm_rule` 支持 `GT / LT / OUT` + `duration_ms`；
- 活动告警落 H2 `alarm` 表，状态 `ACTIVE / RECOVERED`，记录触发值与峰值。

演示：`POST /api/sim/set?addr=0&value=2500` → 持续 3 秒后 `/api/alarms` 出现「电压越限」；`POST /api/sim/auto` 后自动恢复。

## IEC104 从站

端口 `2404`，把采集数据按 104 规约转发：

| 项 | 实现 |
|---|---|
| APCI | I / S / U 三种帧；STARTDT、STOPDT、TESTFR 握手 |
| 总召唤 | `C_IC_NA_1(100)`：确认 COT=7 → 全量 COT=20 → 终止 COT=10 |
| 突发上送 | 遥信变位、遥测越死区，COT=3 |
| 遥测 | `M_ME_NC_1(13)` 短浮点 |
| 遥信 | `M_DP_NA_1(3)` 双点，DIQ 低两位 |

IOA 映射：Ua=1、Ia=2、P=3、SOC=4、Breaker1=5。

```bash
powershell -NoProfile -ExecutionPolicy Bypass -File tools/iec104_probe.ps1 -Seconds 5
```

预期：`U-frame 0x0B` → `TI=100 COT=7` → 4 个 `TI=13 COT=20` + 1 个 `TI=3 COT=20` → `TI=100 COT=10` → 持续 `COT=3`。

**未实现**（边界）：k/w 窗口流控、时钟同步、遥控/遥调、分段 ASDU、单点遥信。

## 压测

```bash
java -jar target/power-collector-0.1.0.jar --stress.points=500 --store.h2-enabled=false
curl http://127.0.0.1:8080/api/metrics
```

优化路径：逐点轮询（240/s）→ 批量读（仍 247/s，瓶颈在写入）→ 多表聚合插入（475/s）→ 倍速压测（615/s，开始超时）。

## 目录结构

```
src/main/java/io/github/deepyc/power/
├── sim/        Modbus TCP 从站（模拟设备，支持拔网线/置值）
├── collect/    Netty 客户端、批量采集、质量码、指标
├── taos/       TDengine REST 客户端、建表、多表批量写
├── cache/      Redis 实时值缓存
├── alert/      告警状态机
├── iec104/     IEC 60870-5-104 从站
├── store/      点表 / 历史 / 告警仓库（H2）
└── api/        REST 接口
tools/          IEC104 探测脚本
docs/           简历 bullet 与面试问答稿
```

## 已知取舍

- Modbus 解码用 `LengthFieldBasedFrameDecoder(260, 4, 2, 0, 0)`，标准写法；仅当设备 length 不含 unitId 才用 `lengthAdjustment=+1`。
- 关监听端口不会断开已建立的连接，模拟器必须显式关闭活动 socket，否则测不出 STALE。
- TDengine 走 REST（6041），避免 JDBC 驱动版本问题；批量写按点聚合。
- 点表变更后要 `prune` Redis，否则实时接口会返回已删除的测点。
- 调度线程池调成 4：默认单线程时慢速写入会把采集轮询一起拖慢。
- 大屏 ECharts 走 CDN，离线时图表不显示（卡片和告警仍可用）。
