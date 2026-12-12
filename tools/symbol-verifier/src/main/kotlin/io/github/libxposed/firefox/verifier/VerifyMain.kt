package io.github.libxposed.firefox.verifier

import com.google.gson.GsonBuilder
import java.io.File
import kotlin.system.exitProcess
import org.luckypray.dexkit.DexKitBridge

private data class Options(
    val inputs: List<String>,
    val mappingFile: File?,
    val offline: Boolean,
    val json: Boolean,
    val cacheDir: File,
)

private fun parseArgs(args: Array<String>): Options {
  val inputs = mutableListOf<String>()
  var mappingFile: File? = null
  var offline = false
  var json = false
  var cacheDir = File("build/verify-cache")

  var i = 0
  while (i < args.size) {
    when (val arg = args[i]) {
      "--mapping" -> {
        mappingFile = File(args.getOrNull(++i) ?: usage("Missing path after --mapping"))
      }
      "--offline" -> offline = true
      "--json" -> json = true
      "--cache-dir" -> {
        cacheDir = File(args.getOrNull(++i) ?: usage("Missing path after --cache-dir"))
      }
      "-h", "--help" -> usage("", exitCode = 0)
      else -> {
        if (arg.startsWith("-")) usage("Unknown option: $arg")
        inputs.add(arg)
      }
    }
    i++
  }
  if (inputs.isEmpty()) usage("Provide at least one APK file or URL")
  if (mappingFile != null && inputs.size > 1) {
    usage("--mapping can only be used when verifying a single APK")
  }
  return Options(inputs, mappingFile, offline, json, cacheDir)
}

private fun usage(message: String, exitCode: Int = 1): Nothing {
  if (message.isNotEmpty()) System.err.println(message)
  println(
      """
      Usage: verify.sh [options] <apk-path-or-url> [<apk-path-or-url> ...]

      Verifies the module's DexKit symbol resolution against a Fenix APK and, when available,
      cross-checks every resolved class/method/field against Mozilla Taskcluster's R8 mapping.txt
      (matched cryptographically via the APK's r8.pg_map_hash and Gecko mzbldid build ID).

      Options:
        --mapping <file>     Use a local R8 mapping.txt instead of fetching from Taskcluster
        --offline            Do not access Taskcluster (structural checks only)
        --json               Print machine-readable JSON report
        --cache-dir <dir>    Cache directory for downloaded APKs (default: build/verify-cache)
        -h, --help           Show this help

      Environment:
        DEXKIT_JAR           Path to host-built DexKit JVM jar (auto-detected / built by verify.sh)
        DEXKIT_NATIVE_DIR    Directory containing host libdexkit.so / libdexkit.dylib
      """
          .trimIndent()
  )
  exitProcess(exitCode)
}

fun main(args: Array<String>) {
  System.loadLibrary("dexkit")
  val opts = parseArgs(args)
  val reports = mutableListOf<VerificationReport>()

  for (input in opts.inputs) {
    try {
      val apk = ApkMetadata.obtain(input, opts.cacheDir)
      val (source, mapping) =
          TaskclusterMapping.loadMapping(
              apk = apk,
              interestingClasses = SymbolVerifier.INTERESTING_CLASSES,
              localMappingFile = opts.mappingFile,
              allowNetwork = !opts.offline,
          )
      val report =
          DexKitBridge.create(apk.file.path).use { bridge ->
            SymbolVerifier.verify(bridge, apk, source, mapping)
          }
      reports.add(report)
      if (!opts.json) printReport(report, source)
    } catch (t: Throwable) {
      System.err.println("ERROR verifying $input: ${t.message ?: t}")
      t.printStackTrace(System.err)
      reports.add(
          VerificationReport(
              apkName = input,
              obfuscated = true,
              buildId = null,
              apkPgMapHash = null,
              mappingHash = null,
              mappingBuildTask = null,
              checks = listOf(CheckResult("fatal", input, t.toString(), "no exception", false)),
              warnings = emptyList(),
              resolverErrors = listOf(t.toString()),
          )
      )
    }
  }

  if (opts.json) {
    println(GsonBuilder().setPrettyPrinting().create().toJson(reports))
  } else {
    val failed = reports.count { !it.passed }
    println("============================================================")
    println("SUMMARY: ${reports.size - failed}/${reports.size} APK(s) PASSED")
  }
  exitProcess(if (reports.all { it.passed }) 0 else 1)
}

private fun printReport(report: VerificationReport, source: MappingSource?) {
  println("============================================================")
  println("APK: ${report.apkName}")
  println("Mode: ${if (report.obfuscated) "OBFUSCATED (DexKit)" else "NON-OBFUSCATED (canonical names)"}")
  println("Gecko Build ID: ${report.buildId ?: "unknown"}")
  if (report.apkPgMapHash != null) {
    val hashStatus =
        when (report.mappingHash) {
          null -> "NOT VERIFIED (no mapping file)"
          report.apkPgMapHash -> "MATCH"
          else -> "MISMATCH"
        }
    println("R8 pg_map_hash: ${report.apkPgMapHash} [$hashStatus]")
  }
  if (source != null) {
    println("Taskcluster build task: ${source.buildTaskId} (${source.branch}/${source.flavor})")
    println("  ${source.artifactUrl}")
  }

  var lastCategory = ""
  for (check in report.checks) {
    if (check.category != lastCategory) {
      lastCategory = check.category
      println("-- ${check.category} --")
    }
    val status = if (check.ok) "PASS" else "FAIL"
    println("  [$status] ${check.symbol}")
    println("         resolved: ${check.resolved}")
    if (!check.ok || check.detail.isNotEmpty()) {
      println("         expected: ${check.expected}")
    }
    if (check.detail.isNotEmpty()) {
      println("         detail:   ${check.detail}")
    }
  }
  report.warnings.forEach { println("  [WARN] $it") }
  report.resolverErrors.forEach { println("  [ERROR] $it") }
  val passedCount = report.checks.count { it.ok }
  println(
      "RESULT: ${if (report.passed) "PASS" else "FAIL"} ($passedCount/${report.checks.size} checks)"
  )
}
