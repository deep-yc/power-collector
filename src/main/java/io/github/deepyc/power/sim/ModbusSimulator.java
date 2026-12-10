package io.github.deepyc.power.sim;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 最小 Modbus TCP 从站，模拟一台「PCS + 电池簇 + 站内负荷」的储能站。
 *
 * <p>点表约定（与 data.sql 对齐）：
 * <pre>
 * 遥测 HR0=Ua(×10) HR1=Ia(×10) HR2=P(旧演示点) HR3=SOC(%)
 *      HR100=PcsPset(回读) HR101=PcsP(实际) HR102=PcsState HR103=PcsFault
 *      HR104=LoadP HR105=GridP HR106=SOH HR107=CellTmax(×10) HR108=CellVmin
 * 遥调 HR200=SetP(kW, 正放电/负充电) HR201=SetQ(kvar) HR202=Cmd(0待机/1运行)
 * </pre>
 *
 * <p>它不是「寄存器随机数发生器」，而是一个有物理约束的站模型：设点 → 爬坡 → 出力 →
 * SOC 积分 → 到边界设备自己保护。平台侧的护栏和设备侧的保护是两套独立的东西，
 * 这一点在演示"策略要 100kW 但 SOC 到顶时谁说了算"时非常关键。
 *
 * <p>时间加速 {@code sim.accel}（默认 60）：1 秒真实时间相当于 1 分钟站内时间，
 * 否则 200kWh 的站充一次电要演示一小时。
 */
@Component
public class ModbusSimulator {

    private static final Logger log = LoggerFactory.getLogger(ModbusSimulator.class);

    // ---- 遥测区 ----
    public static final int HR_UA = 0;
    public static final int HR_IA = 1;
    public static final int HR_P = 2;
    public static final int HR_SOC = 3;
    public static final int HR_PSET = 100;
    public static final int HR_PCS_P = 101;
    public static final int HR_STATE = 102;
    public static final int HR_FAULT = 103;
    public static final int HR_LOAD = 104;
    public static final int HR_GRID = 105;
    public static final int HR_SOH = 106;
    public static final int HR_TMAX = 107;
    public static final int HR_VMIN = 108;

    // ---- 遥调区 ----
    public static final int HR_SET_P = 200;
    public static final int HR_SET_Q = 201;
    public static final int HR_CMD = 202;
    public static final int WRITABLE_FROM = 200;
    public static final int WRITABLE_TO = 209;

    // ---- 故障字 ----
    public static final int FAULT_OVER_TEMP = 1;   // 电芯超温
    public static final int FAULT_SOC_HIGH = 2;    // 充满，禁止充电
    public static final int FAULT_SOC_LOW = 4;     // 放空，禁止放电
    public static final int FAULT_ESTOP = 8;       // 急停

    private static final int TICK_MS = 500;

    private final int port;
    private final double capacityKwh;
    private final double accel;
    private final double pMaxKw;
    private final double slewKwPerS;

    private final int[] hr = new int[2000];
    private final int[] di = new int[2000];
    private final Random rnd = new Random();
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "sim-conn");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean running;
    private volatile boolean hold;        // 人工置值后暂停刷新，便于演示告警
    private volatile boolean stuckWrite;  // 写入被吞：设备 ACK 了但寄存器没变，用于演示回读校验
    private volatile double soc = 62.0;
    private volatile double pcsP;         // 实际出力 kW，正=放电
    private volatile double loadP = 120;  // 站内负荷 kW
    private volatile int fault;           // 故障字
    private ServerSocket server;

    public ModbusSimulator(@Value("${sim.port:5020}") int port,
                           @Value("${sim.capacity-kwh:200}") double capacityKwh,
                           @Value("${sim.accel:60}") double accel,
                           @Value("${sim.pmax-kw:250}") double pMaxKw,
                           @Value("${sim.slew-kw-per-s:40}") double slewKwPerS) {
        this.port = port;
        this.capacityKwh = capacityKwh;
        this.accel = accel;
        this.pMaxKw = pMaxKw;
        this.slewKwPerS = slewKwPerS;
        hr[HR_SOH] = 98;
        hr[HR_VMIN] = 3320;
        hr[HR_STATE] = 0;
    }

    @PostConstruct
    public void start() throws IOException {
        startServer();
    }

    public synchronized void startServer() throws IOException {
        if (server != null && !server.isClosed()) {
            return;
        }
        running = true;
        server = new ServerSocket(port);
        daemon(this::acceptLoop, "sim-accept");
        daemon(this::updateLoop, "sim-update");
        log.info("Modbus simulator listening on {}", port);
    }

    public synchronized void stopServer() throws IOException {
        running = false;
        if (server != null && !server.isClosed()) {
            server.close();
        }
        // 关键：已建立的连接不会因为监听关闭而断开，必须显式关闭
        for (Socket s : clients) {
            try {
                s.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
        clients.clear();
        log.warn("Modbus simulator stopped (simulated link down)");
    }

    public boolean isRunning() {
        return running && server != null && !server.isClosed();
    }

    /** 人工置寄存器值并冻结刷新（模拟真实越限）。 */
    public void setRegister(int addr, int value) {
        hold = true;
        hr[Math.floorMod(addr, hr.length)] = value;
        log.info("simulator register HR{} set to {} (hold)", addr, value);
    }

    /** 恢复刷新。 */
    public void auto() {
        hold = false;
        log.info("simulator resumed auto update");
    }

    /** 注入故障字，用来验证平台护栏会不会拦住下达的指令。 */
    public void injectFault(int code) {
        fault |= code;
        log.warn("simulator fault injected: 0x{}", Integer.toHexString(code));
    }

    public void clearFault() {
        fault = 0;
        log.info("simulator fault cleared");
    }

    /** 打开后设备「假 ACK」：写入不生效，专门用来测回读校验和回滚。 */
    public void stuckWrite(boolean on) {
        stuckWrite = on;
        log.warn("simulator stuck-write = {}", on);
    }

    private void daemon(Runnable body, String name) {
        Thread t = new Thread(body, name);
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = server.accept();
                clients.add(socket);
                pool.submit(() -> {
                    try {
                        handle(socket);
                    } finally {
                        clients.remove(socket);
                    }
                });
            } catch (IOException e) {
                if (running) {
                    log.warn("accept failed: {}", e.getMessage());
                }
            }
        }
    }

    private void handle(Socket socket) {
        try (socket;
             InputStream in = socket.getInputStream();
             OutputStream out = socket.getOutputStream()) {
            byte[] header = new byte[7];
            while (readFully(in, header)) {
                int length = ((header[4] & 0xFF) << 8) | (header[5] & 0xFF);
                byte[] pdu = new byte[Math.max(0, length - 1)];
                if (!readFully(in, pdu)) {
                    break;
                }
                byte[] resp = handlePdu(pdu);
                if (resp != null) {
                    writeResponse(out, header, resp);
                }
            }
        } catch (IOException ignored) {
            // 客户端断开属正常现象
        }
    }

    private void writeResponse(OutputStream out, byte[] header, byte[] resp) throws IOException {
        int respLen = resp.length + 1; // unitId + PDU
        out.write(header[0]);
        out.write(header[1]);
        out.write(header[2]);
        out.write(header[3]);
        out.write((respLen >> 8) & 0xFF);
        out.write(respLen & 0xFF);
        out.write(header[6]);
        out.write(resp);
        out.flush();
    }

    private byte[] handlePdu(byte[] pdu) {
        int fc = pdu[0] & 0xFF;
        int addr = u16(pdu, 1);
        int qty = u16(pdu, 3);
        return switch (fc) {
            case 3, 4 -> readRegisters(fc, addr, qty);
            case 1, 2 -> readBits(fc, addr, qty);
            case 6 -> writeRegister(pdu, addr);
            case 16 -> writeRegisters(pdu, addr, qty);
            case 5 -> writeCoil(pdu, addr);
            default -> exception(fc, 0x01);
        };
    }

    private byte[] readRegisters(int fc, int addr, int qty) {
        if (qty < 1 || qty > 125) {
            return exception(fc, 0x03);
        }
        byte[] r = new byte[2 + qty * 2];
        r[0] = (byte) fc;
        r[1] = (byte) (qty * 2);
        for (int i = 0; i < qty; i++) {
            int v = hr[(addr + i) % hr.length];
            r[2 + i * 2] = (byte) (v >> 8);
            r[3 + i * 2] = (byte) v;
        }
        return r;
    }

    private byte[] readBits(int fc, int addr, int qty) {
        int bytes = (qty + 7) / 8;
        byte[] r = new byte[2 + bytes];
        r[0] = (byte) fc;
        r[1] = (byte) bytes;
        for (int i = 0; i < qty; i++) {
            if (di[(addr + i) % di.length] != 0) {
                r[2 + i / 8] |= (byte) (1 << (i % 8));
            }
        }
        return r;
    }

    private byte[] writeRegister(byte[] pdu, int addr) {
        if (addr < WRITABLE_FROM || addr > WRITABLE_TO) {
            // 只允许写遥调区，防止误写遥测/配置区
            return exception(6, 0x02);
        }
        if (!stuckWrite) {
            hr[addr] = u16(pdu, 3);
        }
        return new byte[]{6, pdu[1], pdu[2], pdu[3], pdu[4]};
    }

    private byte[] writeRegisters(byte[] pdu, int addr, int qty) {
        if (qty < 1 || qty > 20) {
            return exception(16, 0x03);
        }
        if (addr < WRITABLE_FROM || addr + qty > WRITABLE_TO + 1) {
            return exception(16, 0x02);
        }
        int byteCount = pdu[5] & 0xFF;
        if (byteCount != qty * 2 || pdu.length < 6 + byteCount) {
            return exception(16, 0x03);
        }
        if (!stuckWrite) {
            for (int i = 0; i < qty; i++) {
                hr[addr + i] = u16(pdu, 6 + i * 2);
            }
        }
        // FC16 正常响应：功能码 + 起始地址 + 寄存器数量
        return new byte[]{16, pdu[1], pdu[2], pdu[3], pdu[4]};
    }

    private byte[] writeCoil(byte[] pdu, int addr) {
        di[addr % di.length] = (pdu[2] & 0xFF) == 0xFF ? 1 : 0;
        return new byte[]{5, pdu[1], pdu[2], pdu[3], pdu[4]};
    }

    private static byte[] exception(int fc, int code) {
        return new byte[]{(byte) (fc | 0x80), (byte) code};
    }

    private void updateLoop() {
        while (running) {
            try {
                Thread.sleep(TICK_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (hold) {
                continue;
            }
            tick(TICK_MS / 1000.0);
        }
    }

    /** 一次物理步进：设点 → 爬坡 → 出力 → 保护 → SOC 积分 → 遥测刷新。 */
    private void tick(double dt) {
        int cmd = hr[HR_CMD];
        int setP = (short) hr[HR_SET_P];

        double target = (cmd == 1) ? setP : 0;
        target = Math.max(-pMaxKw, Math.min(pMaxKw, target));

        int nextFault = fault & ~(FAULT_SOC_HIGH | FAULT_SOC_LOW);
        // 设备侧保护：到边界自己停，不等平台下命令——平台护栏只是第二道防线
        if (soc >= 95 && target < 0) {
            target = 0;
            nextFault |= FAULT_SOC_HIGH;
        } else if (soc <= 10 && target > 0) {
            target = 0;
            nextFault |= FAULT_SOC_LOW;
        }
        fault = nextFault;

        double step = slewKwPerS * dt;
        double dp = target - pcsP;
        pcsP += Math.max(-step, Math.min(step, dp));

        // 电量：正=放电，负=充电；充电按 95% 效率折算
        double energyKwh = pcsP * (dt * accel) / 3600.0;
        if (energyKwh >= 0) {
            soc -= energyKwh / capacityKwh * 100;
        } else {
            soc -= energyKwh * 0.95 / capacityKwh * 100;
        }
        soc = Math.max(0, Math.min(100, soc));

        // 站内负荷随机游走（60~260kW）
        loadP += (rnd.nextDouble() - 0.5) * 6;
        loadP = Math.max(60, Math.min(260, loadP));

        int p = (int) Math.round(pcsP);
        hr[HR_PSET] = setP;
        hr[HR_PCS_P] = p & 0xFFFF;
        hr[HR_STATE] = stateOf(p);
        hr[HR_FAULT] = fault;
        hr[HR_LOAD] = (int) Math.round(loadP);
        hr[HR_GRID] = ((int) Math.round(loadP) - p) & 0xFFFF;
        hr[HR_SOC] = (int) Math.round(soc);
        hr[HR_TMAX] = (int) Math.round((26 + Math.abs(pcsP) / 25 + rnd.nextInt(3)) * 10);
        hr[HR_VMIN] = 3320 - (int) Math.round(Math.abs(pcsP) / 50);
        hr[HR_SOH] = (int) Math.round(98 - (95 - Math.min(95, soc)) * 0.01);

        // 旧演示点，保持原语义（README / 大屏仍在用）
        hr[HR_UA] = 2200 + rnd.nextInt(61) - 30;
        hr[HR_IA] = 150 + rnd.nextInt(41) - 20;
        hr[HR_P] = 33000 + rnd.nextInt(4001) - 2000;
        int st = new int[]{0, 1, 2, 2, 2, 3}[rnd.nextInt(6)];
        di[0] = (st >> 1) & 1;
        di[1] = st & 1;
    }

    private int stateOf(int p) {
        if (fault != 0) {
            return 3;
        }
        if (p < -1) {
            return 1;
        }
        if (p > 1) {
            return 2;
        }
        return 0;
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int n = 0;
        while (n < buf.length) {
            int r = in.read(buf, n, buf.length - n);
            if (r < 0) {
                return false;
            }
            n += r;
        }
        return true;
    }

    @PreDestroy
    public void stop() throws IOException {
        stopServer();
        pool.shutdownNow();
    }
}
