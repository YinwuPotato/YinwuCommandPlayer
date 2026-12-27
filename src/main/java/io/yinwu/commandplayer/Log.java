package io.yinwu.commandplayer;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 日志入口（静态，方便 {@link FakePlayer} / {@link FakeConnection} 直接用）。
 *
 * <p><b>原则：不吞异常。</b> 区域线程里的异常要么让 Canvas 的 {@code guardEntityTick} 记录，
 * 要么只做"限流"（避免每 tick 刷屏），但必须打出完整堆栈 —— 绝不能像 Carpet 那样
 * {@code catch (NullPointerException ignored)}。
 */
final class Log {

    static Logger LOGGER = Logger.getLogger("YinwuCommandPlayer");
    static boolean DEBUG = false;

    private static final String P = "[YinwuCommandPlayer] ";

    private Log() {
    }

    static void info(String msg) {
        LOGGER.info(P + msg);
    }

    static void warn(String msg) {
        LOGGER.warning(P + msg);
    }

    static void debug(String msg) {
        if (DEBUG) {
            LOGGER.info(P + "[debug] " + msg);
        }
    }

    /** 打印异常全栈。 */
    static void stack(String msg, Throwable t) {
        LOGGER.log(Level.SEVERE, P + msg, t);
    }
}
