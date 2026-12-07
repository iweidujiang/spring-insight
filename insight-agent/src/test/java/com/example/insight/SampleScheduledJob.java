package com.example.insight;

/**
 * 测试用定时任务，放在 Agent 包外面，避免被当成监测中心自身任务跳过。
 */
public class SampleScheduledJob {

    public void boom() {
        throw new IllegalStateException("boom");
    }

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
