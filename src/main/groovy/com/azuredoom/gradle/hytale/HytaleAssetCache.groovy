package com.azuredoom.gradle.hytale

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

final class HytaleAssetCache {
	private HytaleAssetCache() {}

	static File metadataFile(File assets) {
		new File(assets.parentFile, assets.name + '.metadata.json')
	}

	static String sha256(File file) {
		def digest = MessageDigest.getInstance('SHA-256')
		file.withInputStream { stream ->
			byte[] buffer = new byte[1024 * 1024]
			int count
			while ((count = stream.read(buffer)) != -1) {
				digest.update(buffer, 0, count)
			}
		}
		return digest.digest().encodeHex().toString()
	}

	static Map metadata(File assets) {
		try {
			def result = new JsonSlurper().parse(metadataFile(assets))
			return result instanceof Map ? result : [:]
		} catch (Exception ignored) {
			return [:]
		}
	}

	static boolean matches(File assets, String patchline, String version) {
		def source = metadata(assets).source
		return (source == null || source == 'remote') && integrityMatches(assets, patchline, version)
	}

	static boolean integrityMatches(File assets, String patchline, String version) {
		try {
			def info = metadata(assets)
			if (!assets.isFile() || info.patchline != patchline || info.version != version || info.size != assets.length()) {
				return false
			}
			return new ZipFile(assets).withCloseable { zip ->
				zip.entries().hasMoreElements() && info.sha256 == sha256(assets)
			}
		} catch (Exception ignored) {
			return false
		}
	}

	static void record(File assets, String patchline, String version, String origin, String source = 'remote') {
		def target = metadataFile(assets)
		def temporary = Files.createTempFile(target.parentFile.toPath(), 'assets-metadata-', '.tmp')
		try {
			Files.writeString(temporary, JsonOutput.toJson([
				patchline: patchline, version: version, origin: origin, source: source,
				size: assets.length(), sha256: sha256(assets)
			]))
			try {
				Files.move(temporary, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
			} catch (AtomicMoveNotSupportedException ignored) {
				Files.move(temporary, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
			}
		} finally {
			Files.deleteIfExists(temporary)
		}
	}
}
