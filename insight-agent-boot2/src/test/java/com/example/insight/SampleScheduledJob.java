package com.example.insight;

/**
 * 测试用定时任务，放在 Agent 包外面，避免被当成监测中心自身任务跳过。
 *
 * @author 苏渡苇
 * @since 2026-12-09
 */
public class SampleScheduledJob {

    /**
     * 故意失败，用来验证错误任务仍会上报。
     */
    public void boom() {
        throw new IllegalStateException("boom");
    }

    /**
     * 成功任务。
     */
    public void ok() {
    }

    /**
     * 独立的 {@link Runnable}，类名不在 Agent 包内，调度器代理测试用。
     */
    public static class ThrowingTask implements Runnable {
        @Override
        public void run() {
            throw new IllegalStateException("pool");
        }
    }
}
