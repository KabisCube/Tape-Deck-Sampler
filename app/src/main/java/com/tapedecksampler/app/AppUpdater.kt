package com.tapedecksampler.app

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class AppUpdater(private val context: Context, private val onInstallFailed: (String) -> Unit) {
	class Release(val version: String, val notes: String, val apkUrl: String)
	class NoteLine(val text: String, val heading: Boolean)

	private var listening = false

	private val statusReceiver = object : BroadcastReceiver() {
		override fun onReceive(receiverContext: Context, intent: Intent) {
			when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
				PackageInstaller.STATUS_PENDING_USER_ACTION -> confirmationIntent(intent)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
				PackageInstaller.STATUS_SUCCESS -> {}
				PackageInstaller.STATUS_FAILURE_ABORTED -> onInstallFailed("Update cancelled")
				else -> onInstallFailed("Update failed: " + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error"))
			}
		}
	}

	fun currentVersion(): String = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"

	fun newerReleases(): List<Release> {
		val current = currentVersion()
		val releases = JSONArray(open(RELEASES_URL).inputStream.bufferedReader().use { it.readText() })
		val newer = ArrayList<Release>()
		for (i in 0 until releases.length()) {
			val release = releases.getJSONObject(i)
			if (release.optBoolean("draft")) continue
			val version = release.optString("tag_name").removePrefix("v")
			val apkUrl = apkUrl(release) ?: continue
			if (compareVersions(version, current) > 0) newer.add(Release(version, release.optString("body").trim(), apkUrl))
		}
		return newer.sortedWith { a, b -> compareVersions(b.version, a.version) }
	}

	fun install(release: Release, onProgress: (Int) -> Unit) {
		val installer = context.packageManager.packageInstaller
		val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
		params.setAppPackageName(context.packageName)
		val sessionId = installer.createSession(params)
		val session = installer.openSession(sessionId)
		try {
			val connection = open(release.apkUrl)
			val totalBytes = connection.contentLengthLong
			connection.inputStream.use { input ->
				session.openWrite(APK_NAME, 0, totalBytes).use { output ->
					val buffer = ByteArray(BUFFER_BYTES)
					var writtenBytes = 0L
					var shownPercent = -1
					while (true) {
						val count = input.read(buffer)
						if (count < 0) break
						output.write(buffer, 0, count)
						writtenBytes += count
						val percent = if (totalBytes > 0) (writtenBytes * 100 / totalBytes).toInt() else 0
						if (percent != shownPercent) { shownPercent = percent; onProgress(percent) }
					}
					session.fsync(output)
				}
			}
			val statusIntent = Intent(INSTALL_STATUS_ACTION).setPackage(context.packageName)
			val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
			session.commit(PendingIntent.getBroadcast(context, sessionId, statusIntent, flags).intentSender)
			session.close()
		} catch (e: Exception) {
			session.abandon()
			throw e
		}
	}

	fun startListening() {
		if (listening) return
		val filter = IntentFilter(INSTALL_STATUS_ACTION)
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) context.registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
		else registerLegacyReceiver(filter)
		listening = true
	}

	fun stopListening() {
		if (!listening) return
		context.unregisterReceiver(statusReceiver)
		listening = false
	}

	@SuppressLint("UnspecifiedRegisterReceiverFlag")
	private fun registerLegacyReceiver(filter: IntentFilter) {
		context.registerReceiver(statusReceiver, filter, OWN_APP_PERMISSION, null)
	}

	private fun confirmationIntent(intent: Intent): Intent? =
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
		else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)

	private fun apkUrl(release: JSONObject): String? {
		val assets = release.optJSONArray("assets") ?: return null
		for (i in 0 until assets.length()) {
			val asset = assets.getJSONObject(i)
			if (asset.optString("name").endsWith(".apk")) return asset.optString("browser_download_url")
		}
		return null
	}

	private fun open(url: String): HttpURLConnection {
		val connection = URL(url).openConnection() as HttpURLConnection
		connection.connectTimeout = TIMEOUT_MILLIS
		connection.readTimeout = TIMEOUT_MILLIS
		connection.setRequestProperty("User-Agent", USER_AGENT)
		connection.setRequestProperty("Accept", if (url == RELEASES_URL) "application/vnd.github+json" else "application/octet-stream")
		if (connection.responseCode != HttpURLConnection.HTTP_OK) throw java.io.IOException("GitHub answered " + connection.responseCode)
		return connection
	}

	companion object {
		private const val RELEASES_URL = "https://api.github.com/repos/KabisCube/Tape-Deck-Sampler/releases"
		private const val USER_AGENT = "TapeDeckSampler"
		private const val INSTALL_STATUS_ACTION = "com.tapedecksampler.app.INSTALL_STATUS"
		private const val OWN_APP_PERMISSION = "com.tapedecksampler.app.permission.CAPTURE_EVENTS"
		private const val APK_NAME = "update.apk"
		private const val BUFFER_BYTES = 64 * 1024
		private const val TIMEOUT_MILLIS = 15_000
		private const val BULLET = "- "

		fun compareVersions(first: String, second: String): Int {
			val firstParts = first.split(".").map { it.toIntOrNull() ?: 0 }
			val secondParts = second.split(".").map { it.toIntOrNull() ?: 0 }
			for (i in 0 until maxOf(firstParts.size, secondParts.size)) {
				val difference = firstParts.getOrElse(i) { 0 } - secondParts.getOrElse(i) { 0 }
				if (difference != 0) return difference
			}
			return 0
		}

		fun noteLines(releases: List<Release>, width: Int): List<NoteLine> {
			val lines = ArrayList<NoteLine>()
			for (release in releases) {
				lines.add(NoteLine("V" + release.version, true))
				val notes = release.notes.lines().filter { it.isNotBlank() }.ifEmpty { listOf("No notes for this version.") }
				for (note in notes) wrapNote(note.trim(), width, lines)
			}
			return lines
		}

		private fun wrapNote(note: String, width: Int, lines: MutableList<NoteLine>) {
			val indent = if (note.startsWith(BULLET)) " ".repeat(BULLET.length) else ""
			val row = StringBuilder()
			for (word in note.split(" ")) {
				if (row.isNotEmpty() && row.length + word.length + 1 > width) {
					lines.add(NoteLine(row.toString(), false))
					row.setLength(0)
					row.append(indent)
				}
				if (row.isNotEmpty() && row.toString() != indent) row.append(' ')
				row.append(word)
			}
			if (row.isNotBlank()) lines.add(NoteLine(row.toString(), false))
		}
	}
}
