package io.github.libxposed.firefox.verifier

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.zip.GZIPInputStream

data class MappingSource(
    val branch: String,
    val flavor: String,
    val namespace: String,
    val signingTaskId: String,
    val buildTaskId: String,
    val artifactUrl: String,
)

object TaskclusterMapping {
  private const val TC_BASE = "https://firefox-ci-tc.services.mozilla.com"

  private val client: HttpClient =
      HttpClient.newBuilder()
          .followRedirects(HttpClient.Redirect.ALWAYS)
          .connectTimeout(Duration.ofSeconds(30))
          .build()

  fun loadMapping(
      apk: ApkInfo,
      interestingClasses: Set<String>,
      localMappingFile: File?,
      allowNetwork: Boolean,
  ): Pair<MappingSource?, R8Mapping?> {
    if (localMappingFile != null) {
      println("Using local mapping file: ${localMappingFile.path}")
      FileReader(localMappingFile).use { fr ->
        val mapping = R8Mapping.parse(fr.buffered(), apk.pgMapHash, interestingClasses)
        verifyHash(apk, mapping)
        return null to mapping
      }
    }

    if (!allowNetwork) {
      println("Network disabled (--offline); skipping Taskcluster mapping verification")
      return null to null
    }

    val buildId = apk.buildId
    if (buildId == null || buildId.length != 14) {
      println("Could not extract Gecko build ID from libxul.so; trying latest index only")
    }
    val datePath =
        buildId?.let { "${it.substring(0, 4)}.${it.substring(4, 6)}.${it.substring(6, 8)}.$it" }

    for ((index, candidate) in apk.channelCandidates.withIndex()) {
      val (branch, flavor) = candidate
      val namespaces = mutableListOf<String>()
      if (datePath != null) {
        namespaces.add("gecko.v2.$branch.pushdate.$datePath.mobile.$flavor")
      }
      if (index == 0 || datePath == null) {
        namespaces.add("gecko.v2.$branch.latest.mobile.$flavor")
      }

      for (namespace in namespaces) {
        val signingTaskIds = listIndexTasks(namespace)
        if (signingTaskIds.isEmpty()) continue
        for (signingTaskId in signingTaskIds) {
          val signingTask = getJson("$TC_BASE/api/queue/v1/task/$signingTaskId") ?: continue
          val buildTaskIds = linkedSetOf<String>()
          signingTask.getAsJsonArray("dependencies")?.forEach {
            buildTaskIds.add(it.asString)
          }
          val groupId = signingTask.get("taskGroupId")?.asString
          if (groupId != null) {
            buildTaskIds.addAll(findBuildTasksInGroup(groupId))
          }

          for (buildTaskId in buildTaskIds) {
            if (!hasMappingArtifact(buildTaskId)) continue
            val artifactUrl =
                "$TC_BASE/api/queue/v1/task/$buildTaskId/artifacts/public/build/mapping.txt"
            print("Checking mapping from build task $buildTaskId ($branch)... ")
            val mapping =
                try {
                  streamMapping(artifactUrl, apk.pgMapHash, interestingClasses)
                } catch (e: MappingHashMismatchException) {
                  println("SKIP ($e)")
                  null
                } ?: continue
            verifyHash(apk, mapping)
            println("MATCH (pg_map_hash verified)")
            return MappingSource(
                branch = branch,
                flavor = flavor,
                namespace = namespace,
                signingTaskId = signingTaskId,
                buildTaskId = buildTaskId,
                artifactUrl = artifactUrl,
            ) to mapping
          }
        }
      }
    }

    println("No matching Taskcluster mapping.txt found for ${apk.file.name}")
    return null to null
  }

  private fun verifyHash(apk: ApkInfo, mapping: R8Mapping) {
    val expected = apk.pgMapHash
    if (expected != null) {
      check(mapping.pgMapHash == expected.lowercase()) {
        "Mapping hash mismatch: APK expects $expected but mapping has ${mapping.pgMapHash}"
      }
    }
  }

  private fun streamMapping(
      url: String,
      expectedHash: String?,
      interestingClasses: Set<String>,
  ): R8Mapping? {
    val request =
        HttpRequest.newBuilder(URI.create(url))
            .header("Accept-Encoding", "gzip")
            .timeout(Duration.ofMinutes(5))
            .GET()
            .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
    if (response.statusCode() != 200) {
      response.body().close()
      return null
    }
    val encoding = response.headers().firstValue("Content-Encoding").orElse("").lowercase()
    val raw = response.body()
    val decoded = if ("gzip" in encoding) GZIPInputStream(raw.buffered()) else raw
    return try {
      val reader = BufferedReader(InputStreamReader(decoded, StandardCharsets.UTF_8), 64 * 1024)
      R8Mapping.parse(reader, expectedHash, interestingClasses)
    } catch (e: MappingHashMismatchException) {
      throw e
    } finally {
      try {
        raw.close()
      } catch (_: Throwable) {}
    }
  }

  private fun listIndexTasks(namespace: String): List<String> {
    // Exact leaf namespaces (e.g. pushdate.<date>.<buildId>.mobile.fenix-*) use singular /task/.
    getJson("$TC_BASE/api/index/v1/task/$namespace")?.get("taskId")?.asString?.let {
      return listOf(it)
    }
    // Parent namespaces (e.g. latest.mobile) use plural /tasks/ to list children.
    val json = getJson("$TC_BASE/api/index/v1/tasks/$namespace") ?: return emptyList()
    val arr = json.getAsJsonArray("tasks") ?: return emptyList()
    return arr.mapNotNull { el -> el.asJsonObject.get("taskId")?.asString }
  }

  private fun findBuildTasksInGroup(groupId: String): List<String> {
    val json = getJson("$TC_BASE/api/queue/v1/task-group/$groupId/list?limit=1000") ?: return emptyList()
    val arr = json.getAsJsonArray("tasks") ?: return emptyList()
    val result = mutableListOf<String>()
    for (el in arr) {
      val obj = el.asJsonObject
      val name = obj.getAsJsonObject("task")?.getAsJsonObject("metadata")?.get("name")?.asString
      if (name != null && name.startsWith("build-apk-")) {
        obj.getAsJsonObject("status")?.get("taskId")?.asString?.let { result.add(it) }
      }
    }
    return result
  }

  private fun hasMappingArtifact(taskId: String): Boolean {
    val json = getJson("$TC_BASE/api/queue/v1/task/$taskId/artifacts") ?: return false
    val arr = json.getAsJsonArray("artifacts") ?: return false
    return arr.any { it.asJsonObject.get("name")?.asString == "public/build/mapping.txt" }
  }

  private fun getJson(url: String): JsonObject? {
    return try {
      val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build()
      val response = client.send(request, HttpResponse.BodyHandlers.ofString())
      if (response.statusCode() != 200) null
      else JsonParser.parseString(response.body()).asJsonObject
    } catch (_: Throwable) {
      null
    }
  }
}
