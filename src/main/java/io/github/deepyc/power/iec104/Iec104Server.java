package io.github.deepyc.power.iec104;

import io.github.deepyc.power.collect.CollectorService;
import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * IEC 60870-5-104 从站（转发已采集的数据）。
 *
 * 支持：
 *  - APCI：I / S / U 三种帧；STARTDT / STOPDT / TESTFR 握手
 *  - ASDU：C_IC_NA_1(100) 总召唤；M_DP_NA_1(3) 双点遥信；M_ME_NC_1(13) 短浮点遥测
 *  - 总召唤：确认(7) → 全量(20) → 终止(10)
 *  - 突发上送：遥信变位、遥测越死区，COT=3
 */
@Component
public class Iec104Server {

    private static final Logger log = LoggerFactory.getLogger(Iec104Server.class);

    private static final int TI_GI = 100;
    private static final int TI_DP = 3;
    private static final int TI_FLOAT = 13;

    private static final int COT_SPONT = 3;
    private static final int COT_ACT = 6;
    private static final int COT_ACTCON = 7;
    private static final int COT_ACTTERM = 10;
    private static final int COT_INROGEN = 20;

    private static final double DEFAULT_DEADBAND = 0.2;

    private final int port;
    private final boolean enabled;
    private final CollectorService collector;
    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "iec104-conn");
        t.setDaemon(true);
        return t;
    });

    private ServerSocket server;
    private volatile boolean running;

    public Iec104Server(@Value("${iec104.port:2404}") int port,
                        @Value("${iec104.enabled:true}") boolean enabled,
                        CollectorService collector) {
        this.port = port;
        this.enabled = enabled;
        this.collector = collector;
    }

    @PostConstruct
    public void start() throws IOException {
        if (!enabled) {
            return;
        }
        server = new ServerSocket(port);
        running = true;
        Thread t = new Thread(this::acceptLoop, "iec104-accept");
        t.setDaemon(true);
        t.start();
        log.info("IEC104 slave listening on {}", port);
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = server.accept();
                Session session = new Session(socket);
                sessions.add(session);
                pool.submit(() -> {
                    try {
                        session.run();
                    } finally {
                        sessions.remove(session);
                    }
                });
            } catch (IOException e) {
                if (running) {
                    log.warn("iec104 accept failed: {}", e.getMessage());
                }
            }
        }
    }

    /** 每秒把变化的数据突发上送给所有已 STARTDT 的会话。 */
    @Scheduled(fixedDelay = 1000)
    public void publish() {
        if (!running || sessions.isEmpty()) {
            return;
        }
        List<Reading> good = new ArrayList<>();
        for (Reading r : collector.latest()) {
            if (r.quality() == Quality.GOOD) {
                good.add(r);
            }
        }
        for (Session s : sessions) {
            if (s.started) {
                s.publish(good);
            }
        }
    }

    private Map<String, Integer> ioaMap() {
        Map<String, Integer> map = new LinkedHashMap<>();
        int i = 1;
        for (var p : collector.points()) {
            if (p.func() > 4) {
                continue; // 遥调点（设定值）是"我要它做什么"，不是"它现在是多少"，不上送调度
            }
            map.put(p.code(), i++);
        }
        return map;
    }

    @PreDestroy
    public void stop() {
        running = false;
        try {
            if (server != null) {
                server.close();
            }
        } catch (IOException ignored) {
            // ignore
        }
        for (Session s : sessions) {
            s.close();
        }
        pool.shutdownNow();
    }

    private final class Session {
        private final Socket socket;
        private final OutputStream out;
        private final AtomicInteger vs = new AtomicInteger();
        private final AtomicInteger vr = new AtomicInteger();
        private final Map<String, Double> last = new HashMap<>();
        private volatile boolean started;

        Session(Socket socket) throws IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
        }

        void run() {
            try (InputStream in = socket.getInputStream()) {
                byte[] head = new byte[2];
                while (readFully(in, head)) {
                    if ((head[0] & 0xFF) != 0x68) {
                        break;
                    }
                    int len = head[1] & 0xFF;
                    byte[] body = new byte[len];
                    if (!readFully(in, body)) {
                        break;
                    }
                    handle(body);
                }
            } catch (IOException e) {
                log.debug("iec104 session closed: {}", e.getMessage());
            } finally {
                close();
            }
        }

        private void handle(byte[] body) {
            if ((body[0] & 0x01) == 0) {
                // I 帧
                int seq = ((body[1] & 0xFF) << 7) | ((body[0] & 0xFF) >> 1);
                vr.set((seq + 1) & 0x7FFF);
                onAsdu(body);
            } else if ((body[0] & 0x03) == 1) {
                // S 帧：对端确认
                int ack = ((body[3] & 0xFF) << 7) | ((body[2] & 0xFF) >> 1);
                log.debug("iec104 S-frame ack={}", ack);
            } else {
                // U 帧
                int type = body[0] & 0xFF;
                switch (type) {
                    case 0x07 -> {
                        sendU(0x0B);
                        started = true;
                        log.info("iec104 STARTDT ok ({}:{}), session ready",
                                socket.getInetAddress().getHostAddress(), socket.getPort());
                    }
                    case 0x13 -> {
                        sendU(0x23);
                        started = false;
                    }
                    case 0x43 -> sendU(0x83);
                    default -> log.debug("iec104 unknown U frame 0x{}", Integer.toHexString(type));
                }
            }
        }

        private void onAsdu(byte[] b) {
            if (b.length < 13) {
                return;
            }
            int ti = b[4] & 0xFF;
            int cot = b[6] & 0x3F;
            int ioa = (b[10] & 0xFF) | ((b[11] & 0xFF) << 8) | ((b[12] & 0xFF) << 16);

            if (ti == TI_GI && cot == COT_ACT) {
                log.info("iec104 general interrogation received (CA={})", (b[8] & 0xFF) | ((b[9] & 0xFF) << 8));
                sendI(TI_GI, COT_ACTCON, 0, new byte[0]);
                List<Reading> all = new ArrayList<>();
                for (Reading r : collector.latest()) {
                    if (r.quality() == Quality.GOOD) {
                        all.add(r);
                    }
                }
                for (Reading r : all) {
                    sendValue(r, COT_INROGEN);
                }
                sendI(TI_GI, COT_ACTTERM, 0, new byte[0]);
                log.info("iec104 interrogation done: {} points", all.size());
            }
        }

        void publish(List<Reading> readings) {
            Map<String, Integer> ioas = ioaMap();
            for (Reading r : readings) {
                if (!ioas.containsKey(r.code())) {
                    continue;
                }
                Double prev = last.get(r.code());
                boolean changed;
                if ("YX".equals(r.type())) {
                    changed = prev == null || prev != r.val();
                } else {
                    double deadband = deadbandOf(r.code());
                    changed = prev == null || Math.abs(prev - r.val()) >= deadband;
                }
                if (!changed) {
                    continue;
                }
                last.put(r.code(), r.val());
                sendValue(r, COT_SPONT);
            }
        }

        private void sendValue(Reading r, int cot) {
            int ioa = ioaMap().getOrDefault(r.code(), 0);
            if (ioa == 0) {
                return;
            }
            if ("YX".equals(r.type())) {
                int state = (int) Math.round(r.val()) & 0x03;
                sendI(TI_DP, cot, ioa, new byte[]{(byte) state});
            } else {
                byte[] info = new byte[5];
                ByteBuffer.wrap(info).order(ByteOrder.LITTLE_ENDIAN).putFloat((float) r.val());
                info[4] = 0x00; // QDS
                sendI(TI_FLOAT, cot, ioa, info);
            }
        }

        private double deadbandOf(String code) {
            var p = collector.point(code);
            if (p != null && p.deadband() != null) {
                return p.deadband();
            }
            return DEFAULT_DEADBAND;
        }

        private synchronized void sendI(int ti, int cot, int ioa, byte[] info) {
            int asduLen = 6 + 3 + info.length;
            byte[] a = new byte[6 + asduLen];
            a[0] = 0x68;
            a[1] = (byte) (4 + asduLen);   // 长度 = 4 字节控制域 + ASDU

            int vsn = vs.getAndIncrement() & 0x7FFF;
            int vrn = vr.get() & 0x7FFF;
            a[2] = (byte) ((vsn << 1) & 0xFF);
            a[3] = (byte) ((vsn >> 7) & 0xFF);
            a[4] = (byte) ((vrn << 1) & 0xFF);
            a[5] = (byte) ((vrn >> 7) & 0xFF);

            int p = 6;
            a[p++] = (byte) ti;
            a[p++] = 0x01;                     // VSQ：1 个对象，非连续
            a[p++] = (byte) cot;
            a[p++] = 0x00;                     // 源发地址
            a[p++] = 0x01;                     // 公共地址 CA=1
            a[p++] = 0x00;
            a[p++] = (byte) (ioa & 0xFF);      // IOA 三字节，低位在前
            a[p++] = (byte) ((ioa >> 8) & 0xFF);
            a[p++] = (byte) ((ioa >> 16) & 0xFF);
            System.arraycopy(info, 0, a, p, info.length);

            write(a);
        }

        private synchronized void sendU(int type) {
            write(new byte[]{0x68, 0x04, (byte) type, 0x00, 0x00, 0x00});
        }

        private void write(byte[] a) {
            try {
                out.write(a);
                out.flush();
            } catch (IOException e) {
                close();
            }
        }

        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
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
}
