package com.defold.extender;

import java.io.File;
import java.io.IOException;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.stream.Stream;

import com.defold.extender.log.LogTruncator;
import com.defold.extender.log.Markers;
import com.defold.extender.metrics.MetricsWriter;
import com.defold.extender.progress.BuildProgressService;
import com.defold.extender.progress.BuildStage;
import com.defold.extender.progress.ProgressReporter;
import com.defold.extender.services.DefoldSdkService;
import com.defold.extender.services.GradleService;
import com.defold.extender.services.cocoapods.CocoaPodsService;
import com.defold.extender.services.data.DefoldSdk;
import com.defold.extender.services.spm.SwiftPackageManagerService;

import org.apache.commons.io.FileUtils;
import org.eclipse.jetty.io.EofException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;

@Service
public class AsyncBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger(AsyncBuilder.class);
    private static final int MAX_LOGGED_OUTPUT = 2048;
    private static final int MAX_TERMINAL_MESSAGE_LENGTH = 4 * 1024;

    private DefoldSdkService defoldSdkService;
    private GradleService gradleService;
    private CocoaPodsService cocoaPodsService;
    private SwiftPackageManagerService swiftPackageManagerService;
    private BuildProgressService buildProgressService;
    private R8Configuration r8Configuration;
    private File jobResultLocation;
    private long resultLifetime;
    private boolean keepJobDirectory = false;

    public AsyncBuilder(DefoldSdkService defoldSdkService,
                        GradleService gradleService,
                        Optional<CocoaPodsService> cocoaPodsService,
                        Optional<SwiftPackageManagerService> swiftPackageManagerService,
                        BuildProgressService buildProgressService,
                        R8Configuration r8Configuration,
                        @Value("${extender.job-result.location}") String jobResultLocation,
                        @Value("${extender.job-result.lifetime:1200000}") long jobResultLifetime) {
        this.defoldSdkService = defoldSdkService;
        this.gradleService = gradleService;
        cocoaPodsService.ifPresent(val -> { this.cocoaPodsService = val; });
        swiftPackageManagerService.ifPresent(val -> { this.swiftPackageManagerService = val; });
        this.buildProgressService = buildProgressService;
        this.r8Configuration = r8Configuration;
        this.jobResultLocation = new File(jobResultLocation);
        this.keepJobDirectory = System.getenv("DM_DEBUG_KEEP_JOB_FOLDER") != null || System.getenv("DM_DEBUG_JOB_FOLDER") != null;
        this.resultLifetime = jobResultLifetime;
    }

    private void writeExtenderLogsToFile(Extender extender, File file) {
        if (extender == null) return;
        try {
            FileOutputStream fos = new FileOutputStream(file, true);
            File log = extender.writeLog();
            if (log.exists()) {
                FileInputStream fis = new FileInputStream(log);
                fis.transferTo(fos);
                fis.close();
            }
            fos.close();
        }
        catch(Exception e) {
            LOGGER.error(Markers.SERVER_ERROR, "Could not write extender logs to error file", e);
        }
    }

    // Output of commands run outside the extender's own executor (Gradle, CocoaPods, SPM)
    // is only carried by the exception, so it has to be written explicitly
    static void writeExceptionOutputToFile(String extenderLog, Exception exception, File file) {
        ExtenderException extenderException = null;
        for (Throwable t = exception; t != null; t = t.getCause()) {
            if (t instanceof ExtenderException ee) {
                extenderException = ee;
                break;
            }
        }
        if (extenderException == null || extenderException.getOutput() == null) return;
        String output = extenderException.getOutput();
        if (output.equals(extenderException.getMessage())) return;
        if (extenderLog != null && extenderLog.startsWith(output)) return;
        try (FileOutputStream fos = new FileOutputStream(file, true)) {
            fos.write(output.getBytes(StandardCharsets.UTF_8));
            fos.write('\n');
        }
        catch(Exception e) {
            LOGGER.error(Markers.SERVER_ERROR, "Could not write exception output to error file", e);
        }
    }

    private void writeExceptionToFile(Exception exception, File file) {
        try {
            FileOutputStream fos = new FileOutputStream(file, true);
            PrintWriter writer = new PrintWriter(fos);
            exception.printStackTrace(writer);
            writer.close();
            fos.close();
        }
        catch(Exception e) {
            LOGGER.error(Markers.SERVER_ERROR, "Could not write exception to error file", e);
        }
    }

    // Failures caused by the client are logged without a stack trace so they stay out of error reporting
    static BuildFailure reportFailure(Exception e, String jobName, String platform, String sdkVersion) {
        if (e instanceof BuildFailedException buildFailure) {
            String output = tail(buildFailure.getOutput(), MAX_LOGGED_OUTPUT);
            LOGGER.atInfo()
                .addMarker(Markers.BUILD_ERROR)
                .addKeyValue("job", jobName)
                .addKeyValue("platform", platform)
                .addKeyValue("sdk", sdkVersion)
                .log("Build failed - job: {}, platform: {}, SDK: {}\n{}", jobName, platform, sdkVersion, output);
            return BuildFailure.USER;
        }
        if (e instanceof EofException) {
            LOGGER.warn(Markers.CLIENT_ERROR, "Client closed connection prematurely, build aborted - job: {}", jobName);
            return BuildFailure.ABORTED;
        }
        LOGGER.error(Markers.SERVER_ERROR, String.format("Exception while building - job: %s, platform: %s, SDK: %s", jobName, platform, sdkVersion), e);
        return BuildFailure.SERVER;
    }

    private static String tail(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        return "(truncated)\n" + text.substring(text.length() - maxLength);
    }

    @Async(value="extenderTaskExecutor")
    public void asyncBuildEngine(MetricsWriter metricsWriter, String platform, String sdkVersion,
            File jobDirectory, File uploadDirectory, File buildDirectory) throws IOException {
        String jobName = jobDirectory.getName();
        Thread.currentThread().setName(String.format("async-build-%s", jobName));
        File resultDir = new File(jobResultLocation, jobName);
        Extender extender = null;
        BuildFailure failure = BuildFailure.NONE;
        ProgressReporter progressReporter = buildProgressService.reporterFor(jobName);
        try {
            Files.createDirectories(resultDir.toPath());
            LOGGER.info("Building engine locally");

            // Get SDK
            progressReporter.stage(BuildStage.SDK, "Downloading Defold SDK " + sdkVersion);
            try (DefoldSdk sdk = defoldSdkService.getSdk(sdkVersion, platform)) {
                metricsWriter.measureSdkDownload(sdkVersion);

                extender = new Extender.Builder()
                            .setPlatform(platform)
                            .setSdk(sdk.toFile())
                            .setJobDirectory(jobDirectory)
                            .setUploadDirectory(uploadDirectory)
                            .setBuildDirectory(buildDirectory)
                            .setMetricsWriter(metricsWriter)
                            .setProgressReporter(progressReporter)
                            .setR8Configuration(r8Configuration)
                            .build();

                // Resolve Gradle dependencies and .aar files shipped inside the extensions
                if (platform.contains("android")) {
                    progressReporter.stage(BuildStage.DEPENDENCIES, "Resolving Gradle dependencies");
                    extender.resolveLocalAars();
                    extender.resolve(gradleService);
                    metricsWriter.measureGradleDownload();
                }

                // Resolve CocoaPods and Swift package dependencies
                if (ExtenderUtil.isAppleTarget(platform)) {
                    progressReporter.stage(BuildStage.DEPENDENCIES, "Resolving CocoaPods dependencies");
                    extender.resolve(cocoaPodsService);
                    metricsWriter.measureCocoaPodsInstallation();

                    progressReporter.stage(BuildStage.DEPENDENCIES, "Resolving Swift package dependencies");
                    extender.resolve(swiftPackageManagerService);
                    metricsWriter.measureSpmResolution();
                }

                // Build engine
                extender.build();
                metricsWriter.measureEngineBuild(platform);

                // Zip files
                progressReporter.stage(BuildStage.PACKAGING, "Packaging build results");
                String zipFilename = jobDirectory.getAbsolutePath() + File.separator + BuilderConstants.BUILD_RESULT_FILENAME;
                File zipFile = ZipUtils.zip(extender.getOutputFiles(), buildDirectory, zipFilename);
                metricsWriter.measureZipFiles(zipFile);

                // Write zip file to result directory
                File tmpResult = new File(resultDir, BuilderConstants.BUILD_RESULT_FILENAME + ".tmp");
                File targetResult = new File(resultDir, BuilderConstants.BUILD_RESULT_FILENAME);
                FileUtils.copyFile(zipFile, tmpResult);
                Files.move(tmpResult.toPath(), targetResult.toPath(), StandardCopyOption.ATOMIC_MOVE);
                // terminal event only after the result file is in place, so
                // /job_status and /job_result are already consistent for
                // clients reacting to it
                progressReporter.terminal(true, "Build succeeded");
            }
        } catch(EofException e) {
            File errorFile = new File(resultDir, BuilderConstants.BUILD_ERROR_FILENAME);
            writeExtenderLogsToFile(extender, errorFile);
            writeExceptionToFile(e, errorFile);
            failure = reportFailure(e, jobName, platform, sdkVersion);
            progressReporter.terminal(false, "Build aborted: client closed connection");
        } catch(Exception e) {
            File errorFile = new File(resultDir, BuilderConstants.BUILD_ERROR_FILENAME);
            writeExtenderLogsToFile(extender, errorFile);
            writeExceptionOutputToFile(extender != null ? extender.getLog() : null, e, errorFile);
            writeExceptionToFile(e, errorFile);
            failure = reportFailure(e, jobName, platform, sdkVersion);
            progressReporter.terminal(false, "Build failed: " + LogTruncator.truncate(e.getMessage(), MAX_TERMINAL_MESSAGE_LENGTH));
        } finally {
            metricsWriter.measureCounterBuild(platform, sdkVersion, "async", failure);

            // before the job directory goes: the session's processes still have it open
            if (extender != null) {
                extender.close();
            }

            // Delete temporary upload directory
            if (!keepJobDirectory) {
                LOGGER.info("Deleting job directory");
                if (!FileUtils.deleteQuietly(jobDirectory)) {
                    LOGGER.warn("Failed to delete job directory");
                }
            }
            else {
                LOGGER.info("Keeping job directory due to debug flags");
            }
            LOGGER.info("Job done");
        }
    }

    @Scheduled(fixedDelayString="${extender.job-result.cleanup-period:10000}")
    public void cleanUnusedResults() {
        LOGGER.debug("Clean result folder started.");
        try {
            if (jobResultLocation.exists())
            {
                try (Stream<Path> entries = Files.list(jobResultLocation.toPath())){
                        entries.filter(Files::isDirectory)
                        .filter(path -> ! jobResultLocation.toPath().equals(path))
                        .forEach(path -> {
                            try {
                                if (System.currentTimeMillis() - Files.getLastModifiedTime(path).toMillis() > resultLifetime) {
                                    FileSystemUtils.deleteRecursively(path);
                                    LOGGER.info("Cleaned up folder " + path.toString());
                                }
                            } catch (IOException e) {
                                LOGGER.error(Markers.SERVER_ERROR, "Could not clear build results  " + path.toString(), e);
                            }
                        });
                    }
            }
        } catch (IOException ex) {
            LOGGER.error(Markers.SERVER_ERROR, "Error during cleanup", ex);
        }
        LOGGER.debug("Clean result folder finished.");
    }
}
