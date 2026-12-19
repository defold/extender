# Application metrics
Below is the table with metrics description that collected inside application. That table doesn't include standard Spring and JVM metrics.

|Metric                            |Type         |Unit         |Description                                                                      |
|----------------------------------|-------------|-------------|---------------------------------------------------------------------------------|
|extender.job.requestSize          |Distribution |Bytes        |Build request payload size                                                       |
|extender.job.zipSize              |Distribution |Bytes        |Archive with build result size                                                   |
|extender.job.cache.uploadSize     |Distribution |Bytes        |How much data was cached during the build                                        |
|extender.job.cache.uploadCount    |Distribution |Files        |How many files were cached during the build                                      |
|extender.job.cache.downloadSize   |Distribution |Bytes        |How much data was pulled from cache during the build                             |
|extender.job.cache.downloadCount  |Distribution |Files        |How many files were pulled from cache during the build                           |
|extender.job.receive              |Timer        |Milliseconds |How long build request was receiving                                             |
|extender.job.sdkDownload          |Timer        |Milliseconds |How long Defold sdk was downloading                                             |
|extender.job.sdk                  |Counter      |Unit         |How many times exact Defold sdk was used for building                            |
|extender.job.gradle.download      |Timer        |Milliseconds |How long Gradle was downloading dependencies                                     |
|extender.job.cocoapods.install    |Timer        |Milliseconds |How long Cocoapods was installing dependencies                                   |
|extender.job.spm.resolve          |Timer        |Milliseconds |How long Swift package dependencies were resolving and building                  |
|extender.job.build                |Timer        |Milliseconds |How long build was                                                               |
|extender.job.remoteBuild          |Timer        |Milliseconds |How long the remote build was                                                    |
|extender.job.zip                  |Timer        |Milliseconds |How long result was zipping                                                      |
|extender.job.write                |Timer        |Milliseconds |How long response with result was sending                                        |
|extender.job.cache.upload         |Timer        |Milliseconds |How long cache uploading operation was                                           |
|extender.job.cache.download       |Timer        |Milliseconds |How long cache downloading operation was                                         |
|extender.build.task               |Counter      |Unit         |How many builds were handled                                                     |
|extender.service.cocoapods.get    |Timer        |Milliseconds |How long Cocoapods dependecies downloading was                                   |
|extender.service.spm.get          |Timer        |Milliseconds |How long Swift package resolution inside the SPM service was                     |
|extender.service.sdk.get.download |Counter      |Unit         |How many times Defold sdk was downloaded                                         |
|extender.service.sdk.get.duration |Timer        |Milliseconds |How long Defold sdk was downloading                                              |
|extender.service.gradle.unpack    |Timer        |Milliseconds |How long Gradle was unpacking dependencies                                       |
|extender.service.gradle.get       |Timer        |Milliseconds |How long Gradle dependencies step was going                                      |
|extender.versionInfo              |Gauge        |Unit         |Always return 1. Labels contains git tag and git commit sha with current version |
|extender.build.target             |Counter      |Unit         |How many build by target was made ('engine', 'plugins', 'library')               |
|extender.service.extensionCache.request|Timer        |Milliseconds |What the extension cache cost an extension, without its compilation and the check of the files it read. The count is the number of requests. Labels: 'platform', 'result' ('direct_hit', 'effective_hit', 'stored', 'not_stored', 'bypass') and 'reason', why an extension was bypassed or its archive was not stored ('flag', 'time_or_include_marker', 'uncovered_header', 'store_failed' and others, 'none' for the other results). Extensions that fail to compile are not counted |
|extender.service.extensionCache.saved|Timer        |Milliseconds |How long the restored archives took to compile when they were stored. Label 'platform' |
|extender.service.extensionCache.error|Counter      |Unit         |Failures of the extension cache, which the builds survive. Label 'operation' ('restore', 'store', 'checksum', 'cleanup') |
|extender.service.extensionCache.size|Gauge        |Bytes        |Size of the extension cache after its last cleanup                               |
|extender.service.remoteBuilder.reconnect|Counter      |Unit         |How many times a request to a remote builder was retried on a fresh connection after a network error. Labels contain the builder host:port and the operation ('build_async', 'job_status', 'job_result') |