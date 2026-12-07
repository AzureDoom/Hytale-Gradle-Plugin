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

	@OutputFile abstract RegularFileProperty getResolvedAssetsZip()
	@OutputFile abstract RegularFileProperty getResolvedAssetsWrapper()
	@Internal abstract RegularFileProperty getTokenCacheFile()
	@Input abstract Property<Boolean> getRefreshAssets()

	DownloadAssetsZipTask() {
		refreshAssets.convention(false)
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
			client_id    : 'hytale-server',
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
			client_id: 'hytale-server',
			scope    : 'openid offline auth:server'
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
					client_id  : 'hytale-server',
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
				.header('Authorization', "Bearer ${bearerToken}")
				.build()

		client.send(request, HttpResponse.BodyHandlers.ofString())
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
		Files.deleteIfExists(HytaleAssetCache.metadataFile(assetsZip).toPath())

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
			try {
				def remotePatchlines = patch == 'prerelease'
						? ['prerelease', 'pre-release']
						: [patch]

				HttpResponse<String> assetLookupResp = null
				String assetLookupUrl = null
				Exception lastLookupFailure = null

				for (String remotePatchline : remotePatchlines) {
					assetLookupUrl = "${account}/game-assets/builds/${remotePatchline}/${version}.zip"

					logger.lifecycle("Trying Hytale asset lookup URL: ${assetLookupUrl}")

					try {
						def response = getJson(
								client,
								assetLookupUrl,
								activeTokens.access_token as String
								)

						if (response.statusCode() >= 200 && response.statusCode() < 300) {
							assetLookupResp = response
							break
						}

						logger.lifecycle(
								"Asset lookup returned HTTP ${response.statusCode()} " +
								"for remote patchline '${remotePatchline}'"
								)

						lastLookupFailure = new GradleException(
								"Asset bundle lookup failed with HTTP ${response.statusCode()} " +
								"from ${assetLookupUrl}"
								)
					} catch (Exception e) {
						lastLookupFailure = e
						logger.lifecycle(
								"Asset lookup failed for remote patchline " +
								"'${remotePatchline}': ${e.message}"
								)
					}
				}

				if (assetLookupResp == null) {
					throw lastLookupFailure ?: new GradleException(
					"Asset lookup failed for patchline aliases ${remotePatchlines}"
					)
				}

				def assetLookup = json.parseText(assetLookupResp.body())
				def bundleUrl = assetLookup.url?.toString()
				if (!bundleUrl) {
					throw new GradleException('Asset bundle lookup did not return a download url')
				}

				def tmpWrapper = tempDownloadFileFor(wrapper)
				deleteIfExistsQuietly(tmpWrapper, logger)

				logger.lifecycle("Downloading Hytale asset wrapper zip. This may take a while...")
				try {
					def downloadResp = client.send(
							HttpRequest.newBuilder()
							.uri(URI.create(bundleUrl))
							.timeout(Duration.ofMinutes(30))
							.GET()
							.build(),
							progressFileBodyHandler(tmpWrapper, 'Downloading Hytale asset wrapper zip', 5000L)
							)

					if (downloadResp.statusCode() < 200 || downloadResp.statusCode() >= 300) {
						throw new GradleException("Asset wrapper download failed with HTTP ${downloadResp.statusCode()}")
					}

					if (!tmpWrapper.exists() || tmpWrapper.length() == 0) {
						throw new GradleException('Downloaded asset wrapper is empty')
					}

					logger.lifecycle("Downloaded Hytale asset wrapper zip: ${BasicUtils.formatBytes(tmpWrapper.length())}")

					validateZipFile(tmpWrapper, 'Downloaded asset wrapper')
					atomicMoveIntoPlace(tmpWrapper, wrapper)
				} finally {
					deleteIfExistsQuietly(tmpWrapper, logger)
				}

				logger.lifecycle("Extracting Assets.zip from downloaded wrapper...")

				def zipFile = new ZipFile(wrapper)
				try {
					def innerEntry = zipFile.getEntry('Assets.zip')
					if (innerEntry == null) {
						def sample = zipFile.entries().toList().take(20)*.name
						throw new GradleException("Wrapper did not contain Assets.zip. Found entries: ${sample}")
					}

					def tmpAssetsZip = tempDownloadFileFor(assetsZip)
					deleteIfExistsQuietly(tmpAssetsZip, logger)
					try {
						tmpAssetsZip.withOutputStream { os ->
							zipFile.getInputStream(innerEntry).withStream { ins -> os << ins }
						}

						logger.lifecycle("Validating extracted Assets.zip...")
						validateZipFile(tmpAssetsZip, 'Extracted Assets.zip')

						atomicMoveIntoPlace(tmpAssetsZip, assetsZip)
					} finally {
						deleteIfExistsQuietly(tmpAssetsZip, logger)
					}
				} finally {
					zipFile.close()
				}

				HytaleAssetCache.record(assetsZip, patch, version, assetLookupUrl)
				logger.lifecycle("Cached extracted Hytale assets zip at ${assetsZip} (${BasicUtils.formatBytes(assetsZip.length())})")
				return
			} catch (Exception e) {
				remoteFailure = e
			}

			throw new GradleException(
			"Failed to resolve Hytale assets for ${patch}/${version}. Automatic local fallback is disabled because the launcher Assets.zip version cannot be verified. Use -Phytale_home=/path/to/Assets.zip to explicitly select matching local assets.",
			remoteFailure
			)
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