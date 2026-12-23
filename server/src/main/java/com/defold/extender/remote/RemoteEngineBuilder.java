package com.defold.extender.remote;

import com.defold.extender.BuilderConstants;
import com.defold.extender.ExtenderConst;
import com.defold.extender.ExtenderException;
import com.defold.extender.ExtenderUtil;
import com.defold.extender.metrics.MetricsWriter;
import com.defold.extender.progress.BuildProgressService;
import com.defold.extender.progress.BuildStage;
import com.defold.extender.progress.ProgressReporter;
import com.defold.extender.services.DataCacheService;
import com.defold.extender.tracing.ExtenderTracerInterceptor;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

import com.defold.extender.Timer;
import com.defold.extender.log.Markers;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.http.HttpEntity;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpStatus;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.config.SocketConfig;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.protocol.HttpClientContext;
import org.apache.http.client.utils.URIUtils;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.mime.MultipartEntityBuilder;
import org.apache.http.entity.mime.content.FileBody;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.impl.client.DefaultHttpRequestRetryHandler;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.protocol.HttpContext;
import org.apache.http.util.EntityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.nio.charset.Charset;

@Service
public class RemoteEngineBuilder {

    private static final Logger LOGGER = LoggerFactory.getLogger(RemoteEngineBuilder.class);
    private static final String RECONNECT_METRIC_ID = "extender.service.remoteBuilder.reconnect";
    private static final int MAX_ERROR_BODY_LENGTH = 200;
    private static final int MAX_WAKE_ATTEMPTS = 3;

    private RemoteInstanceController instanceService;
    private BuildProgressService buildProgressService;
    private final Executor buildExecutor;
    // Builds that the stopping executor rejects run on their wait threads, but keep to the same limit.
    private final Semaphore buildSlots;
    long queuedKeepAlivePeriod = 60_000;
    private final MeterRegistry meterRegistry;
    private File jobResultLocation;
    private long buildSleepTimeout;
    private long buildResultWaitTimeout;
    private int resultDownloadRetries;
    private long resultDownloadRetryDelay;
    private boolean keepJobDirectory = false;
    protected final CloseableHttpClient httpClient;

    public RemoteEngineBuilder(Optional<RemoteInstanceController> instanceService,
                            BuildProgressService buildProgressService,
                            @Qualifier("extenderTaskExecutor") Executor buildExecutor,
                            @Value("${extender.tasks.executor.pool-size:35}") int poolSize,
                            @Value("${extender.job-result.location}") String jobResultLocation,
                            @Value("${extender.remote-builder.build-sleep-timeout:5000}") long buildSleepTimeout,
                            @Value("${extender.remote-builder.build-result-wait-timeout:1200000}") long buildResultWaitTimeout,
                            @Value("${extender.remote-builder.connect-timeout:30000}") int connectTimeout,
                            @Value("${extender.remote-builder.connection-request-timeout:30000}") int connectionRequestTimeout,
                            @Value("${extender.remote-builder.socket-timeout:120000}") int socketTimeout,
                            @Value("${extender.remote-builder.max-connections:${extender.tasks.executor.pool-size:35}}") int maxConnections,
                            @Value("${extender.remote-builder.result-download-retries:3}") int resultDownloadRetries,
                            @Value("${extender.remote-builder.result-download-retry-delay:5000}") long resultDownloadRetryDelay,
                            @Autowired MeterRegistry meterRegistry,
                            @Autowired Tracer tracer,
                            @Autowired Propagator propogator) {
        instanceService.ifPresent(val -> { LOGGER.info("Instance client is initialized"); this.instanceService = val; });
        this.buildProgressService = buildProgressService;
        this.buildExecutor = buildExecutor;
        this.buildSlots = new Semaphore(poolSize);
        this.meterRegistry = meterRegistry;
        this.buildSleepTimeout = buildSleepTimeout;
        this.buildResultWaitTimeout = buildResultWaitTimeout;
        this.resultDownloadRetries = resultDownloadRetries;
        this.resultDownloadRetryDelay = resultDownloadRetryDelay;
        this.jobResultLocation = new File(jobResultLocation);
        this.keepJobDirectory = System.getenv("DM_DEBUG_KEEP_JOB_FOLDER") != null || System.getenv("DM_DEBUG_JOB_FOLDER") != null;

        RequestConfig requestConfig = RequestConfig.custom()
            .setConnectTimeout(connectTimeout)
            .setConnectionRequestTimeout(connectionRequestTimeout)
            .setSocketTimeout(socketTimeout)
            .build();

        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();
        connectionManager.setMaxTotal(maxConnections);
        connectionManager.setDefaultMaxPerRoute(maxConnections);
        // detect connections half-closed by flaky networks instead of failing the next request on them
        connectionManager.setValidateAfterInactivity(5000);
        connectionManager.setDefaultSocketConfig(SocketConfig.custom().setSoKeepAlive(true).build());

        this.httpClient  = HttpClientBuilder
            .create()
            .setConnectionManager(connectionManager)
            .setDefaultRequestConfig(requestConfig)
            .evictExpiredConnections()
            .evictIdleConnections(60, TimeUnit.SECONDS)
            .setRetryHandler(this::shouldRetryRequest)
            .addInterceptorLast(new ExtenderTracerInterceptor(tracer, propogator))
            .build();
    }

    // Same retry policy as the client default, but every granted retry runs on a fresh
    // connection, so count it as a reconnect to make per-builder network flakiness visible.
    private boolean shouldRetryRequest(IOException exception, int executionCount, HttpContext context) {
        if (!DefaultHttpRequestRetryHandler.INSTANCE.retryRequest(exception, executionCount, context)) {
            return false;
        }
        HttpClientContext clientContext = HttpClientContext.adapt(context);
        countReconnect(clientContext.getTargetHost(), requestOperation(clientContext.getRequest()));
        return true;
    }

    private void countReconnect(HttpHost builderHost, String operation) {
        MetricsWriter.metricsCounterIncrement(meterRegistry, RECONNECT_METRIC_ID,
            "host", builderHost != null ? builderHost.toHostString() : "unknown",
            "operation", operation);
    }

    // Remote builders can return a large HTML error page as a job_status body; cap what we echo
    // into error.txt so a runaway body never bloats the file the client downloads.
    private static String truncate(String body) {
        return body.length() <= MAX_ERROR_BODY_LENGTH ? body : body.substring(0, MAX_ERROR_BODY_LENGTH) + "...";
    }

    private static String requestOperation(HttpRequest request) {
        try {
            // request paths are /build_async/<platform>/<sdk>, /job_status, /job_result
            String path = URI.create(request.getRequestLine().getUri()).getPath();
            String[] segments = path.split("/");
            return segments.length > 1 ? segments[1] : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    // Waits for the instance first and only then takes one of the extender.tasks.executor.pool-size
    // threads, so builds for a suspended instance don't hold up builds for the other ones.
    @Async(value="remoteBuildWaitExecutor")
    public void buildAsync(final RemoteInstanceConfig remoteInstanceConfig,
                        final File projectDirectory,
                        final String platform,
                        final String sdkVersion,
                        File jobDirectory, MetricsWriter metricsWriter) {

        String instanceId = remoteInstanceConfig.getInstanceId();
        // Whoever sets it first owns the outcome of the job: the build or the failed wait.
        AtomicBoolean claimed = new AtomicBoolean();
        AtomicLong wakeTime = new AtomicLong();
        Timer wakeTimer = new Timer();
        try {
            for (int attempt = 1; ; ++attempt) {
                Thread.currentThread().setName(String.format("remote-build-wait-%s", jobDirectory.getName()));
                wakeTimer.start();
                boolean ready = touchInstance(instanceId);
                wakeTime.addAndGet(wakeTimer.start());

                // The instance can change its state while the build is queued, so it's touched again on the
                // build thread. An instance that keeps restarting must not hold the build endlessly.
                boolean canWaitAgain = ready && attempt < MAX_WAKE_ATTEMPTS;
                FutureTask<Boolean> build = new FutureTask<>(() -> {
                    Thread.currentThread().setName(String.format("async-build-%s", jobDirectory.getName()));
                    buildSlots.acquire();
                    try {
                        Timer checkTimer = new Timer();
                        checkTimer.start();
                        boolean stillReady = tryTouchInstance(instanceId);
                        wakeTime.addAndGet(checkTimer.start());
                        if (!stillReady && canWaitAgain) {
                            return false;
                        }
                        if (claimed.compareAndSet(false, true)) {
                            try {
                                build(remoteInstanceConfig, projectDirectory, platform, sdkVersion, jobDirectory, metricsWriter, wakeTime.get());
                            } catch (Throwable e) {
                                // reported here, because an interrupted wait doesn't look at the build anymore
                                failBuild(jobDirectory, "Failed to build remotely.", e);
                            }
                        }
                        return true;
                    } finally {
                        buildSlots.release();
                    }
                });
                try {
                    buildExecutor.execute(build);
                } catch (RejectedExecutionException e) {
                    // The router is stopping and its build threads take no new tasks, but this job was accepted.
                    build.run();
                }
                if (awaitBuild(build, claimed, instanceId)) {
                    return;
                }
                LOGGER.info("Instance '{}' may be not ready anymore, waiting for it again", instanceId);
            }
        } catch (InterruptedException e) {
            if (claimed.compareAndSet(false, true)) {
                failBuild(jobDirectory, "Extender service is shutting down.", null);
            }
        } catch (Throwable e) {
            if (claimed.compareAndSet(false, true)) {
                failBuild(jobDirectory, "Failed to build remotely.", e);
            }
        }
    }

    private boolean awaitBuild(FutureTask<Boolean> build, AtomicBoolean claimed, String instanceId)
            throws InterruptedException, ExecutionException {
        while (true) {
            try {
                return build.get(queuedKeepAlivePeriod, TimeUnit.MILLISECONDS);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof InterruptedException interrupt) {
                    throw interrupt;
                }
                throw e;
            } catch (TimeoutException e) {
                // the instance must not fall asleep again while the build waits for a free thread
                if (!claimed.get()) {
                    keepInstanceAlive(instanceId);
                }
            }
        }
    }

    // For a failure that build() hasn't reported. A result that is already there stays as it is.
    private void failBuild(File jobDirectory, String message, Throwable cause) {
        String jobName = jobDirectory.getName();
        if (cause != null) {
            LOGGER.error(Markers.SERVER_ERROR, String.format("Remote build of job %s failed", jobName), cause);
        }
        File resultDir = new File(jobResultLocation.getAbsolutePath(), jobName);
        resultDir.mkdirs();
        boolean successful = new File(resultDir, BuilderConstants.BUILD_RESULT_FILENAME).exists();
        if (!successful && !new File(resultDir, BuilderConstants.BUILD_ERROR_FILENAME).exists()) {
            try {
                writeErrorFile(resultDir, writer -> {
                    writer.println(message);
                    if (cause != null) {
                        cause.printStackTrace(writer);
                    }
                });
            } catch (IOException e) {
                LOGGER.error(Markers.SERVER_ERROR, String.format("Could not write error file of job %s", jobName), e);
            }
        }
        buildProgressService.reporterFor(jobName).terminal(successful, successful ? "Build succeeded" : message);
        deleteJobDirectory(jobDirectory);
    }

    private void deleteJobDirectory(File jobDirectory) {
        if (!keepJobDirectory) {
            LOGGER.info("Deleting job directory");
            if (!FileUtils.deleteQuietly(jobDirectory)) {
                LOGGER.warn("Failed to delete job directory");
            }
        }
        else {
            LOGGER.info("Keeping job directory due to debug flags");
        }
    }

    private void build(final RemoteInstanceConfig remoteInstanceConfig,
                        final File projectDirectory,
                        final String platform,
                        final String sdkVersion,
                        File jobDirectory, MetricsWriter metricsWriter, long wakeTime) throws FileNotFoundException, IOException {

        LOGGER.info("Building engine remotely at {}", remoteInstanceConfig.getUrl());
        String jobName = jobDirectory.getName();
        File resultDir = new File(jobResultLocation.getAbsolutePath(), jobName);
        resultDir.mkdirs();

        final HttpEntity httpEntity;
        Timer buildTimer = new Timer();
        buildTimer.start();

        File tmpDirectory = new File(jobDirectory, "tmp");
        Files.createDirectories(tmpDirectory.toPath());

        File tmpUploadArchive = new File(tmpDirectory, String.format("__remote_upload_%s.zip", ExtenderUtil.generateRandomFileName()));
        try {
            httpEntity = buildHttpEntity(projectDirectory, tmpUploadArchive);
        } catch(IllegalStateException | IOException | ExtenderException e) {
            tmpUploadArchive.delete();
            throw new RemoteBuildException("Failed to add files to multipart request", e);
        }

        ProgressReporter progressReporter = buildProgressService.reporterFor(jobName);
        RemoteProgressRelay relay = null;
        boolean outcomeWritten = true;
        try {
            final String serverUrl = String.format("%s/build_async/%s/%s", remoteInstanceConfig.getUrl(), platform, sdkVersion);
            final HttpPost request = new HttpPost(serverUrl);
            request.setEntity(httpEntity);

            try (CloseableHttpResponse response = httpClient.execute(request)) {
                // copied from ExtenderClient. Think about code deduplication.
                int buildStatusCode = response.getStatusLine().getStatusCode();
                if (buildStatusCode != HttpStatus.SC_OK) {
                    // the builder answers 422 only when the request or project itself is at fault,
                    // 413 when the project exceeds its upload limit once the cached files are added
                    if (buildStatusCode == HttpStatus.SC_UNPROCESSABLE_ENTITY || buildStatusCode == HttpStatus.SC_REQUEST_TOO_LONG) {
                        LOGGER.info(Markers.BUILD_ERROR, "Remote build failed - job: {}, platform: {}, SDK: {}", jobName, platform, sdkVersion);
                    } else {
                        LOGGER.error(Markers.SERVER_ERROR, "Remote builder returned HTTP {} for build_async of job {}", buildStatusCode, jobName);
                    }
                    writeErrorFile(resultDir, writer -> IOUtils.copy(response.getEntity().getContent(), writer, Charset.defaultCharset()));
                    return;
                }

                String jobId = EntityUtils.toString(response.getEntity());
                LOGGER.info(String.format("Remote async build posted. Wait job id: %s", jobId));
                if (buildProgressService.isEnabled()) {
                    // relay the remote builder's progress stream into the local
                    // registry under the local job id
                    relay = new RemoteProgressRelay(remoteInstanceConfig.getUrl(), jobId, jobName, buildProgressService);
                    Thread relayThread = new Thread(relay, String.format("progress-relay-%s", jobName));
                    relayThread.setDaemon(true);
                    relayThread.start();
                }
                long currentTime = System.currentTimeMillis();
                Integer jobStatus = 0;
                Thread.sleep(buildSleepTimeout);
                while (System.currentTimeMillis() - currentTime < buildResultWaitTimeout) {
                    keepInstanceAlive(remoteInstanceConfig.getInstanceId());
                    HttpGet statusRequest = new HttpGet(String.format("%s/job_status?jobId=%s", remoteInstanceConfig.getUrl(), jobId));
                    try (CloseableHttpResponse statusResponse = httpClient.execute(statusRequest)) {
                        int statusCode = statusResponse.getStatusLine().getStatusCode();
                        if (statusCode != HttpStatus.SC_OK) {
                            LOGGER.error(Markers.SERVER_ERROR, "Remote builder returned HTTP {} for job_status of job {}", statusCode, jobId);
                            writeErrorFile(resultDir, writer ->
                                writer.write(String.format("Remote builder returned HTTP %d for job_status of job %s", statusCode, jobId)));
                            return;
                        }
                        String jobStatusBody = EntityUtils.toString(statusResponse.getEntity());
                        try {
                            jobStatus = Integer.valueOf(jobStatusBody.trim());
                        } catch (NumberFormatException exc) {
                            LOGGER.error(Markers.SERVER_ERROR, "Remote builder returned malformed job_status '{}' for job {}", truncate(jobStatusBody), jobId);
                            writeErrorFile(resultDir, writer ->
                                writer.write(String.format("Remote builder returned malformed job_status '%s' for job %s", truncate(jobStatusBody), jobId)));
                            return;
                        }
                    }
                    if (jobStatus != 0) {
                        LOGGER.info(String.format("Job %s status is %d", jobId, jobStatus));
                        break;
                    }
                    if (relay == null || !relay.isDeliveringEvents()) {
                        // old remote builder (or dropped stream): coarse progress
                        long elapsedSeconds = (System.currentTimeMillis() - currentTime) / 1000;
                        buildProgressService.publishRaw(jobName, BuildStage.REMOTE_BUILDING,
                                String.format("Building remotely, %ds elapsed", elapsedSeconds), 0, null, null, null);
                    }
                    Thread.sleep(buildSleepTimeout);
                }
                if (jobStatus == 0) {
                    writeErrorFile(resultDir, writer ->
                        writer.write(String.format("Job %s result cannot be defined during %d", jobId, buildResultWaitTimeout)));
                    progressReporter.terminal(false, "Remote build timed out");
                    return;
                }
                downloadResult(remoteInstanceConfig, jobId, jobStatus, resultDir);
            }
        } catch (Throwable e) {
            outcomeWritten = false;
            writeErrorFile(resultDir, writer -> {
                writer.write("Failed to communicate with Extender service.");
                e.printStackTrace(writer);
            });
            outcomeWritten = true;
            progressReporter.terminal(false, "Failed to communicate with remote builder");
        } finally {
            if (relay != null) {
                relay.stop();
            }
            // Every exit path above has already written its result file, so deriving the
            // terminal event from the file keeps /job_status consistent for clients
            // reacting to it. terminal() is idempotent, so paths that reported a more
            // specific reason (timeout, communication failure) keep their message.
            // If even the error file could not be written, failBuild() tries again and reports.
            if (outcomeWritten) {
                File buildResult = new File(resultDir, BuilderConstants.BUILD_RESULT_FILENAME);
                boolean successful = buildResult.exists();
                progressReporter.terminal(successful, successful ? "Build succeeded" : "Build failed");
            }
            tmpUploadArchive.delete();
            metricsWriter.measureRemoteEngineBuild(wakeTime + buildTimer.start(), platform);
            // Delete temporary upload directory
            deleteJobDirectory(jobDirectory);
        }
    }

    @FunctionalInterface
    private interface ErrorBody {
        void write(PrintWriter writer) throws IOException;
    }

    // error.txt makes /job_status report ERROR and /job_result serve its content, so it must not be
    // visible before it is complete. Same temporary file and atomic move as build.zip.
    private static void writeErrorFile(File resultDir, ErrorBody body) throws IOException {
        resultDir.mkdirs(); // a long build can outlive extender.job-result.lifetime
        File tmpError = new File(resultDir, BuilderConstants.BUILD_ERROR_FILENAME + ".tmp");
        try (PrintWriter writer = new PrintWriter(tmpError)) {
            body.write(writer);
        }
        File errorFile = new File(resultDir, BuilderConstants.BUILD_ERROR_FILENAME);
        Files.move(tmpError.toPath(), errorFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
    }

    // The job result stays on the builder for extender.job-result.lifetime, so a download
    // interrupted by a network error can be retried instead of failing the finished build.
    private void downloadResult(final RemoteInstanceConfig remoteInstanceConfig, String jobId, int jobStatus, File resultDir)
            throws IOException, InterruptedException {
        final String resultUrl = String.format("%s/job_result?jobId=%s", remoteInstanceConfig.getUrl(), jobId);
        final HttpHost builderHost = URIUtils.extractHost(URI.create(remoteInstanceConfig.getUrl()));
        for (int attempt = 0; ; ++attempt) {
            keepInstanceAlive(remoteInstanceConfig.getInstanceId());
            try (CloseableHttpResponse resultResponse = httpClient.execute(new HttpGet(resultUrl))) {
                int resultStatusCode = resultResponse.getStatusLine().getStatusCode();
                if (resultStatusCode != HttpStatus.SC_OK) {
                    // A completed HTTP error (not a mid-download IOException) is a definitive builder
                    // fault, so don't retry it and never copy its body into build.zip.
                    LOGGER.error(Markers.SERVER_ERROR, "Remote builder returned HTTP {} for job_result of job {}", resultStatusCode, jobId);
                    writeErrorFile(resultDir, writer ->
                        writer.write(String.format("Remote builder returned HTTP %d for job_result of job %s", resultStatusCode, jobId)));
                    return;
                }
                if (jobStatus == BuilderConstants.JobStatus.SUCCESS.ordinal()) {
                    // Write zip file to result directory
                    resultDir.mkdirs();
                    File tmpResult = new File(resultDir, BuilderConstants.BUILD_RESULT_FILENAME + ".tmp");
                    try (OutputStream os = new FileOutputStream(tmpResult)) {
                        IOUtils.copy(resultResponse.getEntity().getContent(), os);
                    }
                    File targetResult = new File(resultDir, BuilderConstants.BUILD_RESULT_FILENAME);
                    Files.move(tmpResult.toPath(), targetResult.toPath(), StandardCopyOption.ATOMIC_MOVE);
                    LOGGER.info(String.format("Job %s result got.", jobId));
                } else {
                    LOGGER.info(Markers.BUILD_ERROR, "Remote build failed - remote job: {}", jobId);
                    writeErrorFile(resultDir, writer -> IOUtils.copy(resultResponse.getEntity().getContent(), writer, Charset.defaultCharset()));
                }
                return;
            } catch (IOException e) {
                if (attempt >= resultDownloadRetries) {
                    throw e;
                }
                LOGGER.warn(String.format("Failed to download result of job %s (retry %d of %d)", jobId, attempt + 1, resultDownloadRetries), e);
                countReconnect(builderHost, "job_result");
                Thread.sleep(resultDownloadRetryDelay);
            }
        }
    }

    HttpEntity buildHttpEntity(final File projectDirectory, File tmpUploadArchive) throws IOException, ExtenderException {
        MultipartEntityBuilder entityBuilder = MultipartEntityBuilder.create();
        entityBuilder.setStrictMode();

        Path projectDirectoryPath = projectDirectory.toPath();
        try (OutputStream fileOut = Files.newOutputStream(tmpUploadArchive.toPath());
             ZipOutputStream zipStream = new ZipOutputStream(fileOut);
             Stream<Path> projectFiles = Files.walk(projectDirectoryPath)) {
            projectFiles
                .filter(Files::isRegularFile)
                .filter(path -> !path.getFileName().toString().equals(ExtenderConst.SOURCE_CODE_ARCHIVE_MAGIC_NAME))
                .filter(path -> !path.getFileName().toString().equals(DataCacheService.FILE_CACHE_INFO_FILE))
                .forEach(res -> {
                    Path relativePath = projectDirectoryPath.relativize(res);
                    try (InputStream in = Files.newInputStream(res)) {
                        ZipEntry entry = new ZipEntry(relativePath.toString());
                        zipStream.putNextEntry(entry);
                        byte[] buffer = new byte[8192]; // stream in chunks
                        int len;
                        while ((len = in.read(buffer)) != -1) {
                            zipStream.write(buffer, 0, len);
                        }
                        zipStream.closeEntry();
                    } catch (IOException e) {
                        LOGGER.warn("Exception during add entry to source code archive", e);
                    }
            });
        } catch (IOException exc) {
            throw new ExtenderException(exc, "Failed to create source code archive");
        }

        entityBuilder.addPart(
            ExtenderConst.SOURCE_CODE_ARCHIVE_MAGIC_NAME,
            new FileBody(tmpUploadArchive, ContentType.DEFAULT_BINARY, ExtenderConst.SOURCE_CODE_ARCHIVE_MAGIC_NAME)
        );

        return entityBuilder.build();
    }

    // Returns false if the instance may be not ready. The build is sent anyway: waiting longer won't help.
    private boolean touchInstance(String instanceId) throws InterruptedException {
        if (instanceService != null) {
            try {
                instanceService.touchInstance(instanceId);
            } catch(InterruptedException exc) {
                throw exc;
            } catch(Exception exc) {
                LOGGER.error(Markers.INSTANCE_MANAGER_ERROR, String.format("Exception during touch instance '%s'", instanceId), exc);
                return false;
            }
        }
        return true;
    }

    private boolean tryTouchInstance(String instanceId) throws InterruptedException {
        if (instanceService != null) {
            try {
                return instanceService.tryTouchInstance(instanceId);
            } catch(InterruptedException exc) {
                throw exc;
            } catch(Exception exc) {
                LOGGER.error(Markers.INSTANCE_MANAGER_ERROR, String.format("Exception during touch instance '%s'", instanceId), exc);
            }
        }
        return true;
    }

    private void keepInstanceAlive(String instanceId) throws InterruptedException {
        if (instanceService != null) {
            try {
                instanceService.keepInstanceAlive(instanceId);
            } catch(InterruptedException exc) {
                throw exc;
            } catch(Exception exc) {
                LOGGER.error(Markers.INSTANCE_MANAGER_ERROR, String.format("Exception during keep alive of instance '%s'", instanceId), exc);
            }
        }
    }
}
