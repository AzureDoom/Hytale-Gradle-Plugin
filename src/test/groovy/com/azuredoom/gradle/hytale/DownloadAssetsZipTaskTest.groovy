package com.azuredoom.gradle.hytale

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.gradle.testfixtures.ProjectBuilder
import spock.lang.Specification
import spock.lang.TempDir

import java.net.http.HttpRequest
import java.net.http.HttpClient.Redirect
import java.net.http.HttpClient.Version
import java.net.http.WebSocket
import java.security.SecureRandom
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import java.net.http.HttpResponse
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class DownloadAssetsZipTaskTest extends Specification {

	@TempDir
	Path tempDir

	private DownloadAssetsZipTask newTask() {
		def project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build()
		def task = project.tasks.register('downloadAssetsZip', DownloadAssetsZipTask).get()
		task.hytaleVersion.set('1.0.0')
		task.allowLocalFallback.set(false)
		task.retryDelayOverride = { int attempt -> }
		task.patchline.set('release')
		task.oauthBaseUrl.set('https://oauth.example.test')
		task.accountBaseUrl.set('https://account.example.test')
		task.resolvedAssetsWrapper.set(project.layout.projectDirectory.file('build/cache/wrapper.jar'))
		task.resolvedAssetsZip.set(project.layout.projectDirectory.file('build/cache/Assets.zip'))
		task.tokenCacheFile.set(project.layout.projectDirectory.file('build/cache/tokens.json'))
		task
	}

	private static void writeZip(File file, Map<String, byte[]> entries) {
		file.parentFile.mkdirs()
		new ZipOutputStream(file.newOutputStream()).withCloseable { zos ->
			entries.each { name, content ->
				zos.putNextEntry(new ZipEntry(name))
				zos.write(content)
				zos.closeEntry()
			}
		}
	}

	def "uses cached extracted assets zip and exits early"() {
		given:
		def task = newTask()
		writeZip(task.resolvedAssetsZip.get().asFile, ['dummy.txt': 'ok'.bytes])
		HytaleAssetCache.record(task.resolvedAssetsZip.get().asFile, 'release', '1.0.0', 'test')

		def called = false
		task.createHttpClientOverride = {
			called = true
			throw new IllegalStateException('createHttpClient should not be called when cached Assets.zip exists')
		} as Closure<HttpClient>

		when:
		task.download()

		then:
		!called
	}

	def "cache rejects untracked or modified assets and other versions"() {
		given:
		def task = newTask()
		def assets = task.resolvedAssetsZip.get().asFile
		writeZip(assets, ['dummy.txt': 'ok'.bytes])

		assert !HytaleAssetCache.matches(assets, 'release', '1.0.0')

		when:
		HytaleAssetCache.record(assets, 'release', '1.0.0', 'test')

		then:
		HytaleAssetCache.matches(assets, 'release', '1.0.0')
		!HytaleAssetCache.matches(assets, 'prerelease', '1.0.0')
		!HytaleAssetCache.matches(assets, 'release', '1.0.1')

		when:
		writeZip(assets, ['dummy.txt': 'no'.bytes])

		then:
		!HytaleAssetCache.matches(assets, 'release', '1.0.0')
	}

	def "forced refresh bypasses verified cache"() {
		given:
		def task = newTask()
		def assets = task.resolvedAssetsZip.get().asFile
		writeZip(assets, ['dummy.txt': 'ok'.bytes])
		HytaleAssetCache.record(assets, 'release', '1.0.0', 'test')
		task.refreshAssets.set(true)
		task.createHttpClientOverride = { throw new IllegalStateException('download attempted') }

		when:
		task.download()

		then:
		thrown(IllegalStateException)
		HytaleAssetCache.matches(assets, 'release', '1.0.0')
	}

	def "explicit local override bypasses cache without copying it"() {
		given:
		def task = newTask()
		def local = tempDir.resolve('local-Assets.zip').toFile()
		writeZip(local, ['dummy.txt': 'ok'.bytes])
		task.hytaleHomeOverride.set(local.absolutePath)
		task.createHttpClientOverride = { throw new IllegalStateException('unexpected download') }

		when:
		task.download()

		then:
		!task.resolvedAssetsZip.get().asFile.exists()
		local.exists()
	}

	def "refresh token success downloads wrapper and extracts Assets zip"() {
		given:
		def task = newTask()
		def wrapper = tempDir.resolve('remote-wrapper.jar').toFile()
		def innerAssets = tempDir.resolve('inner-assets.zip').toFile()
		writeZip(innerAssets, ['asset.txt': 'hello'.bytes])
		writeZip(wrapper, ['Assets.zip': innerAssets.bytes])

		task.tokenCacheFile.get().asFile.parentFile.mkdirs()
		task.tokenCacheFile.get().asFile.text = '{"refreshToken":"refresh-1"}'

		task.refreshTokenOverride = { HttpClient client, JsonSlurper json, String oauthBaseUrl, Map tokens ->
			[access_token: 'access-1', refresh_token: 'refresh-2']
		}
		task.getJsonOverride = { HttpClient client, String url, String bearerToken ->
			if (url.contains('/game-assets/version/')) {
				return [statusCode: { -> 404 }] as HttpResponse<String>
			}
			fakeJsonResponse('{"url":"https://download.example.test/wrapper.jar"}')
		}
		task.atomicCopyOverride = { File from, File to ->
			to.parentFile.mkdirs()
			Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
		} as Closure<Void>
		task.createHttpClientOverride = {
			fakeHttpClient { req, handler ->
				def tmpFile = task.tempDownloadFileFor(task.resolvedAssetsWrapper.get().asFile)
				tmpFile.parentFile.mkdirs()
				Files.copy(wrapper.toPath(), tmpFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
				[
					statusCode: { -> 200 },
					body      : {
						-> tmpFile.toPath()
					}
				] as HttpResponse<Path>
			}
		}

		when:
		task.download()

		then:
		task.resolvedAssetsZip.get().asFile.exists()
		new ZipFile(task.resolvedAssetsZip.get().asFile).entries().hasMoreElements()
		task.tokenCacheFile.get().asFile.text.contains('refresh-2')
		HytaleAssetCache.matches(task.resolvedAssetsZip.get().asFile, 'release', '1.0.0')
		HytaleAssetCache.metadata(task.resolvedAssetsZip.get().asFile).origin == 'https://account.example.test/game-assets/builds/release/1.0.0.zip'
	}

	def "remote failure honors local fallback configuration"() {
		given:
		def task = newTask()

		task.hytaleHomeOverride.set('')
		task.allowLocalFallback.set(allowed)

		def originalUserHome = System.getProperty('user.home')
		System.setProperty('user.home', tempDir.toString())

		[
			'AppData/Roaming/Hytale/install/release/latest/Assets.zip',
			'Library/Application Support/Hytale/install/release/latest/Assets.zip',
			'.var/app/com.hypixel.HytaleLauncher/data/Hytale/install/release/latest/Assets.zip',
			'.local/share/Hytale/install/release/latest/Assets.zip'
		].each { relativePath ->
			def localAssets = new File(tempDir.toFile(), relativePath)
			writeZip(localAssets, ['asset.txt': 'fallback'.bytes])
		}

		task.createHttpClientOverride = {
			fakeHttpClient { req, handler ->
				throw new UnsupportedOperationException('unused')
			}
		}

		task.startDeviceFlowOverride = { HttpClient client, JsonSlurper json, String oauthBaseUrl ->
			[access_token: 'access-1', refresh_token: 'refresh-1']
		}

		task.getJsonOverride = ({ HttpClient client, String url, String bearerToken ->
			throw new GradleException('lookup failed')
		} as Closure)

		when:
		def failure = null
		try {
			task.download()
		} catch (GradleException e) {
			failure = e
		}

		then:
		def assets = task.resolvedAssetsZip.get().asFile
		(failure == null) == allowed
		assets.exists() == allowed
		!HytaleAssetCache.matches(assets, 'release', '1.0.0')
		!allowed || HytaleAssetCache.integrityMatches(assets, 'release', '1.0.0')
		!allowed || HytaleAssetCache.metadata(assets).source == 'local'
		allowed || failure?.message?.contains('Automatic local fallback is disabled')

		cleanup:
		if (originalUserHome != null) {
			System.setProperty('user.home', originalUserHome)
		} else {
			System.clearProperty('user.home')
		}

		where:
		allowed << [true, false]
	}

	def "fails when wrapper does not contain Assets zip"() {
		given:
		def task = newTask()
		def wrapper = tempDir.resolve('bad-wrapper.jar').toFile()
		writeZip(wrapper, ['not-assets.txt': 'oops'.bytes])
		task.hytaleHomeOverride.set('')

		task.startDeviceFlowOverride = { HttpClient client, JsonSlurper json, String oauthBaseUrl ->
			[access_token: 'access-1', refresh_token: 'refresh-1']
		}
		task.getJsonOverride = { HttpClient client, String url, String bearerToken ->
			if (url.contains('/game-assets/version/')) {
				return [statusCode: { -> 404 }] as HttpResponse<String>
			}
			fakeJsonResponse('{"url":"https://download.example.test/wrapper.jar"}')
		}
		task.createHttpClientOverride = {
			fakeHttpClient { req, handler ->
				def tmpFile = task.tempDownloadFileFor(task.resolvedAssetsWrapper.get().asFile)
				tmpFile.parentFile.mkdirs()
				Files.copy(wrapper.toPath(), tmpFile.toPath(), StandardCopyOption.REPLACE_EXISTING)

				[
					statusCode: { -> 200 },
					body      : {
						-> tmpFile.toPath()
					}
				] as HttpResponse<Path>
			}
		}

		when:
		task.download()

		then:
		def ex = thrown(GradleException)
		ex.message.contains('Automatic local fallback is disabled')
		ex.cause != null
		ex.cause.message.contains('Wrapper did not contain Assets.zip')
		!task.resolvedAssetsZip.get().asFile.exists()
	}

	def "fails when explicit local override does not contain Assets zip"() {
		given:
		def task = newTask()
		task.hytaleHomeOverride.set(tempDir.resolve('no-local-hytale').toString())
		task.createHttpClientOverride = {
			throw new IllegalStateException('unexpected download')
		}

		when:
		task.download()

		then:
		def ex = thrown(GradleException)
		ex.message.contains('Explicit hytale_home override does not contain Assets.zip')
		!task.resolvedAssetsZip.get().asFile.exists()
	}

	def "reports HTTP error from asset wrapper endpoint without caching it"() {
		given:
		def task = newTask()
		task.hytaleHomeOverride.set('')
		task.startDeviceFlowOverride = { HttpClient client, JsonSlurper json, String oauthBaseUrl ->
			[access_token: 'access-1', refresh_token: 'refresh-1']
		}
		task.getJsonOverride = { HttpClient client, String url, String bearerToken ->
			if (url.contains('/game-assets/version/')) {
				return [statusCode: { -> 404 }] as HttpResponse<String>
			}
			fakeJsonResponse('{"url":"https://download.example.test/wrapper.jar"}')
		}
		task.createHttpClientOverride = {
			fakeHttpClient { req, handler ->
				def tmpFile = task.tempDownloadFileFor(task.resolvedAssetsWrapper.get().asFile)
				tmpFile.parentFile.mkdirs()
				tmpFile.text = 'Access denied'
				[statusCode: { -> 403 }] as HttpResponse<File>
			}
		}

		when:
		task.download()

		then:
		def ex = thrown(GradleException)
		ex.message.contains('Asset wrapper download failed with HTTP 403')
		!task.resolvedAssetsZip.get().asFile.exists()
		!task.resolvedAssetsWrapper.get().asFile.exists()
	}

	def "retries failed wrapper with fresh lookup and alternate patchline"() {
		given:
		def task = newTask()
		task.patchline.set('prerelease')
		def inner = tempDir.resolve('inner.zip').toFile()
		def wrapper = tempDir.resolve('good.jar').toFile()
		writeZip(inner, ['asset.txt': 'hello'.bytes])
		writeZip(wrapper, ['Assets.zip': inner.bytes])
		def lookups = []
		def downloads = []
		task.startDeviceFlowOverride = { client, json, oauth ->
			[access_token: 'access-1', refresh_token: 'refresh-1']
		}
		task.getJsonOverride = { client, url, token ->
			if (url.contains('/game-assets/version/')) {
				return [statusCode: { -> 404 }] as HttpResponse<String>
			}
			lookups << url
			if (url.contains('/prerelease/')) {
				return [statusCode: { -> 403 }] as HttpResponse<String>
			}
			fakeJsonResponse("{\"url\":\"https://download.example.test/wrapper-${lookups.size()}.jar\"}")
		}
		task.createHttpClientOverride = {
			fakeHttpClient { req, handler ->
				downloads << req.uri().toString()
				def target = task.tempDownloadFileFor(task.resolvedAssetsWrapper.get().asFile)
				target.parentFile.mkdirs()
				if (downloads.size() == 1) {
					target.text = 'Not found'
					return [statusCode: { -> 404 }] as HttpResponse<File>
				}
				Files.copy(wrapper.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
				[statusCode: { -> 200 }] as HttpResponse<File>
			}
		}

		when:
		task.download()

		then:
		lookups.size() == 3
		downloads == [
			'https://download.example.test/wrapper-1.jar',
			'https://download.example.test/wrapper-3.jar'
		]
		HytaleAssetCache.matches(task.resolvedAssetsZip.get().asFile, 'prerelease', '1.0.0')
	}

	def "failed refresh preserves verified cache and stops after three attempts"() {
		given:
		def task = newTask()
		def assets = task.resolvedAssetsZip.get().asFile
		def wrapper = task.resolvedAssetsWrapper.get().asFile
		writeZip(assets, ['asset.txt': 'old'.bytes])
		writeZip(wrapper, ['Assets.zip': assets.bytes])
		def oldHash = HytaleAssetCache.sha256(wrapper)
		HytaleAssetCache.record(assets, 'release', '1.0.0', 'old')
		task.refreshAssets.set(true)
		int attempts = 0
		def delays = []
		task.retryDelayOverride = { int attempt -> delays << attempt }
		task.startDeviceFlowOverride = { client, json, oauth -> [access_token: 'access-1'] }
		task.getJsonOverride = { client, url, token ->
			if (url.contains('/game-assets/version/')) {
				return [statusCode: { -> 404 }] as HttpResponse<String>
			}
			attempts++
			fakeJsonResponse('{"url":"https://download.example.test/wrapper.jar"}')
		}
		task.createHttpClientOverride = {
			fakeHttpClient { req, handler ->
				def target = task.tempDownloadFileFor(wrapper)
				target.parentFile.mkdirs()
				target.text = 'Unavailable'
				[statusCode: { -> 503 }] as HttpResponse<File>
			}
		}

		when:
		task.download()

		then:
		def ex = thrown(GradleException)
		ex.message.contains('HTTP 503')
		attempts == 3
		delays == [1, 2]
		HytaleAssetCache.matches(assets, 'release', '1.0.0')
		HytaleAssetCache.metadata(assets).origin == 'old'
		HytaleAssetCache.sha256(wrapper) == oldHash
		!task.tempDownloadFileFor(wrapper).exists()
	}

	def "legacy assets are recovered only as unverified fallback"() {
		given:
		def task = newTask()
		task.allowLocalFallback.set(true)
		def assets = task.resolvedAssetsZip.get().asFile
		writeZip(assets, ['asset.txt': 'legacy'.bytes])
		def originalUserHome = System.getProperty('user.home')
		System.setProperty('user.home', tempDir.toString())

		when:
		def recovered = task.recoverLocalAssets(assets, 'release', '1.0.0')

		then:
		recovered
		HytaleAssetCache.integrityMatches(assets, 'release', '1.0.0')
		!HytaleAssetCache.matches(assets, 'release', '1.0.0')
		HytaleAssetCache.metadata(assets).source == 'legacy'

		cleanup:
		System.setProperty('user.home', originalUserHome)
	}

	def "manifest resolution uses the advertised archive and validates its checksum"() {
		given:
		def task = newTask()
		def wrapper = tempDir.resolve('manifest-wrapper.jar').toFile()
		def inner = tempDir.resolve('manifest-inner.zip').toFile()
		writeZip(inner, ['asset.txt': 'hello'.bytes])
		writeZip(wrapper, ['Assets.zip': inner.bytes])
		def expectedHash = validChecksum ? HytaleAssetCache.sha256(wrapper) : '0' * 64
		def requests = []
		def downloads = []
		def manifestLookup = 'https://account.example.test/game-assets/version/release.json'
		def manifestUrl = 'https://download.example.test/manifest.json?signature=manifest'
		def archiveLookup = 'https://account.example.test/game-assets/packages/actual-build.zip'
		def archiveUrl = 'https://download.example.test/actual-build.zip?signature=archive'
		task.startDeviceFlowOverride = { client, json, oauth -> [access_token: 'access-1'] }
		task.getJsonOverride = { client, url, token ->
			requests << [url, token]
			if (url == manifestLookup) {
				return fakeJsonResponse(JsonOutput.toJson([url: manifestUrl]))
			}
			if (url == manifestUrl) {
				return fakeJsonResponse(JsonOutput.toJson([version: '1.0.0', download_url: 'packages/actual-build.zip', sha256: expectedHash]))
			}
			assert url == archiveLookup
			return fakeJsonResponse(JsonOutput.toJson([url: archiveUrl]))
		}
		task.createHttpClientOverride = {
			fakeHttpClient { req, handler ->
				downloads << req.uri().toString()
				assert !req.headers().firstValue('Authorization').present
				def target = task.tempDownloadFileFor(task.resolvedAssetsWrapper.get().asFile)
				target.parentFile.mkdirs()
				Files.copy(wrapper.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
				[statusCode: { -> 200 }] as HttpResponse<File>
			}
		}

		when:
		GradleException failure = null
		try {
			task.download()
		} catch (GradleException e) {
			failure = e
		}

		then:
		requests == [
			[manifestLookup, 'access-1'],
			[manifestUrl, null],
			[archiveLookup, 'access-1']
		] * (validChecksum ? 1 : 3)
		downloads == [archiveUrl] * (validChecksum ? 1 : 3)
		(failure == null) == validChecksum
		validChecksum || failure.message.contains('SHA-256 does not match Hytale manifest')
		task.resolvedAssetsZip.get().asFile.exists() == validChecksum
		task.resolvedAssetsWrapper.get().asFile.exists() == validChecksum
		!validChecksum || HytaleAssetCache.metadata(task.resolvedAssetsZip.get().asFile).origin == archiveLookup

		where:
		validChecksum << [true, false]
	}

	def "manifest version mismatch uses exact requested historical build"() {
		given:
		def task = newTask()
		def wrapper = tempDir.resolve('historical-wrapper.jar').toFile()
		def inner = tempDir.resolve('historical-inner.zip').toFile()
		writeZip(inner, ['asset.txt': 'historical'.bytes])
		writeZip(wrapper, ['Assets.zip': inner.bytes])
		def manifestLookup = 'https://account.example.test/game-assets/version/release.json'
		def manifestUrl = 'https://download.example.test/manifest.json'
		def historicalLookup = 'https://account.example.test/game-assets/builds/release/1.0.0.zip'
		def historicalUrl = 'https://download.example.test/historical.zip'
		def requests = []
		task.startDeviceFlowOverride = { client, json, oauth -> [access_token: 'access-1'] }
		task.getJsonOverride = { client, url, token ->
			requests << [url, token]
			if (url == manifestLookup) {
				return fakeJsonResponse(JsonOutput.toJson([url: manifestUrl]))
			}
			if (url == manifestUrl) {
				return fakeJsonResponse('{"version":"2.0.0","download_url":"packages/newer.zip","sha256":"unused"}')
			}
			assert url == historicalLookup
			return fakeJsonResponse(JsonOutput.toJson([url: historicalUrl]))
		}
		task.createHttpClientOverride = {
			fakeHttpClient { req, handler ->
				assert req.uri().toString() == historicalUrl
				def target = task.tempDownloadFileFor(task.resolvedAssetsWrapper.get().asFile)
				target.parentFile.mkdirs()
				Files.copy(wrapper.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
				[statusCode: { -> 200 }] as HttpResponse<File>
			}
		}

		when:
		task.download()

		then:
		requests == [
			[manifestLookup, 'access-1'],
			[manifestUrl, null],
			[historicalLookup, 'access-1']
		]
		HytaleAssetCache.metadata(task.resolvedAssetsZip.get().asFile).origin == historicalLookup
	}

	private static HttpClient fakeHttpClient(Closure sendImpl) {
		return new HttpClient() {
					@Override
					Optional<CookieHandler> cookieHandler() {
						Optional.empty()
					}

					@Override
					Optional<Duration> connectTimeout() {
						Optional.of(Duration.ofSeconds(30))
					}

					@Override
					Redirect followRedirects() {
						Redirect.NORMAL
					}

					@Override
					Optional<ProxySelector> proxy() {
						Optional.empty()
					}

					@Override
					SSLContext sslContext() {
						SSLContext ctx = SSLContext.getInstance('TLS')
						ctx.init(null, null, new SecureRandom())
						ctx
					}

					@Override
					SSLParameters sslParameters() {
						new SSLParameters()
					}

					@Override
					Optional<Authenticator> authenticator() {
						Optional.empty()
					}

					@Override
					Version version() {
						Version.HTTP_1_1
					}

					@Override
					Optional<Executor> executor() {
						Optional.empty()
					}

					@Override
					<T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
						(HttpResponse<T>) sendImpl.call(request, responseBodyHandler)
					}

					@Override
					<T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
						CompletableFuture.completedFuture((HttpResponse<T>) sendImpl.call(request, responseBodyHandler))
					}

					@Override
					<T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler, HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
						CompletableFuture.completedFuture((HttpResponse<T>) sendImpl.call(request, responseBodyHandler))
					}

					@Override
					WebSocket.Builder newWebSocketBuilder() {
						throw new UnsupportedOperationException('unused')
					}
				}
	}

	private static HttpResponse<String> fakeJsonResponse(String body) {
		[
			statusCode: { -> 200 },
			body      : {
				-> body
			}
		] as HttpResponse<String>
	}
}