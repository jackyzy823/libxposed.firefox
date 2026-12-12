package io.github.libxposed.firefox.verifier

import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Properties
import java.util.zip.ZipFile

data class ApkInfo(
    val file: File,
    val source: String,
    val pgMapHash: String?,
    val proguardUuid: String?,
    val buildId: String?,
    val channelCandidates: List<Pair<String, String>>,
)

object ApkMetadata {
  private val BUILD_ID_REGEX = Regex("20\\d{12}")
  private const val MARKER = "mzbldid\u0000"

  fun obtain(input: String, cacheDir: File): ApkInfo {
    val file: File
    if (input.startsWith("https://") || input.startsWith("http://")) {
      cacheDir.mkdirs()
      val name = input.substringAfterLast('/').ifBlank { "fenix.apk" }
      file = File(cacheDir, name)
      if (!file.exists() || file.length() < 1_000_000) {
        println("Downloading APK: $input")
        val client =
            HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(30))
                .build()
        val request = HttpRequest.newBuilder(URI.create(input)).GET().build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofFile(file.toPath()))
        check(response.statusCode() == 200) {
          "Failed to download APK ($input): HTTP ${response.statusCode()}"
        }
      }
    } else {
      file = File(input)
      require(file.isFile) { "APK not found: $input" }
    }

    ZipFile(file).use { zip ->
      val props = Properties()
      zip.getEntry("assets/build-metadata.properties")?.let { entry ->
        zip.getInputStream(entry).use { props.load(it) }
      }
      val pgMapHash = props.getProperty("r8.pg_map_hash")?.trim()?.takeIf { it.isNotEmpty() }
      val proguardUuid = props.getProperty("proguard.uuid")?.trim()?.takeIf { it.isNotEmpty() }

      var buildId: String? = null
      val xulEntry =
          zip.entries().asSequence().firstOrNull {
            it.name.startsWith("lib/") && it.name.endsWith("/libxul.so")
          }
      if (xulEntry != null) {
        zip.getInputStream(xulEntry).use { inputStream ->
          buildId = scanBuildId(inputStream)
        }
      }

      return ApkInfo(
          file = file,
          source = input,
          pgMapHash = pgMapHash,
          proguardUuid = proguardUuid,
          buildId = buildId,
          channelCandidates = guessChannels(input, file.name),
      )
    }
  }

  /** Streams [input] in small chunks to find the Gecko `mzbldid` build ID annotation. */
  private fun scanBuildId(input: InputStream): String? {
    val marker = MARKER.toByteArray(Charsets.US_ASCII)
    val buffer = ByteArray(64 * 1024)
    var carry = ByteArray(0)
    while (true) {
      val read = input.read(buffer)
      if (read <= 0) return null
      val chunk = ByteArray(carry.size + read)
      System.arraycopy(carry, 0, chunk, 0, carry.size)
      System.arraycopy(buffer, 0, chunk, carry.size, read)
      val idx = indexOf(chunk, marker)
      if (idx >= 0) {
        val start = idx + marker.size
        val end = minOf(chunk.size, start + 64)
        val window = String(chunk, start, end - start, Charsets.US_ASCII)
        BUILD_ID_REGEX.find(window)?.let {
          return it.value
        }
      }
      carry = chunk.takeLast(marker.size + 64).toByteArray()
    }
  }

  private fun indexOf(source: ByteArray, target: ByteArray): Int {
    outer@ for (i in 0..source.size - target.size) {
      for (j in target.indices) {
        if (source[i + j] != target[j]) continue@outer
      }
      return i
    }
    return -1
  }

  private fun guessChannels(input: String, fileName: String): List<Pair<String, String>> {
    val nightly = "mozilla-central" to "fenix-nightly"
    val beta = "mozilla-beta" to "fenix-beta"
    val release = "mozilla-release" to "fenix-release"
    return when {
      "/nightly/" in input || Regex("\\d+\\.\\d+a\\d+").containsMatchIn(fileName) ->
          listOf(nightly, beta, release)
      Regex("\\d+\\.\\d+b\\d+").containsMatchIn(fileName) || "/beta/" in input ->
          listOf(beta, release, nightly)
      else -> listOf(release, beta, nightly)
    }
  }
}
