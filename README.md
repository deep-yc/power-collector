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
| 规模 | 35 个类 / 3483 行 |
| 验证 | 33 个单元测试 · GitHub Actions 通过 |
| 实测 | 504 测点稳态 475 点/秒；批量读把 504 个请求降到 7 个；EMS 下发回读 7~13ms；点表导入 12/21 通过、9 条给出拒绝原因 |

![监控大屏](docs/dashboard.png)

## 这个项目做了什么

一条完整链路：

```
Modbus 从站 ──▶ Netty 采集网关 ──┬──▶ TDengine（历史，双超级表）
                                 ├──▶ Redis（实时值）
                                 └──▶ 告警状态机 ──▶ ECharts 大屏
                                        │
                                        └──▶ IEC 60870-5-104 从站 ──▶ 调度主站

储能 EMS 回路（`/ems.html`）：

  电价表 ──▶ 策略层 ──▶ 控制层 ──▶ Modbus 遥调区 ──▶ PCS ──▶ 电池
             峰谷套利    护栏校验      FC16 整块写      爬坡     SOC 积分
             需量控制    回读比对       HR200~202        保护
                         回滚/闭锁         ▲                    │
                                           └── 采集网关（1Hz）◀──┘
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
| 总召唤 | 13 个浮点遥测 + 1 个双点遥信，7→20→10 时序完整 |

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
#    http://127.0.0.1:8080/         采集监控大屏
#    http://127.0.0.1:8080/ems.html EMS 控制台（策略 / 下发 / 审计）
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
| `POST /api/sim/fault?code=1`、`/clear` | - | 注入 / 清除故障字，验证护栏闭锁 |
| `POST /api/sim/stuck?on=true` | - | 设备假 ACK（写入被吞），验证回读与回滚 |
| `GET /api/ems/status` | 内存 + 采集 | SOC、功率、时段、收益、上次决策与下发结果 |
| `POST /api/ems/slot?name=valley\|peak\|flat\|auto` | - | 强制演示时段（不必等真实钟点） |
| `POST /api/ems/strategy?name=peak_valley\|idle` | - | 策略切换 |
| `POST /api/ems/manual?p=100&q=0&run=true` | Modbus 写 | 手动下发，走同一套护栏与回读，**不是后门** |
| `GET /api/ems/audit?limit=30` | H2 | 指令审计（含被拒绝的） |
| `GET /api/ems/series?minutes=5` | 内存环形缓冲 | 功率/SOC 曲线，不依赖 TDengine 也能演示 |
| `POST /api/points/import?dryRun=true` | 点表 JSON | 导入盲探工具产出的点表，先校验再落库 |

## 点表

| code | 类型 | Modbus | 说明 |
|---|---|---|---|
| Ua | YC | HR0 | 电压 ×10（k=0.1） |
| Ia | YC | HR1 | 电流 ×10（k=0.1） |
| P | YC | HR2 | 有功 W（k=0.001） |
| SOC | YC | HR3 | 电池 SOC |
| Breaker1 | YX | DI0/DI1 | 双点遥信 |
| PcsPset | YC | HR100 | PCS 设定值回读（s16，kW，负=充电） |
| PcsP | YC | HR101 | PCS 实际功率（s16） |
| PcsState | YC | HR102 | 0 待机 / 1 充电 / 2 放电 / 3 保护 |
| PcsFault | YC | HR103 | 故障字（bit0 超温、bit1 SOC 高、bit2 SOC 低、bit3 急停） |
| LoadP / GridP | YC | HR104 / HR105 | 站内负荷 / 并网点功率（s16，正=购电） |
| SOH / CellTmax / CellVmin | YC | HR106~108 | 电池健康度、电芯最高温（×0.1℃）、单体最低压 |
| **SetP / SetQ / Cmd** | **YT** | **HR200~202** | 遥调区：有功设定、无功设定、运行命令，**只由 FC16 整块写** |

工程值 = `k × raw + b`，系数与基准全部放点表，不写死在代码里。

### 从盲探工具导入点表

点表不必手抄：`device-onboard-agent` 盲探一台陌生设备后，会把识别结果导出成
`*.points.json`，直接 POST 进来即可。

```bash
curl -X POST 'http://127.0.0.1:8080/api/points/import?dryRun=true' \
     -H 'Content-Type: application/json' \
     --data-binary @M2-chint-dtsu666.points.json
```

两个项目的字段不是天然对齐的，这里就是**唯一的契约点**：

| 差异 | 处理 |
|---|---|
| agent 有 `endian`，采集侧固定大端 | 只接受 AB / ABCD；BA、BADC、CDAB 一律拒绝并说明原因 |
| agent 有 S32，采集侧没实现 | 拒绝，不静默降级 |
| agent 没有 `qty` | 由类型宽度推：2 字节=1 个寄存器，4 字节=2 个 |
| agent 的 `scale`/`offset` | 映射到 `scale_k`/`offset_b` |

三条防误伤规则：**编码重复不落库**（同一条 JSON 内）、**同功能码下地址区间重叠不落库**、
**与已有点位同名但定义不同时默认拒绝**（要覆盖得显式 `replace=true`）——否则导一张新设备
的点表会顺手把现有点位的地址改掉，采集全乱。

实测（正泰 DTSU666 的 21 个识别点）：**12 个导入成功，9 个被拒**——1 个与已有点位地址重叠、
2 个与现有点位同名（Ua/Ia）等待人工确认、6 个字节序是 BA。重复导入同一份点表，
12 个全部落在「不变」，不产生重复行。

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

IOA 映射：Ua=1、Ia=2、P=3、SOC=4、Breaker1=5，储能站遥测从 6 开始（PcsPset=6 … CellVmin=14）。
**遥调点（SetP/SetQ/Cmd）不上送**——设定值是"我要它做什么"，不是"它现在是多少"，混进遥测会让调度看到自相矛盾的两个功率。

```bash
powershell -NoProfile -ExecutionPolicy Bypass -File tools/iec104_probe.ps1 -Seconds 5
```

预期：`U-frame 0x0B` → `TI=100 COT=7` → 13 个 `TI=13 COT=20` + 1 个 `TI=3 COT=20` → `TI=100 COT=10` → 持续 `COT=3`。

**未实现**（边界）：k/w 窗口流控、时钟同步、遥控/遥调、分段 ASDU、单点遥信。

## 储能 EMS：策略到执行的三层

![EMS 控制台演示](docs/ems-demo.gif)

▶ [完整 42 秒演示（MP4，1 MB）](docs/ems-demo.mp4)

一次录屏里发生的四件事：

| 时间 | 发生什么 |
|---|---|
| 00:00 | 谷段 0.30 元 → 充电 −200 kW，SOC 爬升 |
| 00:13 | 切峰段 1.20 元 → 转放电顶住站内负荷 |
| 00:26 | 注入超温故障字 → 护栏 `REJECTED`，指令不下发 |
| 00:32 | 设备假 ACK（回 ACK 但寄存器不变）→ 回读不一致 → `ROLLED_BACK` 并闭锁 5 秒 |

`/ems.html` 不只是显示，它会真的往 PCS 写遥调值。三层职责严格分开：

| 层 | 代码 | 只负责 | 不负责 |
|---|---|---|---|
| 策略层 | `ems/PeakValleyStrategy` | "现在应该出多少功率" | 能不能发、发没发出去 |
| 控制层 | `control/SetpointGuard` + `ControlChannel` | 能不能发、发完对不对、不对怎么办 | 为什么想发这么多 |
| 执行层 | `collect/ModbusClient` + `sim/ModbusSimulator` | FC16 整块写、设备侧爬坡与保护 | 经济性 |

### 控制层做的四件事

1. **护栏（能不能发）**：链路 STALE 不发、SOC 质量码非 GOOD 不发、PCS 故障字非零闭锁、SOC 到边界拒绝充/放、单次变化超过 150kW 限幅。
   限幅和拒绝是两回事：限幅是"能做，但只做这么多"，拒绝是"不能做"。
2. **整块写（怎么发）**：(有功设定, 无功设定, 运行命令) 用 FC16 一次写进 HR200~202。
   分三次单写会留下"设点已改、命令未到"的中间态，设备可能按旧设点动作。
3. **回读比对（发出去没有）**：写成功只代表帧被 ACK，不代表寄存器真的变了。
   判定标准是"回读值 == 目标值"，不是"写请求没报错"。现场出现过网关吞写、双主站抢写、
   PCS 在故障态忽略设点，设备照样回正常响应。
4. **回滚/闭锁（没生效怎么办）**：重试 3 次仍对不上 → 回滚到全 0（待机）→ 闭锁 5 秒，
   绝不保留一个"可能生效也可能没生效"的设点。每一次结局都进 `control_audit` 表。

### 两层保护，谁优先

设备侧（模拟器）SOC 到 95% 自己把功率降到 0 并置故障字；平台侧护栏看到故障字就闭锁下发。
**设备侧永远优先，平台护栏只是第二道防线**——这不是冗余，两者失效方向不同：
设备保护防电池过充过放，平台护栏防"策略在错误状态下乱下令"。

### 实测（模拟器 200kWh / 250kW，时间加速 60×）

| 场景 | 结果 |
|---|---|
| 谷段强制充电 | `SetP=-200kW`，1 次回读一致，**13ms**；SOC 62% → 92% 后策略自动改待机 |
| 峰段放电 | `SetP=+119kW`（按站内负荷顶），并网点 189kW，1 次回读一致 **7ms** |
| 设备假 ACK（写入被吞） | 重试 3 次后 `ROLLED_BACK`，**396ms** 内识别并回滚到待机 |
| 注入超温故障字 | 护栏 `REJECTED`："PCS 故障字 0x1 非零，闭锁下发"，审计留痕 |
| 拔网线（链路断） | 护栏 `REJECTED`："采集链路断开（STALE），指令不下发" |

> 回读、回滚、闭锁三条路径是**故意造故障**测出来的，不是"正常情况能跑"。

## 压测

```bash
java -jar target/power-collector-0.1.0.jar --stress.points=500 --store.h2-enabled=false
curl http://127.0.0.1:8080/api/metrics
```

优化路径：逐点轮询（240/s）→ 批量读（仍 247/s，瓶颈在写入）→ 多表聚合插入（475/s）→ 倍速压测（615/s，开始超时）。

## 目录结构

```
src/main/java/io/github/deepyc/power/
├── sim/        Modbus TCP 从站（储能站模型：PCS 设点、爬坡、SOC 积分、保护、假 ACK）
├── collect/    Netty 客户端（读 + FC6/FC16 写）、批量采集、质量码、指标
├── control/    护栏校验、下发通道（回读/重试/回滚/闭锁）、指令审计
├── ems/        策略层（峰谷套利 + 需量控制）、调度循环、REST 面
├── taos/       TDengine REST 客户端、建表、多表批量写
├── cache/      Redis 实时值缓存
├── alert/      告警状态机
├── iec104/     IEC 60870-5-104 从站
├── store/      点表 / 历史 / 告警仓库（H2）
└── api/        REST 接口
tools/          IEC104 探测脚本
docs/           简历 bullet 与面试问答稿
static/         index.html（采集大屏）+ ems.html（EMS 控制台）
```

## 已知取舍

- Modbus 解码用 `LengthFieldBasedFrameDecoder(260, 4, 2, 0, 0)`，标准写法；仅当设备 length 不含 unitId 才用 `lengthAdjustment=+1`。
- 关监听端口不会断开已建立的连接，模拟器必须显式关闭活动 socket，否则测不出 STALE。
- TDengine 走 REST（6041），避免 JDBC 驱动版本问题；批量写按点聚合。
- 点表变更后要 `prune` Redis，否则实时接口会返回已删除的测点。
- 调度线程池调成 4：默认单线程时慢速写入会把采集轮询一起拖慢。
- 大屏 ECharts 走 CDN，离线时图表不显示（卡片和告警仍可用）。
- **EMS 是规则型策略，不是优化调度**：峰谷套利 + 需量控制都是阈值/时段规则，没有负荷预测、没有优化求解、没有 AGC/AVC 闭环。这是边界，不是藏着没做。
- 模拟器时间加速 60×（`sim.accel`），否则 200kWh 的站充一次电要演示一小时；真实站不需要这个参数。
- 单站单 PCS，没有多簇功率分配、没有 BMS 簇级接入（只有 SOH / 单体最高最低值三个点）、没有并网点防逆流模型。
- 控制回路 1Hz，`apply()` 会阻塞等回读，所以跑在独立线程上——和采集共用调度线程池时，一次 2 秒的重试会让数据刷新周期性卡顿。
