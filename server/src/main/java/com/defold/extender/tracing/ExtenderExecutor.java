package com.defold.extender.tracing;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextScheduledExecutorService;
import io.micrometer.context.ContextSnapshotFactory;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
class ExtenderExecutor {
    private static final ContextSnapshotFactory SNAPSHOT_FACTORY = ContextSnapshotFactory.builder().build();

    @Value("${extender.tasks.executor.pool-size:35}")
    private int executorPoolSize;

    @Value("${spring.threads.virtual.enabled:false}")
    private boolean isVirtualThreadsEnabled;

    @Configuration(proxyBeanMethods = false)
    @EnableAsync
    static class AsyncConfig implements AsyncConfigurer, WebMvcConfigurer {

        @Value("${spring.threads.virtual.enabled:false}")
        private boolean isVirtualThreadsEnabled;
    
        @Override
        public Executor getAsyncExecutor() {
            ThreadFactory factory = isVirtualThreadsEnabled ? Thread.ofVirtual().factory() : Executors.defaultThreadFactory();
            return ContextExecutorService.wrap(Executors.newCachedThreadPool(factory), SNAPSHOT_FACTORY);
        }

        @Override
        public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
            SimpleAsyncTaskExecutor exec = new SimpleAsyncTaskExecutor(r -> new Thread(SNAPSHOT_FACTORY.captureAll().wrap(r)));
            configurer.setTaskExecutor(exec);
        }
    }


    /**
     * NAME OF THE BEAN IS IMPORTANT!
     * <p>
     * We need to wrap this for @Async related things to propagate the context.
     *
     * @see EnableAsync
     */
    // [Observability] instrumenting executors
    @Bean(name = "extenderTaskExecutor", destroyMethod = "shutdown")
    ThreadPoolTaskScheduler threadPoolTaskScheduler() {
        ThreadPoolTaskScheduler threadPoolTaskScheduler = new ThreadPoolTaskScheduler() {
            @Override
            protected ExecutorService initializeExecutor(ThreadFactory threadFactory, RejectedExecutionHandler rejectedExecutionHandler) {
                ExecutorService executorService = super.initializeExecutor(threadFactory, rejectedExecutionHandler);
                return ContextExecutorService.wrap(executorService, SNAPSHOT_FACTORY);
            }


                @Override
                public ScheduledExecutorService getScheduledExecutor() throws IllegalStateException {
                    return ContextScheduledExecutorService.wrap(super.getScheduledExecutor(), SNAPSHOT_FACTORY);
                }
        };
        threadPoolTaskScheduler.setPoolSize(executorPoolSize);
        if (isVirtualThreadsEnabled) {
            threadPoolTaskScheduler.setThreadFactory(Thread.ofVirtual().factory());
        }
        threadPoolTaskScheduler.initialize();
        return threadPoolTaskScheduler;
    }

    /**
     * For remote builds that wait for their instance to wake up. Not limited by
     * extender.tasks.executor.pool-size: a wait can take minutes and must not hold up other builds.
     */
    @Bean(name = "remoteBuildWaitExecutor")
    RemoteBuildWaitExecutor remoteBuildWaitExecutor() {
        return new RemoteBuildWaitExecutor();
    }

    /**
     * Stops in the phase of extenderTaskExecutor: builds whose instance wakes up can still finish within
     * the phase timeout, like the ones that have a thread of that executor already.
     */
    static class RemoteBuildWaitExecutor implements Executor, SmartLifecycle, DisposableBean {
        private volatile ExecutorService threads = newThreads();
        private volatile boolean running;

        private static ExecutorService newThreads() {
            return ContextExecutorService.wrap(Executors.newVirtualThreadPerTaskExecutor(), SNAPSHOT_FACTORY);
        }

        @Override
        public int getPhase() {
            return ThreadPoolTaskScheduler.DEFAULT_PHASE;
        }

        @Override
        public void start() {
            if (threads.isShutdown()) {
                threads.shutdownNow(); // builds that outlived the phase timeout, destroy() won't reach them
                threads = newThreads();
            }
            running = true;
        }

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public void stop() {
            running = false;
            threads.shutdown();
        }

        @Override
        public void stop(Runnable callback) {
            stop();
            ExecutorService stopped = threads;
            Thread.startVirtualThread(() -> {
                stopped.close();
                callback.run();
            });
        }

        @Override
        public void execute(Runnable task) {
            threads.execute(task);
        }

        // Interrupts the waiting builds and gives them some time to report the failure.
        @Override
        public void destroy() throws InterruptedException {
            threads.shutdownNow();
            threads.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}