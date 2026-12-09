package com.azuredoom.gradle.hytale

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.work.DisableCachingByDefault
import java.net.http.HttpResponse.BodyHandler
import java.net.http.HttpResponse.BodySubscriber
import java.net.http.HttpResponse.ResponseInfo
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.WritableByteChannel
import java.nio.file.StandardOpenOption
import java.nio.file.AtomicMoveNotSupportedException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Duration
import org.gradle.api.logging.Logger
import java.util.zip.ZipFile

@DisableCachingByDefault(because = "Downloads authenticated remote assets and may fall back to machine-local installs")
abstract class DownloadAssetsZipTask extends DefaultTask {
	@Input abstract Property<String> getHytaleVersion()
	@Input abstract Property<String> getPatchline()
	@Input abstract Property<String> getOauthBaseUrl()
	@Input abstract Property<String> getAccountBaseUrl()

	@Input
	@Optional
	abstract Property<String> getHytaleHomeOverride()

	@Internal abstract RegularFileProperty getResolvedAssetsZip()
	@Internal abstract RegularFileProperty getResolvedAssetsWrapper()
	@Internal abstract RegularFileProperty getTokenCacheFile()
	@Input abstract Property<Boolean> getRefreshAssets()
	@Input abstract Property<Boolean> getAllowLocalFallback()

	DownloadAssetsZipTask() {
		refreshAssets.convention(false)
		allowLocalFallback.convention(true)
		outputs.upToDateWhen { false }
	}

	@Internal
	transient Closure<HttpClient> createHttpClientOverride

	@Internal
	transient Closure<Map> refreshTokenOverride

	@Internal
	transient Closure<Map> startDeviceFlowOverride

	@Internal
	transient Closure<HttpResponse<String>> getJsonOverride

	@Internal
	transient Closure<Void> atomicCopyOverride

	@Internal
	transient Closure<Void> retryDelayOverride

	protected void waitForRetry(int attempt) {
		if (retryDelayOverride != null) {
			retryDelayOverride.call(attempt)
			return
		}
		Thread.sleep(2000L * attempt)
	}

	private static boolean retryableStatus(int status, boolean wrapper) {
		return status == 408 || status == 404 || status == 429 ||
				(status >= 500 && status <= 599) || (wrapper && status == 403)
	}

	protected HttpClient createHttpClient() {
		if (createHttpClientOverride != null) {
			return (HttpClient) createHttpClientOverride.call()
		}

		HttpClient.newBuilder()
				.followRedirects(HttpClient.Redirect.NORMAL)
				.connectTimeout(Duration.ofSeconds(30))
				.build()
	}

	protected static Map loadTokens(File tokenFile, JsonSlurper json) {
		if (!tokenFile.exists()) {
			return null
		}
		def parsed = json.parse(tokenFile)
		[
			access_token : parsed.accessToken ?: parsed.access_token,
			refresh_token: parsed.refreshToken ?: parsed.refresh_token
		]
	}

	protected static void saveTokens(File tokenFile, Map tokenMap) {
		tokenFile.text = JsonOutput.prettyPrint(JsonOutput.toJson([
			accessToken : tokenMap.access_token,
			refreshToken: tokenMap.refresh_token
		]))
	}

	protected Map refreshToken(HttpClient client, JsonSlurper json, String oauthBaseUrl, Map tokens) {
		if (refreshTokenOverride != null) {
			return (Map) refreshTokenOverride.call(client, json, oauthBaseUrl, tokens)
		}

		def response = postForm(client, "${oauthBaseUrl}/oauth2/token", [
			client_id    : 'hytale-downloader',
			grant_type   : 'refresh_token',
			refresh_token: tokens.refresh_token
		])
		if (response.statusCode() < 200 || response.statusCode() >= 300) {
			throw new GradleException("Refresh token failed with HTTP ${response.statusCode()}")
		}
		def parsed = json.parseText(response.body())
		[
			access_token : parsed.access_token,
			refresh_token: parsed.refresh_token ?: tokens.refresh_token
		]
	}

	protected Map startDeviceFlow(HttpClient client, JsonSlurper json, String oauthBaseUrl) {
		if (startDeviceFlowOverride != null) {
			return (Map) startDeviceFlowOverride.call(client, json, oauthBaseUrl)
		}

		def deviceResp = postForm(client, "${oauthBaseUrl}/oauth2/device/auth", [
			client_id: 'hytale-downloader',
			scope    : 'auth:downloader'
		])
		if (deviceResp.statusCode() < 200 || deviceResp.statusCode() >= 300) {
			throw new GradleException("Device auth start failed with HTTP ${deviceResp.statusCode()}")
		}

		def codeResponse = json.parseText(deviceResp.body())
		def verificationUri = codeResponse.verification_uri?.toString()
		def userCode = codeResponse.user_code?.toString()
		def deviceCode = codeResponse.device_code?.toString()
		def verificationUriComplete = codeResponse.verification_uri_complete?.toString()
		long intervalMillis = ((codeResponse.interval ?: 5) as Number).longValue() * 1000L

		if (!verificationUri || !userCode || !deviceCode) {
			throw new GradleException('Device auth response was missing required fields')
		}

		def completeUrl = verificationUriComplete ?: "${verificationUri}?user_code=${URLEncoder.encode(userCode, 'UTF-8')}"

		logger.lifecycle("""\
Starting OAuth device code flow...
===================================================================
Click to authenticate:
${completeUrl}

Or manually:
${verificationUri}
Code: ${userCode}
===================================================================
""".stripIndent().trim())

		long deadline = System.currentTimeMillis() + (100L * 1000L)
		Exception lastError = null
		while (System.currentTimeMillis() < deadline) {
			try {
				def tokenResp = postForm(client, "${oauthBaseUrl}/oauth2/token", [
					client_id  : 'hytale-downloader',
					device_code: deviceCode,
					grant_type : 'urn:ietf:params:oauth:grant-type:device_code'
				])
				if (tokenResp.statusCode() >= 200 && tokenResp.statusCode() < 300) {
					def parsed = json.parseText(tokenResp.body())
					return [
						access_token : parsed.access_token,
						refresh_token: parsed.refresh_token
					]
				}
			} catch (Exception e) {
				lastError = e
			}
			sleep(intervalMillis)
		}

		throw new GradleException('Timed out waiting for device auth to complete', lastError)
	}

	protected static HttpResponse<String> postForm(HttpClient client, String url, Map form) {
		def encoded = form.collect { k, v ->
			"${URLEncoder.encode(k as String, 'UTF-8')}=${URLEncoder.encode(v as String, 'UTF-8')}"
		}.join('&')

		def request = HttpRequest.newBuilder()
				.uri(URI.create(url))
				.timeout(Duration.ofSeconds(60))
				.header('Content-Type', 'application/x-www-form-urlencoded')
				.POST(HttpRequest.BodyPublishers.ofString(encoded))
				.build()

		client.send(request, HttpResponse.BodyHandlers.ofString())
	}

	protected HttpResponse<String> getJson(HttpClient client, String url, String bearerToken) {
		if (getJsonOverride != null) {
			return (HttpResponse<String>) getJsonOverride.call(client, url, bearerToken)
		}

		def request = HttpRequest.newBuilder()
				.uri(URI.create(url))
				.timeout(Duration.ofSeconds(60))
				.GET()
		if (bearerToken != null) {
			request.header('Authorization', "Bearer ${bearerToken}")
		}
		client.send(request.build(), HttpResponse.BodyHandlers.ofString())
	}

	private static String signedDownloadUrl(JsonSlurper json, HttpResponse<String> response) {
		def value = json.parseText(response.body()).url?.toString()
		if (!value) {
			throw new GradleException('Asset lookup did not return a signed URL')
		}
		URI uri
		try {
			uri = URI.create(value)
		} catch (IllegalArgumentException ignored) {
			throw new GradleException('Asset lookup returned an invalid signed URL')
		}
		if (!'https'.equalsIgnoreCase(uri.scheme) || !uri.host || uri.userInfo || uri.fragment) {
			throw new GradleException('Asset lookup returned an invalid HTTPS signed URL')
		}
		return value
	}

	private Map resolveAssetManifest(HttpClient client, JsonSlurper json, String account, String remotePatchline, String version, String token) {
		String manifestLookup = "${account}/game-assets/version/${remotePatchline}.json"
		logger.lifecycle("Trying Hytale asset manifest lookup: ${manifestLookup}")
		def lookup = getJson(client, manifestLookup, token)
		int status = lookup.statusCode()
		if (status == 403 || status == 404) {
			logger.lifecycle("Asset manifest lookup returned HTTP ${status}; trying exact-version build lookup")
			return null
		}
		if (status < 200 || status >= 300) {
			throw new GradleException("Asset manifest lookup failed with HTTP ${status}")
		}
		def response = getJson(client, signedDownloadUrl(json, lookup), null)
		status = response.statusCode()
		if (status < 200 || status >= 300) {
			throw new GradleException("Signed asset manifest download failed with HTTP ${status}")
		}
		def manifest = json.parseText(response.body())
		String manifestVersion = manifest.version?.toString()
		if (!manifestVersion) {
			throw new GradleException('Asset manifest did not contain a version')
		}
		if (manifestVersion != version) {
			logger.lifecycle("Hytale asset manifest advertises a different version; trying exact-version build lookup for ${version}")
			return null
		}
		String archivePath = manifest.download_url?.toString()
		String checksum = manifest.sha256?.toString()
		if (!archivePath || !(archivePath ==~ /[A-Za-z0-9._-]+(\/[A-Za-z0-9._-]+)*/) || archivePath.split('/').any { it == '.' || it == '..' }) {
			throw new GradleException('Asset manifest did not contain a valid relative archive path')
		}
		if (!checksum || !(checksum ==~ /[0-9a-fA-F]{64}/)) {
			throw new GradleException('Asset manifest did not contain a valid SHA-256 checksum')
		}
		logger.lifecycle("Resolved Hytale asset manifest for ${remotePatchline}/${version}")
		return [lookupUrl: "${account}/game-assets/${archivePath}".toString(), sha256: checksum.toLowerCase(Locale.ROOT)]
	}

	protected static void validateZipFile(File zipPath, String description) {
		ZipFile zip = null
		try {
			zip = new ZipFile(zipPath)
			if (!zip.entries().hasMoreElements()) {
				throw new GradleException("${description} has no entries")
			}
		} finally {
			zip?.close()
		}
	}

	protected void atomicCopy(File from, File to) {
		if (atomicCopyOverride != null) {
			atomicCopyOverride.call(from, to)
			return
		}

		Files.createDirectories(to.parentFile.toPath())
		Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
	}

	protected static void deleteIfExistsQuietly(File file, Logger logger = null) {
		if (file == null) {
			return
		}

		try {
			Files.deleteIfExists(file.toPath())
		} catch (Exception e) {
			logger?.info("Failed to delete temporary file ${file}: ${e.message}")
		}
	}

	protected File tempDownloadFileFor(File finalFile) {
		def safeName = finalFile.name.replaceAll(/[^A-Za-z0-9._-]/, '_')
		return new File(new File(temporaryDir, 'downloads'), safeName + '.part')
	}

	protected void cleanupTemporaryDownloadFiles(File wrapper, File assetsZip) {
		// Clean up stale files created by older versions that wrote .part files beside the outputs.
		deleteIfExistsQuietly(new File(wrapper.parentFile, wrapper.name + '.part'), logger)
		deleteIfExistsQuietly(new File(assetsZip.parentFile, assetsZip.name + '.part'), logger)

		// Clean up the current task's temporary download location too.
		deleteIfExistsQuietly(tempDownloadFileFor(wrapper), logger)
		deleteIfExistsQuietly(tempDownloadFileFor(assetsZip), logger)
	}

	protected void atomicMoveIntoPlace(File from, File to) {
		Files.createDirectories(to.parentFile.toPath())
		try {
			Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
		} catch (AtomicMoveNotSupportedException ignored) {
			Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
		}
	}

	protected boolean hasHytaleHomeOverride() {
		def override = hytaleHomeOverride.present ? hytaleHomeOverride.get() : null
		return override != null && override.trim().length() > 0
	}

	protected File resolveLocalAssetsZip(String patchline) {
		def override = hytaleHomeOverride.present
				? hytaleHomeOverride.get()?.trim()
				: null

		if (override) {
			def overriddenAssets = HytaleAssetsResolver.findAssetsZip(
					new File(override),
					patchline
					)

			if (overriddenAssets != null) {
				logger.lifecycle(
						"Resolved Hytale Assets.zip from hytaleHomeOverride: " +
						"${overriddenAssets.absolutePath}"
						)
			} else {
				logger.info(
						"No Assets.zip found under hytaleHomeOverride: ${override}"
						)
			}

			return overriddenAssets
		}

		def userHome = new File(System.getProperty('user.home'))
		def osName = System.getProperty('os.name', '').toLowerCase(Locale.ROOT)

		def possibleHomes = []

		if (osName.contains('win')) {
			possibleHomes << new File(userHome, 'AppData/Roaming/Hytale')
		} else if (osName.contains('mac') || osName.contains('darwin')) {
			possibleHomes << new File(userHome, 'Library/Application Support/Hytale')
		} else if (osName.contains('linux') ||
				osName.contains('nux') ||
				osName.contains('nix')) {
			possibleHomes << new File(
					userHome,
					'.var/app/com.hypixel.HytaleLauncher/data/Hytale'
					)
			possibleHomes << new File(
					userHome,
					'.local/share/Hytale'
					)
		}

		logger.info("Searching Hytale installation roots: ${possibleHomes*.absolutePath}")

		for (File possibleHome : possibleHomes) {
			def localAssets = HytaleAssetsResolver.findAssetsZip(
					possibleHome,
					patchline
					)

			if (localAssets != null) {
				logger.lifecycle(
						"Resolved local Hytale Assets.zip: ${localAssets.absolutePath}"
						)
				return localAssets
			}
		}

		return null
	}


	protected boolean recoverLocalAssets(File assetsZip, String patch, String version) {
		if (!allowLocalFallback.get()) {
			return false
		}
		if (HytaleAssetCache.matches(assetsZip, patch, version)) {
			return false
		}
		logger.lifecycle('Searching local Hytale install for Assets.zip fallback...')
		def temporary = tempDownloadFileFor(assetsZip)
		try {
			def local = resolveLocalAssetsZip(patch)
			if (local != null) {
				if (local.canonicalFile != assetsZip.canonicalFile) {
					atomicCopy(local, temporary)
					validateZipFile(temporary, 'Local Assets.zip fallback')
					HytaleAssetCache.record(temporary, patch, version, local.absolutePath, 'local')
					atomicMoveIntoPlace(temporary, assetsZip)
					atomicMoveIntoPlace(HytaleAssetCache.metadataFile(temporary), HytaleAssetCache.metadataFile(assetsZip))
				} else {
					validateZipFile(assetsZip, 'Local Assets.zip fallback')
					HytaleAssetCache.record(assetsZip, patch, version, local.absolutePath, 'local')
				}
				logger.warn("Using local Hytale assets fallback for ${patch}/${version}; actual asset version is unverified: ${local}")
				return true
			}
		} catch (Exception e) {
			logger.warn("Local Hytale asset fallback failed (${e.class.simpleName})")
		} finally {
			deleteIfExistsQuietly(temporary, logger)
			deleteIfExistsQuietly(HytaleAssetCache.metadataFile(temporary), logger)
		}
		if (!refreshAssets.get()) {
			def info = HytaleAssetCache.metadata(assetsZip)
			if (info.source in ['local', 'legacy'] && HytaleAssetCache.integrityMatches(assetsZip, patch, version)) {
				logger.warn("Using cached ${info.source} Hytale assets for ${patch}/${version}; actual asset version is unverified")
				return true
			}
			if (assetsZip.isFile() && !HytaleAssetCache.metadataFile(assetsZip).exists()) {
				try {
					validateZipFile(assetsZip, 'Legacy cached Assets.zip')
					HytaleAssetCache.record(assetsZip, patch, version, assetsZip.absolutePath, 'legacy')
					logger.warn("Using legacy cached Hytale assets for ${patch}/${version}; actual asset version is unverified")
					return true
				} catch (Exception e) {
					logger.warn("Legacy asset cache recovery failed (${e.class.simpleName})")
				}
			}
		}
		return false
	}

	@TaskAction
	void download() {
		def version = hytaleVersion.get()
		def patch = patchline.get()
		def oauth = oauthBaseUrl.get()
		def account = accountBaseUrl.get()
		def wrapper = resolvedAssetsWrapper.get().asFile
		def assetsZip = resolvedAssetsZip.get().asFile
		def tokenFile = tokenCacheFile.get().asFile

		logger.lifecycle("Resolving Hytale assets for version ${version} on patchline ${patch}")

		wrapper.parentFile.mkdirs()
		assetsZip.parentFile.mkdirs()
		tokenFile.parentFile.mkdirs()

		cleanupTemporaryDownloadFiles(wrapper, assetsZip)

		if (hasHytaleHomeOverride()) {
			def localAssetsZip = resolveLocalAssetsZip(patch)
			if (localAssetsZip == null) {
				throw new GradleException('Explicit hytale_home override does not contain Assets.zip')
			}
			validateZipFile(localAssetsZip, 'Explicit Assets.zip override')
			logger.warn("Using explicit Assets.zip override; verify it matches ${patch}/${version}: ${localAssetsZip}")
			return
		}

		if (!refreshAssets.get() && HytaleAssetCache.matches(assetsZip, patch, version)) {
			logger.lifecycle("Using verified cached Hytale assets: ${assetsZip}")
			return
		}
		logger.lifecycle("Refreshing Hytale asset cache for ${patch}/${version}")

		def json = new JsonSlurper()

		def client = createHttpClient()
		try {
			Map tokens = loadTokens(tokenFile, json)
			Map activeTokens = null

			if (tokens?.refresh_token) {
				try {
					logger.lifecycle('Refreshing cached Hytale OAuth token...')
					activeTokens = refreshToken(client, json, oauth, tokens)
					logger.lifecycle('Refreshed cached Hytale OAuth tokens')
				} catch (Exception e) {
					logger.lifecycle("Cached token refresh failed, starting device auth: ${e.message}")
				}
			}

			if (activeTokens == null) {
				logger.lifecycle('Starting Hytale OAuth authentication...')
				activeTokens = startDeviceFlow(client, json, oauth)
				logger.lifecycle('Completed Hytale OAuth authentication')
			}

			if (!activeTokens?.access_token) {
				throw new GradleException('Did not obtain a valid Hytale access token')
			}

			if (activeTokens.refresh_token) {
				saveTokens(tokenFile, activeTokens)
			}

			Exception remoteFailure = null
			def remotePatchlines = patch in ['prerelease', 'pre-release'] ? ['pre-release', 'prerelease'] : [patch]
			def eligible = new ArrayList<String>(remotePatchlines)
			def tmpWrapper = tempDownloadFileFor(wrapper)
			def tmpAssetsZip = tempDownloadFileFor(assetsZip)
			String successfulLookup = null
			String knownManifestChecksum = null

			for (int attempt = 1; attempt <= 3 && !eligible.isEmpty(); attempt++) {
				if (attempt > 1) {
					logger.lifecycle("Retrying Hytale asset download (attempt ${attempt}/3) with fresh lookup URLs")
					waitForRetry(attempt - 1)
				}
				for (String remotePatchline : new ArrayList<String>(eligible)) {
					String lookupUrl = "${account}/game-assets/builds/${remotePatchline}/${version}.zip"
					deleteIfExistsQuietly(tmpWrapper, logger)
					deleteIfExistsQuietly(tmpAssetsZip, logger)
					try {
						def manifest = resolveAssetManifest(client, json, account, remotePatchline, version, activeTokens.access_token as String)
						if (manifest != null) {
							lookupUrl = manifest.lookupUrl
							knownManifestChecksum = manifest.sha256
						}
						logger.lifecycle("Trying Hytale asset lookup URL: ${lookupUrl}")
						def lookup = getJson(client, lookupUrl, activeTokens.access_token as String)
						int lookupStatus = lookup.statusCode()
						if (lookupStatus < 200 || lookupStatus >= 300) {
							if (!retryableStatus(lookupStatus, false)) {
								eligible.remove(remotePatchline)
							}
							throw new GradleException("Asset bundle lookup failed with HTTP ${lookupStatus} for remote patchline '${remotePatchline}'")
						}
						def bundleUrl = signedDownloadUrl(json, lookup)
						logger.lifecycle('Downloading Hytale asset wrapper zip. This may take a while...')
						def response = client.send(
								HttpRequest.newBuilder().uri(URI.create(bundleUrl))
								.timeout(Duration.ofMinutes(30)).GET().build(),
								progressFileBodyHandler(tmpWrapper, 'Downloading Hytale asset wrapper zip', 5000L))
						int status = response.statusCode()
						if (status < 200 || status >= 300) {
							if (!retryableStatus(status, true)) {
								eligible.remove(remotePatchline)
							}
							throw new GradleException("Asset wrapper download failed with HTTP ${status} (${tmpWrapper.length()} bytes received). Verify pre-release asset access and retry with a fresh download URL.")
						}
						try {
							validateZipFile(tmpWrapper, 'Downloaded asset wrapper')
						} catch (Exception ignored) {
							throw new GradleException("Asset wrapper endpoint returned HTTP ${status} but the ${tmpWrapper.length()}-byte response is not a valid non-empty ZIP")
						}
						if (knownManifestChecksum != null) {
							logger.lifecycle('Validating Hytale asset wrapper against manifest SHA-256...')
							if (HytaleAssetCache.sha256(tmpWrapper) != knownManifestChecksum) {
								throw new GradleException('Downloaded asset wrapper SHA-256 does not match Hytale manifest')
							}
						}
						logger.lifecycle('Extracting Assets.zip from downloaded wrapper...')
						new ZipFile(tmpWrapper).withCloseable { zipFile ->
							def innerEntry = zipFile.getEntry('Assets.zip')
							if (innerEntry == null) {
								throw new GradleException('Wrapper did not contain Assets.zip')
							}
							tmpAssetsZip.withOutputStream { os ->
								zipFile.getInputStream(innerEntry).withStream { ins -> os << ins }
							}
						}
						validateZipFile(tmpAssetsZip, 'Extracted Assets.zip')
						successfulLookup = lookupUrl
						break
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt()
						throw e
					} catch (Exception e) {
						remoteFailure = e instanceof GradleException ? e : new GradleException("Asset request or extraction failed (${e.class.simpleName})")
						logger.lifecycle("Hytale asset attempt ${attempt}/3 failed for '${remotePatchline}': ${remoteFailure.message}")
					}
				}
				if (successfulLookup != null) {
					break
				}
			}

			if (successfulLookup != null) {
				HytaleAssetCache.record(tmpAssetsZip, patch, version, successfulLookup)
				try {
					atomicMoveIntoPlace(tmpWrapper, wrapper)
					atomicMoveIntoPlace(tmpAssetsZip, assetsZip)
					atomicMoveIntoPlace(HytaleAssetCache.metadataFile(tmpAssetsZip), HytaleAssetCache.metadataFile(assetsZip))
				} finally {
					deleteIfExistsQuietly(HytaleAssetCache.metadataFile(tmpAssetsZip), logger)
				}
				logger.lifecycle("Cached extracted Hytale assets zip at ${assetsZip} (${BasicUtils.formatBytes(assetsZip.length())})")
				return
			}

			if (recoverLocalAssets(assetsZip, patch, version)) {
				return
			}
			def fallbackMessage = allowLocalFallback.get() ? 'No usable local fallback was found or an existing verified cache was preserved.' : 'Automatic local fallback is disabled.'
			throw new GradleException(
					"Failed to resolve Hytale assets for ${patch}/${version}. Remote failure: ${remoteFailure?.message}. ${fallbackMessage} Use -Phytale_home=/path/to/Assets.zip to explicitly select matching local assets.",
					remoteFailure)

		} finally {
			client.close()
			cleanupTemporaryDownloadFiles(wrapper, assetsZip)
		}
	}

	protected BodyHandler<File> progressFileBodyHandler(File destination, String label, long logIntervalMillis = 7500L) {
		return { ResponseInfo responseInfo ->
			OptionalLong contentLength = responseInfo.headers().firstValueAsLong('Content-Length')
			new ProgressFileBodySubscriber(destination, label, contentLength, logIntervalMillis, logger)
		} as BodyHandler<File>
	}

	protected static class ProgressFileBodySubscriber implements BodySubscriber<File> {
		private final File destination
		private final String label
		private final OptionalLong contentLength
		private final long logIntervalMillis
		private final Logger logger
		private final CompletableFuture<File> result = new CompletableFuture<>()

		private Flow.Subscription subscription
		private WritableByteChannel channel
		private long downloadedBytes = 0L
		private long lastLogMillis = 0L
		private long startedMillis = System.currentTimeMillis()

		ProgressFileBodySubscriber(
		File destination,
		String label,
		OptionalLong contentLength,
		long logIntervalMillis,
		Logger logger
		) {
			this.destination = destination
			this.label = label
			this.contentLength = contentLength
			this.logIntervalMillis = logIntervalMillis
			this.logger = logger
		}

		@Override
		CompletionStage<File> getBody() {
			return result
		}

		@Override
		void onSubscribe(Flow.Subscription subscription) {
			this.subscription = subscription
			Files.createDirectories(destination.parentFile.toPath())
			channel = Channels.newChannel(Files.newOutputStream(
					destination.toPath(),
					StandardOpenOption.CREATE,
					StandardOpenOption.TRUNCATE_EXISTING,
					StandardOpenOption.WRITE
					))

			if (contentLength.present) {
				logger.lifecycle("${label}: starting download (${BasicUtils.formatBytes(contentLength.asLong)})")
			} else {
				logger.lifecycle("${label}: starting download")
			}

			lastLogMillis = System.currentTimeMillis()
			subscription.request(1)
		}

		@Override
		void onNext(List<ByteBuffer> items) {
			try {
				for (ByteBuffer item : items) {
					downloadedBytes += item.remaining()
					while (item.hasRemaining()) {
						channel.write(item)
					}
				}

				logProgress(false)
				subscription.request(1)
			} catch (Throwable t) {
				closeQuietly()
				result.completeExceptionally(t)
				subscription.cancel()
			}
		}

		@Override
		void onError(Throwable throwable) {
			closeQuietly()
			result.completeExceptionally(throwable)
		}

		@Override
		void onComplete() {
			closeQuietly()
			logProgress(true)
			result.complete(destination)
		}

		private void logProgress(boolean force) {
			long now = System.currentTimeMillis()
			if (!force && now - lastLogMillis < logIntervalMillis) {
				return
			}

			lastLogMillis = now

			if (contentLength.present && contentLength.asLong > 0L) {
				long totalBytes = contentLength.asLong
				double percent = (downloadedBytes * 100D) / totalBytes
				logger.lifecycle(
						"${label}: downloaded ${BasicUtils.formatBytes(downloadedBytes)} / ${BasicUtils.formatBytes(totalBytes)} " +
						String.format(Locale.ROOT, '(%.1f%%)', percent)
						)
			} else {
				long elapsedMillis = now - startedMillis
				long elapsedSeconds = Math.max(1L, elapsedMillis.intdiv(1000L) as long)
				long bytesPerSecond = downloadedBytes.intdiv(elapsedSeconds) as long

				logger.lifecycle(
						"${label}: downloaded ${BasicUtils.formatBytes(downloadedBytes)} " +
						"(${BasicUtils.formatBytes(bytesPerSecond)}/s)"
						)
			}
		}

		private void closeQuietly() {
			try {
				channel?.close()
			} catch (Exception ignored) {
			}
		}
	}
}