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
 * 最小 Modbus TCP 从站，仅用于开发验证：HR 区遥测 + DI 区双点遥信。
 * 点表约定：HR0=Ua(×10) HR1=Ia(×10) HR2=P(W) HR3=SOC(%) ; DI0/DI1=双点遥信。
 * 可通过 /api/sim/stop 与 /api/sim/start 模拟"拔网线/插回"。
 */
@Component
public class ModbusSimulator {

    private static final Logger log = LoggerFactory.getLogger(ModbusSimulator.class);

    private final int port;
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
    private volatile boolean hold;   // 人工置值后暂停随机刷新，便于演示告警
    private ServerSocket server;

    public ModbusSimulator(@Value("${sim.port:5020}") int port) {
        this.port = port;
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

    /** 人工置寄存器值并冻结随机刷新（模拟真实越限）。 */
    public void setRegister(int addr, int value) {
        hold = true;
        hr[Math.floorMod(addr, hr.length)] = value;
        log.info("simulator register HR{} set to {} (hold)", addr, value);
    }

    /** 恢复随机刷新。 */
    public void auto() {
        hold = false;
        log.info("simulator resumed auto update");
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
            case 6 -> writeRegister(pdu, addr, qty);
            case 5 -> writeCoil(pdu, addr);
            default -> new byte[]{(byte) (fc | 0x80), 0x01};
        };
    }

    private byte[] readRegisters(int fc, int addr, int qty) {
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

    private byte[] writeRegister(byte[] pdu, int addr, int value) {
        hr[addr % hr.length] = value;
        return new byte[]{6, pdu[1], pdu[2], pdu[3], pdu[4]};
    }

    private byte[] writeCoil(byte[] pdu, int addr) {
        di[addr % di.length] = (pdu[2] & 0xFF) == 0xFF ? 1 : 0;
        return new byte[]{5, pdu[1], pdu[2], pdu[3], pdu[4]};
    }

    private void updateLoop() {
        while (running) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
            if (hold) {
                continue;
            }
            // 0..999 全部刷新，压测时每个测点都有变化
            for (int i = 0; i < 1000; i++) {
                hr[i] = 2200 + rnd.nextInt(61) - 30;
            }
            hr[0] = 2200 + rnd.nextInt(61) - 30;      // Ua ×10
            hr[1] = 150 + rnd.nextInt(41) - 20;       // Ia ×10
            hr[2] = 33000 + rnd.nextInt(4001) - 2000; // P
            hr[3] = 60 + rnd.nextInt(11) - 5;         // SOC
            int state = new int[]{0, 1, 2, 2, 2, 3}[rnd.nextInt(6)];
            di[0] = (state >> 1) & 1;
            di[1] = state & 1;
        }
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
