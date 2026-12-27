package io.yinwu.commandplayer;

import io.netty.channel.ChannelFutureListener;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;

import java.lang.reflect.Field;

/**
 * 假连接 —— Carpet {@code FakeClientConnection} 的插件侧等价物（已按 Canvas 26.3 适配）。
 *
 * <ul>
 *   <li>所有出站发送一律丢弃（假人没有真 socket）</li>
 *   <li>反射往 {@code Connection.channel} 塞一个 {@link EmbeddedChannel}，让 {@code isConnected()} 为真
 *       （Carpet 注释：末影珍珠传送依赖"连接是通的"）</li>
 *   <li>它**不在** netty 连接表里 → {@code ServerGamePacketListenerImpl.tick()} 永不被调用：
 *       既不会被 keepalive/idle 踢掉，也意味着 {@code player.doTick()} 必须我们自己调
 *       （见 {@link FakePlayer#tick()}）</li>
 * </ul>
 */
public final class FakeConnection extends Connection {

    public FakeConnection(PacketFlow flow) {
        super(flow);
        injectChannel();
    }

    /** 注入的假 channel：移除假人时会被关掉（Folia 关服要等每个在线玩家的 channel 关闭）。 */
    private io.netty.channel.Channel injectedChannel;

    private void injectChannel() {
        try {
            Field channel = Connection.class.getDeclaredField("channel");
            channel.setAccessible(true);
            EmbeddedChannel embedded = new EmbeddedChannel();
            channel.set(this, embedded);
            this.injectedChannel = embedded;
            Log.debug("假连接已注入 EmbeddedChannel（isConnected=" + isConnected() + "）");
        } catch (Throwable t) {
            Log.stack("假连接注入 EmbeddedChannel 失败（isConnected 可能为 false，末影珍珠/传送会受影响）", t);
        }
    }

    /**
     * 把 packetListener 补回连接上。
     *
     * <p>为什么必须做：假断线（{@code onDisconnect}）会把 {@code Connection.packetListener} 清空，
     * 而 Folia 的 {@code RegionizedWorldData.cleanUpConnection()} 会读 {@code connection.getPlayer()}
     * （由 packetListener 推导）且**没有空判断** → 下一 tick 直接 NPE 崩服。补回去后清理能正常走完。
     */
    public void restoreListener(net.minecraft.network.PacketListener listener) {
        try {
            Field field = Connection.class.getDeclaredField("packetListener");
            field.setAccessible(true);
            field.set(this, listener);
        } catch (Throwable t) {
            Log.debug("恢复假连接的 packetListener 失败（忽略）：" + t);
        }
    }
    /**
     * 关掉假 channel。
     *
     * <p>为什么必须做：Folia 关服时会遍历玩家、等每个 {@code connection.channel} 的 closeFuture
     * （EmbeddedChannel 永远不关）→ 白等 20 秒并打印
     * "Players did not all get removed within 20 seconds"。移除假人时关掉它就能跳过这段等待。
     */
    public void closeChannel() {
        try {
            if (this.injectedChannel != null && this.injectedChannel.isOpen()) {
                this.injectedChannel.close();
                Log.debug("假连接的 channel 已关闭");
            }
        } catch (Throwable t) {
            Log.debug("关闭假连接 channel 失败（忽略）：" + t);
        }
    }
    @Override
    public void send(Packet<?> packet) {
        // 丢弃
    }

    @Override
    public void send(Packet<?> packet, ChannelFutureListener listener) {
        // 丢弃
    }

    @Override
    public void send(Packet<?> packet, ChannelFutureListener listener, boolean flush) {
        // 丢弃
    }

    @Override
    public void setReadOnly() {
        // 保持可写状态（原版建连后置只读，假人不需要）
    }

    @Override
    public void handleDisconnection() {
        // 不触发任何断线处理
    }

    @Override
    public void setListenerForServerboundHandshake(PacketListener listener) {
        // 无握手
    }

    @Override
    public <T extends PacketListener> void setupInboundProtocol(ProtocolInfo<T> protocolInfo, T packetListener) {
        // 无入站协议
    }
}
