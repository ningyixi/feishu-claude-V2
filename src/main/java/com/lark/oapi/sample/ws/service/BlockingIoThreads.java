package com.lark.oapi.sample.ws.service;

/**
 * 长驻阻塞 IO 线程原语（12-01-io）。
 *
 * <p>专用于<strong>生命周期与子进程/PTY 等长</strong>的管道读循环。必须平台线程：
 * JDK21 虚拟线程在 Windows 子进程管道上做原生阻塞读（FileInputStream 型管道）会
 * <strong>永久钉死 ForkJoinPool 载体线程</strong>——不归还、不补偿。事故实锤（2026-12-01）：
 * 11 个常驻 Claude 会话 ×（reader + stderr）= 22 个载体全部挂死，虚拟调度器饿死，
 * 之后所有 Thread.ofVirtual() 派发的任务（msg-、card- 等）线程对象存在但栈为空、
 * 永不执行 → 飞书机器人收得到消息但全网静默。
 *
 * <p>短任务（HTTP/Socket/JDBC 等 JDK21 虚拟线程兼容 IO）继续用
 * {@code Thread.ofVirtual()}，本原语不搞一刀切。
 */
public final class BlockingIoThreads {

    private BlockingIoThreads() {}

    /**
     * 平台 + 显式守护线程。ofPlatform 默认<strong>非守护</strong>（虚拟线程默认守护是隐性
     * 福利，换模型必须显式补上，否则残留读线程会挡 JVM 退出）。
     */
    public static Thread start(String name, Runnable body) {
        return Thread.ofPlatform().daemon(true).name(name).start(body);
    }
}
