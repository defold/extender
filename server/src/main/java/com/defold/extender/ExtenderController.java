package com.defold.extender;

import com.defold.extender.remote.RemoteEngineBuilder;
import com.defold.extender.remote.RemoteHostConfiguration;
import com.defold.extender.remote.RemoteInstanceConfig;
import com.defold.extender.log.LogTruncator;
import com.defold.extender.log.Markers;
import com.defold.extender.metrics.MetricsWriter;
import com.defold.extender.progress.BuildProgressService;
import com.defold.extender.progress.BuildStage;
import com.defold.extender.progress.ProgressReporter;
import com.defold.extender.services.DefoldSdkService;
import com.defold.extender.services.DataCacheService;
import com.defold.extender.services.HealthReporterService;
import com.defold.extender.services.UserUpdateService;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.fileupload2.core.FileUploadException;
import org.apache.commons.fileupload2.jakarta.JakartaServletFileUpload;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.eclipse.jetty.io.EofException;
import org.json.simple.JSONObject;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@RestController
public class ExtenderController {
    public enum InstanceType {
        MIXED,
        FRONTEND_ONLY,
        BUILDER_ONLY
    };

    private static final Logger LOGGER = LoggerFactory.getLogger(ExtenderController.class);
    private static final int MAX_LOGGED_OUTPUT_LENGTH = 32 * 1024;

    private static final String LATEST = "latest";

    // Used to verify the uploaded filenames
    private static final Pattern FILENAME_RE = Pattern.compile("^([\\w ][\\w+\\-\\/ @.]+)$");
    // A whitespace-delimited token starting with '-' or '@' would be read as a flag or response file
    // once the filename is rendered into a command line and split on whitespace.
    private static final Pattern FILENAME_ARGV_UNSAFE = Pattern.compile("(^|\\s)[-@]");
    private static final Pattern PLATFORM_RE = Pattern.compile("^[a-z0-9_]+-[a-z0-9]+$");
    private static final Pattern SDK_VERSION_RE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$");

    private final DefoldSdkService defoldSdkService;
    private final DataCacheService dataCacheService;
    private final MeterRegistry meterRegistry;
    private final UserUpdateService userUpdateService;
    private final AsyncBuilder asyncBuilder;
    private final HealthReporterService healthReporter;
    private final BuildProgressService buildProgressService;

    private final RemoteEngineBuilder remoteEngineBuilder;
    private Map<String, RemoteInstanceConfig> remoteBuilderPlatformMappings;
    @Value("${extender.instance-type:MIXED}")
    private InstanceType instanceType;
    private final boolean remoteBuilderEnabled;

    private static long maxPackageSize = 1024*1024*1024;
    private File jobResultLocation;

    private static final String DM_DEBUG_JOB_FOLDER = System.getenv("DM_DEBUG_JOB_FOLDER");
    private static final String DM_DEBUG_KEEP_JOB_FOLDER = System.getenv("DM_DEBUG_KEEP_JOB_FOLDER");
    private static final String DM_DEBUG_JOB_UPLOAD = System.getenv("DM_DEBUG_JOB_UPLOAD");

    static private long parseSizeFromString(String size) {
        size = size.toLowerCase();
        int multiplier = 1;
        if (size.endsWith("mb")) {
            multiplier = 1024*1024;
            size = size.substring(0, size.indexOf("mb"));
        }
        else if (size.endsWith("gb")) {
            multiplier = 1024*1024*1024;
            size = size.substring(0, size.indexOf("gb"));
        } else {
            size = "1024";
            multiplier = 1024*1024;
        }

        return Long.parseLong(size) * multiplier;
    }

    public ExtenderController(DefoldSdkService defoldSdkService,
                              DataCacheService dataCacheService,
                              UserUpdateService userUpdateService,
                              MeterRegistry meterRegistry,
                              AsyncBuilder asyncBuilder,
                              RemoteEngineBuilder remoteEngineBuilder,
                              RemoteHostConfiguration remoteHostConfiguration,
                              HealthReporterService healthReporter,
                              BuildProgressService buildProgressService,
                              @Value("${extender.remote-builder.enabled}") boolean remoteBuilderEnabled,
                              @Value("${spring.servlet.multipart.max-request-size}") String maxPackageSize,
                              @Value("${extender.job-result.location}") String jobResultLocation) {
        this.defoldSdkService = defoldSdkService;
        this.dataCacheService = dataCacheService;
        this.meterRegistry = meterRegistry;
        this.userUpdateService = userUpdateService;
        this.healthReporter = healthReporter;
        this.buildProgressService = buildProgressService;

        this.remoteEngineBuilder = remoteEngineBuilder;
        this.remoteBuilderEnabled = remoteBuilderEnabled;
        this.remoteBuilderPlatformMappings = remoteHostConfiguration.getPlatforms();
        ExtenderController.maxPackageSize = parseSizeFromString(maxPackageSize);
        this.jobResultLocation = new File(jobResultLocation);
        this.jobResultLocation.mkdirs();

        this.asyncBuilder = asyncBuilder;

        Supplier<Number> staticValue = () -> 1;
        Gauge.builder("extender.versionInfo", staticValue).tags("version", Version.appVersion, "commit_sha", Version.gitVersion).register(meterRegistry);
    }

    @ExceptionHandler({BuildFailedException.class})
    public ResponseEntity<String> handleBuildFailedException(BuildFailedException ex) {
        LOGGER.warn(Markers.CLIENT_ERROR, "Rejected build request: {}", LogTruncator.truncate(ex.getOutput(), MAX_LOGGED_OUTPUT_LENGTH));
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.TEXT_PLAIN);
        return new ResponseEntity<>(ex.getOutput(), headers, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @ExceptionHandler({ExtenderException.class})
    public ResponseEntity<String> handleExtenderException(ExtenderException ex) {
        LOGGER.error(Markers.SERVER_ERROR, "Failed to handle build request", ex);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.TEXT_PLAIN);
        return new ResponseEntity<>(ex.getOutput(), headers, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @ExceptionHandler({PlatformNotSupportedException.class, VersionNotSupportedException.class})
    public ResponseEntity<String> handleUsupportedExceptions(Exception exc) {
        LOGGER.warn(Markers.CLIENT_ERROR, exc.getMessage());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.TEXT_PLAIN);
        return new ResponseEntity<>(exc.getMessage(), headers, HttpStatus.NOT_IMPLEMENTED);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<String> handleException(Exception ex) {
        LOGGER.error(Markers.SERVER_ERROR, HttpStatus.INTERNAL_SERVER_ERROR.getReasonPhrase(), ex);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.TEXT_PLAIN);
        return new ResponseEntity<>(HttpStatus.INTERNAL_SERVER_ERROR.getReasonPhrase(), headers, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @GetMapping("/")
    public String index() {
        return String.format("Extender<br>%s<br>%s", Version.gitVersion, Version.buildTime);
    }

    @PostMapping(value = "/build_async/{platform}/{sdkVersion}")
    public void buildEngineAsync(HttpServletRequest _request,
                            HttpServletResponse response,
                            @PathVariable("platform") String platform,
                            @PathVariable("sdkVersion") String sdkVersionString)
            throws ExtenderException, IOException, ParseException, VersionNotSupportedException, PlatformNotSupportedException {

        boolean isMultipart = JakartaServletFileUpload.isMultipartContent(_request);
        if (!isMultipart) {
            throw new BuildFailedException("The request must be a multi part request");
        }

        MultipartHttpServletRequest request = (MultipartHttpServletRequest)_request;

        if (!PLATFORM_RE.matcher(platform).matches()) {
            throw new PlatformNotSupportedException(platform);
        }
        if (!SDK_VERSION_RE.matcher(sdkVersionString).matches()) {
            throw new VersionNotSupportedException(sdkVersionString);
        }

        this.userUpdateService.update();

        File jobDirectory;
        if (DM_DEBUG_JOB_FOLDER != null) {
            jobDirectory = new File(DM_DEBUG_JOB_FOLDER);
            if (!jobDirectory.isDirectory()) {
                throw new ExtenderException("The DM_DEBUG_JOB_FOLDER must be a directory: " + DM_DEBUG_JOB_FOLDER);
            }
            LOGGER.info("Setting DM_DEBUG_JOB_FOLDER to {}", DM_DEBUG_JOB_FOLDER);
        } else {
            jobDirectory = Files.createTempDirectory("job").toFile();
        }

        Thread.currentThread().setName(jobDirectory.getName());


        LOGGER.info("Starting build: sdk={}, platform={} job={}", sdkVersionString, platform, jobDirectory.getName());

        File uploadDirectory = new File(jobDirectory, "upload");
        File buildDirectory = new File(jobDirectory, "build");

        final MetricsWriter metricsWriter = new MetricsWriter(meterRegistry);
        final String sdkVersion = defoldSdkService.getSdkVersion(sdkVersionString);
        boolean isBuildStarted = false;

        try {
            Files.createDirectories(uploadDirectory.toPath());
            Files.createDirectories(buildDirectory.toPath());

            // Get files uploaded by the client
            receiveUpload(request, uploadDirectory);
            metricsWriter.measureReceivedRequest(request);

            // Get cached files from the cache service
            DataCacheService.DataCacheServiceInfo totalCacheDownloadInfo = dataCacheService.getCachedFiles(uploadDirectory);
            metricsWriter.measureCacheDownload(totalCacheDownloadInfo.cachedFileSize.longValue(), totalCacheDownloadInfo.cachedFileCount.intValue());

            // Cache upload before build because upload operation can be long-running and
            // build can be finished before cache upload completes
            // Regardless of success/fail status, we want to cache the uploaded files
            DataCacheService.DataCacheServiceInfo uploadResultInfo = dataCacheService.cacheFiles(uploadDirectory);
            metricsWriter.measureCacheUpload(uploadResultInfo.cachedFileSize.longValue(), uploadResultInfo.cachedFileCount.intValue());

            // Register progress tracking before the async dispatch so the
            // reporter is in place when the build starts on a worker thread.
            ProgressReporter progressReporter = buildProgressService.register(jobDirectory.getName());
            progressReporter.stage(BuildStage.RECEIVED, "Build request received");

            if (instanceType.equals(InstanceType.BUILDER_ONLY)) {
                progressReporter.stage(BuildStage.QUEUED, "Build queued");
                asyncBuilder.asyncBuildEngine(metricsWriter, platform, sdkVersion, jobDirectory, uploadDirectory, buildDirectory);
            } else {
                String[] buildEnvDescription = null;
                try {
                    JSONObject mappings = defoldSdkService.getPlatformSdkMappings(sdkVersion, platform);
                    buildEnvDescription = ExtenderUtil.getSdksForPlatform(platform, mappings);
                } catch(ExtenderException exc) {
                    if (instanceType.equals(InstanceType.FRONTEND_ONLY)) {
                        throw exc instanceof BuildFailedException ? new VersionNotSupportedException(sdkVersion) : exc;
                    }
                } catch (NullPointerException exc) {
                    throw new PlatformNotSupportedException(platform);
                }
                // Build engine locally or on remote builder
                if (remoteBuilderEnabled && buildEnvDescription != null && isRemotePlatform(buildEnvDescription[0], buildEnvDescription[1])) {
                    LOGGER.info("Building engine on remote builder");
                    RemoteInstanceConfig remoteInstanceConfig = getRemoteBuilderConfig(buildEnvDescription[0], buildEnvDescription[1]);
                    progressReporter.stage(BuildStage.QUEUED, "Build queued on remote builder");
                    this.remoteEngineBuilder.buildAsync(remoteInstanceConfig, uploadDirectory, platform, sdkVersion, jobDirectory, metricsWriter);
                } else if (instanceType.equals(InstanceType.MIXED)) {
                    progressReporter.stage(BuildStage.QUEUED, "Build queued");
                    asyncBuilder.asyncBuildEngine(metricsWriter, platform, sdkVersion, jobDirectory, uploadDirectory, buildDirectory);
                } else {
                    // no remote builder was found and current instance can't build
                    throw new PlatformNotSupportedException(platform);
                }
            }
            response.getWriter().write(jobDirectory.getName());
            response.getWriter().flush();
            response.getWriter().close();
            metricsWriter.measureSentResponse();
            isBuildStarted = true;
        } catch(EofException e) {
            throw new BuildFailedException(e, "Client closed connection prematurely, build aborted");
        } catch(FileUploadException e) {
            throw new BuildFailedException(e, "Bad request: " + e.getMessage());
        } finally {
            boolean deleteDirectory = true;
            if (DM_DEBUG_KEEP_JOB_FOLDER != null) {
                deleteDirectory = false;
            }
            if (DM_DEBUG_JOB_FOLDER != null) {
                deleteDirectory = false;
            }
            if (!isBuildStarted) {
                // the build never dispatched; drop the progress entry
                buildProgressService.remove(jobDirectory.getName());
            }
            // Delete temporary upload directory
            if (deleteDirectory && !isBuildStarted) {
                if (!FileUtils.deleteQuietly(jobDirectory)) {
                    LOGGER.warn("Failed to delete job directory");
                }
            }
            else {
                if (!deleteDirectory)
                {
                    LOGGER.info("Keeping job folder due to debug flags");
                }
            }
        }
    }

    @PostMapping(value = "/query")
    public void queryFiles(HttpServletRequest request, HttpServletResponse response) throws ExtenderException {
        InputStream input;
        OutputStream output;
        try {
            input = request.getInputStream();
        } catch (IOException e) {
            LOGGER.error(Markers.SERVER_ERROR, "Failed to get input stream: " + e.getMessage());
            throw new ExtenderException(e, "Failed to get input stream: " + e.getMessage());
        }

        try {
            output = response.getOutputStream();
        } catch (IOException e) {
            LOGGER.error(Markers.SERVER_ERROR, "Failed to get output stream: " + e.getMessage());
            throw new ExtenderException(e, "Failed to get output stream: " + e.getMessage());
        }

        response.setContentType("application/json");

        dataCacheService.queryCache(input, output);
    }

    @GetMapping("/job_status")
    @ResponseBody
    public Integer getBuildStatus(@RequestParam(name = "jobId") String jobId) throws IOException, ExtenderException {
        File jobResultDir = SandboxedPath.resolve(jobResultLocation, jobId);
        if (jobResultDir.exists()) {
            File jobResult = new File(jobResultDir, BuilderConstants.BUILD_RESULT_FILENAME);
            File errorResult = new File(jobResultDir, BuilderConstants.BUILD_ERROR_FILENAME);
            if (jobResult.exists()) {
                return BuilderConstants.JobStatus.SUCCESS.ordinal();
            } else if (errorResult.exists()) {
                return BuilderConstants.JobStatus.ERROR.ordinal();
            }
        }
        return BuilderConstants.JobStatus.NOT_FOUND.ordinal();
    }

    @GetMapping("/job_result")
    public @ResponseBody byte[] getBuildResult(@RequestParam(name = "jobId") String jobId) throws IOException, ExtenderException {
        File jobResultDir = SandboxedPath.resolve(jobResultLocation, jobId);
        if (jobResultDir.exists()) {
            File jobResult = new File(jobResultDir, BuilderConstants.BUILD_RESULT_FILENAME);
            File errorResult = new File(jobResultDir, BuilderConstants.BUILD_ERROR_FILENAME);
            if (jobResult.exists()) {
                InputStream in = new FileInputStream(jobResult);
                return IOUtils.toByteArray(in);
            } else if (errorResult.exists()) {
                InputStream in = new FileInputStream(errorResult);
                return IOUtils.toByteArray(in);
            }
        }
        return null;
    }

    @GetMapping(path= "/health_report", produces="application/json")
    @ResponseBody
    @CrossOrigin
    public String getHealthReport() {
        return healthReporter.collectHealthReport(remoteBuilderEnabled, remoteBuilderPlatformMappings);
    }

    static boolean ignoreFilename(String path) throws ExtenderException {
        String name = FilenameUtils.getName(path);

        if (name.equals(".DS_Store")) {
            LOGGER.debug("ignoreFilename: .DS_Store");
            return true;
        }
        return false;
    }

    static void validateFilename(String path) throws ExtenderException {
        Matcher m = ExtenderController.FILENAME_RE.matcher(path);
        if (!m.matches() || FILENAME_ARGV_UNSAFE.matcher(path).find()) {
            throw new BuildFailedException(String.format("Filename '%s' is invalid or contains invalid characters", path));
        }
    }

    static void receiveUpload(MultipartHttpServletRequest request, File uploadDirectory) throws IOException, FileUploadException, ExtenderException {
        if (request.getContentLengthLong() > ExtenderController.maxPackageSize ) {
            throw new BuildFailedException(String.format("Build request is too large: %d bytes. Max allowed size is %d bytes.",
                request.getContentLengthLong(), ExtenderController.maxPackageSize));
        }

        if (DM_DEBUG_JOB_UPLOAD != null) {
            LOGGER.info("receiveUpload");
        }

        Map<String, MultipartFile> files = request.getFileMap();

        if (files.size() == 0) {
            throw new BuildFailedException("The build request contained no files!");
        }

        // Parse the request
        for (String key : files.keySet())
        {
            String name = key.replace('\\', File.separatorChar);

            MultipartFile multipartfile = files.get(key);
            if (ignoreFilename(name)) {
                continue;
            }

            validateFilename(name);

            File file = new File(uploadDirectory, name);

            try {
                SandboxedPath.assertWithin(uploadDirectory, file); // in case the name contains "../"
            } catch (BuildFailedException e) {
                throw new BuildFailedException(String.format("Files must be relative to the upload package: '%s'", key));
            }
            if (file.exists()) {
                String msg = String.format("Duplicate file in received zip file: '%s'", name);
                if (DM_DEBUG_JOB_FOLDER == null) {
                    LOGGER.info(msg);
                } else {
                    throw new BuildFailedException(msg);
                }
            }

            Files.createDirectories(file.getParentFile().toPath());

            try (InputStream inputStream = multipartfile.getInputStream()) {
                Files.copy(inputStream, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }

            if (DM_DEBUG_JOB_UPLOAD != null) {
                System.out.printf("    %s\n", file.toPath());
            }
        }

        // check if source code archive presented
        File sourceCodeArchive = new File(uploadDirectory, ExtenderConst.SOURCE_CODE_ARCHIVE_MAGIC_NAME);
        if (sourceCodeArchive.exists()) {
            LOGGER.debug("Source code archive found. Unarchiving...");
            try (InputStream fis = new FileInputStream(sourceCodeArchive)) {
                ZipUtils.unzip(fis, uploadDirectory.toPath());
            } catch (ZipUtils.UnsafeEntryException e) {
                throw new BuildFailedException(e, e.getMessage());
            }
        }
    }

    private boolean isRemotePlatform(final String platform, String platformVersion) {
        return this.remoteBuilderPlatformMappings.containsKey(String.format("%s-%s", platform, platformVersion)) 
            || this.remoteBuilderPlatformMappings.containsKey(String.format("%s-%s", platform, ExtenderController.LATEST));
    }

    private RemoteInstanceConfig getRemoteBuilderConfig(String platform, String platformVersion) throws ExtenderException{
        String fullKey = String.format("%s-%s", platform, platformVersion);
        String fallbackKey = String.format("%s-%s", platform, ExtenderController.LATEST);
        if (this.remoteBuilderPlatformMappings.containsKey(fullKey)) {
            return this.remoteBuilderPlatformMappings.get(fullKey);
        } else if (this.remoteBuilderPlatformMappings.containsKey(fallbackKey)) {
            return this.remoteBuilderPlatformMappings.get(fallbackKey);
        }
        throw new ExtenderException(String.format("No suitable remote builder found for %s", fullKey));
    }
}
