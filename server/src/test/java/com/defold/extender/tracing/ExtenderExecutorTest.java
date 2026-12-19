package com.defold.extender.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.support.DefaultLifecycleProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import com.defold.extender.metrics.MetricsWriter;
import com.defold.extender.progress.BuildProgressService;
import com.defold.extender.remote.RemoteEngineBuilder;
import com.defold.extender.remote.RemoteInstanceConfig;
import com.defold.extender.remote.RemoteInstanceController;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import io.micrometer.tracing.test.simple.SimpleTracer;

public class ExtenderExecutorTest {

    @TempDir
    Path tmpDir;

    // extenderTaskExecutor also runs every @Scheduled job, so a build that only waits must not be on it.
    @Test
    @Timeout(60)
    public void buildsWaitingForTheirInstanceLeaveTheTaskExecutorFree() throws Exception {
        Path upload = Files.createDirectories(tmpDir.resolve("job").resolve("upload"));
        int waitingBuilds = 2;
        CountDownLatch waiting = new CountDownLatch(waitingBuilds);
        RemoteInstanceController controller = mock(RemoteInstanceController.class);
        doAnswer(invocation -> {
            waiting.countDown();
            new CountDownLatch(1).await();
            return null;
        }).when(controller).touchInstance(anyString());

        new ApplicationContextRunner()
            .withPropertyValues("extender.tasks.executor.pool-size=1", "extender.job-result.location=" + tmpDir.resolve("results"))
            .withUserConfiguration(ExtenderExecutor.class)
            .withBean("lifecycleProcessor", DefaultLifecycleProcessor.class, () -> {
                DefaultLifecycleProcessor processor = new DefaultLifecycleProcessor();
                processor.setTimeoutPerShutdownPhase(500);
                return processor;
            })
            .withBean(RemoteInstanceController.class, () -> controller)
            .withBean(BuildProgressService.class, () -> new BuildProgressService(false, 1000, 16, 4, 1000))
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(Tracer.class, SimpleTracer::new)
            .withBean(Propagator.class, () -> Propagator.NOOP)
            .withBean(RemoteEngineBuilder.class)
            .run(context -> {
                RemoteEngineBuilder builder = context.getBean(RemoteEngineBuilder.class);
                for (int i = 0; i < waitingBuilds; i++) {
                    builder.buildAsync(new RemoteInstanceConfig("http://localhost:1", "linux-latest", false), upload.toFile(),
                        "x86_64-linux", "sdk", tmpDir.resolve("job").toFile(), new MetricsWriter(new SimpleMeterRegistry()));
                }
                assertThat(waiting.await(10, TimeUnit.SECONDS)).as("all builds wait at the same time").isTrue();
                assertThat(context.getBean(ThreadPoolTaskScheduler.class).submit(() -> "ran").get(10, TimeUnit.SECONDS))
                    .isEqualTo("ran");
            });

        // The context is closed: the interrupted build reported its failure before close() returned.
        assertThat(tmpDir.resolve("results").resolve("job").resolve("error.txt")).content().contains("shutting down");
    }

    @Test
    @Timeout(60)
    public void waitingBuildsCanFinishDuringShutdown() {
        AtomicBoolean finished = new AtomicBoolean();
        AtomicReference<Executor> executor = new AtomicReference<>();
        new ApplicationContextRunner()
            .withPropertyValues("extender.tasks.executor.pool-size=1")
            .withUserConfiguration(ExtenderExecutor.class)
            .run(context -> {
                executor.set(context.getBean("remoteBuildWaitExecutor", Executor.class));
                executor.get().execute(() -> {
                    try {
                        Thread.sleep(1_000);
                        finished.set(true);
                    } catch (InterruptedException e) {
                        // not finished
                    }
                });
            });
        assertThat(finished).isTrue();
        assertThatThrownBy(() -> executor.get().execute(() -> { })).isInstanceOf(RejectedExecutionException.class);
    }

    // Spring's test framework pauses and restarts cached contexts.
    @Test
    @Timeout(60)
    public void waitExecutorCanBeRestarted() throws Exception {
        ExtenderExecutor.RemoteBuildWaitExecutor executor = new ExtenderExecutor.RemoteBuildWaitExecutor();
        executor.start();
        executor.stop();
        executor.start();
        CountDownLatch ran = new CountDownLatch(1);
        executor.execute(ran::countDown);
        assertThat(ran.await(10, TimeUnit.SECONDS)).isTrue();
        executor.destroy();
    }

    @Test
    @Timeout(60)
    public void restartInterruptsBuildsThatAreStillWaiting() throws Exception {
        ExtenderExecutor.RemoteBuildWaitExecutor executor = new ExtenderExecutor.RemoteBuildWaitExecutor();
        executor.start();
        CountDownLatch interrupted = new CountDownLatch(1);
        executor.execute(() -> {
            try {
                Thread.sleep(Duration.ofMinutes(5));
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        });
        executor.stop();
        executor.start();
        assertThat(interrupted.await(10, TimeUnit.SECONDS)).isTrue();
        executor.destroy();
    }

    @Test
    @Timeout(60)
    public void waitExecutorGivesInterruptedBuildsTimeToReport() throws Exception {
        ExtenderExecutor.RemoteBuildWaitExecutor executor = new ExtenderExecutor.RemoteBuildWaitExecutor();
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicBoolean reported = new AtomicBoolean();
        executor.execute(() -> {
            try {
                waiting.countDown();
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
                reported.set(true);
            }
        });
        waiting.await();
        executor.destroy();
        assertThat(reported).isTrue();
    }
}
