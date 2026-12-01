package com.propertypilot.application.service.impl;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/** Keeps production scheduler beans available while preventing background work in Testcontainers contexts. */
@TestConfiguration(proxyBeanMethods = false)
class DisableScheduledJobsTestConfiguration implements SchedulingConfigurer {

    private static final TaskScheduler DISABLED_TASK_SCHEDULER = new TaskScheduler() {
        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            return cancelledFuture();
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
            return cancelledFuture();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            return cancelledFuture();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            return cancelledFuture();
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            return cancelledFuture();
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            return cancelledFuture();
        }
    };

    @Override
    public void configureTasks(ScheduledTaskRegistrar taskRegistrar) {
        taskRegistrar.setTaskScheduler(DISABLED_TASK_SCHEDULER);
    }

    private static ScheduledFuture<?> cancelledFuture() {
        return new ScheduledFuture<>() {
            @Override
            public long getDelay(TimeUnit unit) {
                return unit.convert(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
            }

            @Override
            public int compareTo(Delayed other) {
                return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }

            @Override
            public boolean isCancelled() {
                return true;
            }

            @Override
            public boolean isDone() {
                return true;
            }

            @Override
            public Object get() throws InterruptedException, ExecutionException {
                throw new CancellationException("Scheduled execution is disabled in integration tests");
            }

            @Override
            public Object get(long timeout, TimeUnit unit)
                    throws InterruptedException, ExecutionException, TimeoutException {
                throw new CancellationException("Scheduled execution is disabled in integration tests");
            }
        };
    }
}
