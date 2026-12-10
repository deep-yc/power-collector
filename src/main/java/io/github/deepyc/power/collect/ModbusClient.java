package io.github.deepyc.power.collect;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Modbus TCP 客户端：transaction id 匹配请求、断线指数退避重连。
 */
@Component
public class ModbusClient {

    public record Resp(int fc, byte[] data) {
    }

    private static final Logger log = LoggerFactory.getLogger(ModbusClient.class);

    private final String host;
    private final int port;
    private final Map<Integer, CompletableFuture<Resp>> pending = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();
    private final ScheduledExecutorService reconnector = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "modbus-reconnect");
        t.setDaemon(true);
        return t;
    });

    private EventLoopGroup group;
    private volatile Channel channel;
    private volatile long backoffMs = 1000;

    public ModbusClient(@Value("${modbus.host:127.0.0.1}") String host,
                        @Value("${modbus.port:5020}") int port) {
        this.host = host;
        this.port = port;
    }

    @PostConstruct
    public void init() {
        group = new NioEventLoopGroup(1);
        connect();
    }

    public boolean isConnected() {
        Channel c = channel;
        return c != null && c.isActive();
    }

    private void connect() {
        Bootstrap bootstrap = new Bootstrap()
                .group(group)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 3000)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        // MBAP length 位于 offset 4、占 2 字节，含 unitId + PDU
                        ch.pipeline().addLast(new LengthFieldBasedFrameDecoder(260, 4, 2, 0, 0));
                        ch.pipeline().addLast(new Handler());
                    }
                });

        bootstrap.connect(host, port).addListener((ChannelFutureListener) f -> {
            if (f.isSuccess()) {
                channel = f.channel();
                backoffMs = 1000;
                log.info("modbus connected to {}:{}", host, port);
            } else {
                scheduleReconnect("connect failed: " + f.cause());
            }
        });
    }

    private void scheduleReconnect(String why) {
        long delay = backoffMs;
        backoffMs = Math.min(backoffMs * 2, 30_000);
        log.warn("modbus reconnect in {} ms ({})", delay, why);
        reconnector.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
    }

    public CompletableFuture<Resp> read(int fc, int addr, int qty) {
        ByteBuf buf = allocPdu(5);
        buf.writeByte(fc);
        buf.writeShort(addr);
        buf.writeShort(qty);
        return send(buf);
    }

    /**
     * 写单个保持寄存器（FC6）。只有下发通道会调用，采集链路永远只会调 read。
     */
    public CompletableFuture<Resp> writeSingle(int addr, int value) {
        ByteBuf buf = allocPdu(5);
        buf.writeByte(6);
        buf.writeShort(addr);
        buf.writeShort(value & 0xFFFF);
        return send(buf);
    }

    /**
     * 写多个保持寄存器（FC16）。PCS 的 (有功设定, 无功设定, 运行命令) 必须一次写进去：
     * 分三次单写会在中间态留下「设点已改、命令未到」的窗口，设备可能按旧设点动作。
     */
    public CompletableFuture<Resp> writeMultiple(int addr, int[] values) {
        ByteBuf buf = allocPdu(6 + values.length * 2);
        buf.writeByte(16);
        buf.writeShort(addr);
        buf.writeShort(values.length);
        buf.writeByte(values.length * 2);
        for (int v : values) {
            buf.writeShort(v & 0xFFFF);
        }
        return send(buf);
    }

    private ByteBuf allocPdu(int pduLen) {
        Channel ch = channel;
        if (ch == null) {
            throw new IllegalStateException("not connected");
        }
        ByteBuf buf = ch.alloc().buffer(pduLen + 7);
        buf.writeShort(0);          // transaction id，send 里回填
        buf.writeShort(0);          // protocol id
        buf.writeShort(pduLen + 1); // length = unitId + PDU
        buf.writeByte(1);           // unit id
        return buf;
    }

    private CompletableFuture<Resp> send(ByteBuf buf) {
        Channel ch = channel;
        if (ch == null || !ch.isActive()) {
            return CompletableFuture.failedFuture(new IOException("not connected"));
        }
        int tid = seq.incrementAndGet() & 0xFFFF;
        buf.setShort(0, tid);
        CompletableFuture<Resp> future = new CompletableFuture<>();
        pending.put(tid, future);
        ch.writeAndFlush(buf).addListener(f -> {
            if (!f.isSuccess()) {
                pending.remove(tid);
                future.completeExceptionally(f.cause());
            }
        });
        return future.orTimeout(800, TimeUnit.MILLISECONDS)
                .whenComplete((r, e) -> pending.remove(tid));
    }

    private final class Handler extends SimpleChannelInboundHandler<ByteBuf> {

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf in) {
            if (in.readableBytes() < 8) {
                return;
            }
            int tid = in.readUnsignedShort();
            in.readUnsignedShort(); // protocol id
            in.readUnsignedShort(); // length
            in.readByte();          // unit id
            int fc = in.readUnsignedByte();

            CompletableFuture<Resp> future = pending.remove(tid);
            if (future == null) {
                return;
            }
            if ((fc & 0x80) != 0) {
                int ex = in.readUnsignedByte();
                future.completeExceptionally(new IOException("modbus exception " + ex));
                return;
            }
            // 写类响应（FC5/6/15/16）回的是 addr+qty/value，没有 byteCount 字段
            if (fc == 5 || fc == 6 || fc == 15 || fc == 16) {
                byte[] rest = new byte[in.readableBytes()];
                in.readBytes(rest);
                future.complete(new Resp(fc, rest));
                return;
            }
            int byteCount = in.readUnsignedByte();
            byte[] data = new byte[byteCount];
            in.readBytes(data);
            future.complete(new Resp(fc, data));
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            channel = null;
            scheduleReconnect("channel inactive");
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    @PreDestroy
    public void shutdown() {
        if (channel != null) {
            channel.close();
        }
        if (group != null) {
            group.shutdownGracefully();
        }
        reconnector.shutdownNow();
    }
}
