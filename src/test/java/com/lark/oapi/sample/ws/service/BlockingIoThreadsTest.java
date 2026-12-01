package com.lark.oapi.sample.ws.service;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 长驻阻塞 IO 线程原语单测（12-01-io）。
 * 事故回放：常驻子进程管道读线程曾是虚拟线程，JDK21 在 Windows 管道原生阻塞上
 * 永久钉死 FJP 载体——11 会话×(reader+stderr)=22 载体耗尽，虚拟调度器饿死，
 * 飞书消息"派发处理线程"后 msg- 线程栈为空永不执行（机器人全聋，12-01 线程转储实锤）。
 * 本测试把"平台线程+守护"这两个救命属性钉死。
 */
class BlockingIoThreadsTest {

    @Test
    void startReturnsPlatformDaemonNamedThread() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread t = BlockingIoThreads.start("bio-regression", () -> {
            started.countDown();
            try { release.await(); } catch (InterruptedException ignored) {}
        });
        assertTrue(started.await(3, TimeUnit.SECONDS), "任务应立即开跑，不得排队等调度");
        assertFalse(t.isVirtual(),
                "长驻管道读必须是平台线程：虚拟线程阻塞 Windows 子进程管道会永久钉死载体（12-01 事故签名）");
        assertTrue(t.isDaemon(), "必须显式守护线程：ofPlatform 默认非守护，缺了会挡 JVM 退出");
        assertEquals("bio-regression", t.getName());
        release.countDown();
    }
}
