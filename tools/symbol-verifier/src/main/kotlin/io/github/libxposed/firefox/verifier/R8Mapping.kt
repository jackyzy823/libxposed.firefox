package io.github.libxposed.firefox.verifier

import java.io.BufferedReader

class MappingHashMismatchException(message: String) : IllegalStateException(message)

data class MappedClass(
    val originalName: String,
    val obfuscatedName: String,
)

data class MappedField(
    val originalClass: String,
    val originalName: String,
    val originalType: String,
    val obfuscatedClass: String,
    val obfuscatedName: String,
)

data class MappedMethod(
    val originalClass: String,
    val originalName: String,
    val originalReturnType: String,
    val originalParams: List<String>,
    val obfuscatedClass: String,
    val obfuscatedName: String,
    val residualSignature: String?,
    val isOutermost: Boolean,
)

/**
 * Streaming parser for R8 mapping files (format v2.x).
 *
 * Only entries belonging to [interestingClasses] are retained in memory, so a 220 MB Fenix mapping
 * file is processed with only a few MB of heap.
 *
 * R8 groups consecutive method lines with the same `start:end` source range. A group can contain
 * both inline call frames (inner frames first, outermost frame last for a given obfuscated name)
 * and distinct one-line/synthetic methods that happen to share the same range. We therefore keep
 * all entries for interesting classes and mark the last entry per obfuscated name in each group as
 * [MappedMethod.isOutermost]; callers disambiguate overloads using residual JVM signatures and
 * parameter types.
 */
class R8Mapping private constructor(
    val pgMapHash: String?,
    val classesByObfuscated: Map<String, MappedClass>,
    val fieldsByObfuscated: Map<Pair<String, String>, MappedField>,
    val methodsByObfuscated: Map<Pair<String, String>, List<MappedMethod>>,
) {
  companion object {
    private val CLASS_REGEX = Regex("""^(\S+) -> ([^:]+):$""")
    private val FIELD_REGEX = Regex("""^    ([^:\s]+) (\S+) -> (\S+)$""")
    private val METHOD_REGEX = Regex("""^    (\d+):(\d+):(.+?) -> (\S+)$""")
    private val HASH_REGEX = Regex("""^# pg_map_hash: SHA-256 ([0-9a-fA-F]+)""")

    fun parse(
        reader: BufferedReader,
        expectedPgMapHash: String?,
        interestingClasses: Set<String>,
    ): R8Mapping {
      var pgMapHash: String? = null
      var checkedHash = false
      val classes = mutableMapOf<String, MappedClass>()
      val fields = mutableMapOf<Pair<String, String>, MappedField>()
      val methods = mutableMapOf<Pair<String, String>, MutableList<MappedMethod>>()

      var currentOriginalClass: String? = null
      var currentObfClass: String? = null

      var groupRange: String? = null
      val groupEntries = mutableListOf<MappedMethod>()

      fun flushGroup() {
        if (groupEntries.isEmpty()) return
        val lastIndexForName = mutableMapOf<String, Int>()
        groupEntries.forEachIndexed { idx, m -> lastIndexForName[m.obfuscatedName] = idx }
        groupEntries.forEachIndexed { idx, m ->
          if (m.originalClass in interestingClasses) {
            val entry = m.copy(isOutermost = lastIndexForName[m.obfuscatedName] == idx)
            methods.getOrPut(entry.obfuscatedClass to entry.obfuscatedName) { mutableListOf() }
                .add(entry)
          }
        }
        groupEntries.clear()
        groupRange = null
      }

      reader.useLines { lines ->
        for (line in lines) {
          if (!checkedHash) {
            val hm = HASH_REGEX.find(line)
            if (hm != null) {
              pgMapHash = hm.groupValues[1].lowercase()
              checkedHash = true
              if (expectedPgMapHash != null && pgMapHash != expectedPgMapHash.lowercase()) {
                throw MappingHashMismatchException(
                    "pg_map_hash mismatch: mapping=$pgMapHash expected=$expectedPgMapHash"
                )
              }
            }
          }

          val classMatch = CLASS_REGEX.find(line)
          if (classMatch != null) {
            flushGroup()
            val original = classMatch.groupValues[1]
            val obfuscated = classMatch.groupValues[2]
            currentOriginalClass = original
            currentObfClass = obfuscated
            if (original in interestingClasses) {
              classes[obfuscated] = MappedClass(original, obfuscated)
            }
            continue
          }

          // Method lines must be matched before field lines: `    4:5:void foo():1:1 -> a`
          // otherwise looks like a two-token field entry.
          val methodMatch = METHOD_REGEX.find(line)
          if (methodMatch != null) {
            val range = methodMatch.groupValues[1] + ":" + methodMatch.groupValues[2]
            if (range != groupRange) {
              flushGroup()
              groupRange = range
            }
            val obfCls = currentObfClass
            val origCls = currentOriginalClass
            if (obfCls != null && origCls != null) {
              parseMethodSignature(
                      signature = methodMatch.groupValues[3],
                      enclosingOriginalClass = origCls,
                      obfClass = obfCls,
                      obfName = methodMatch.groupValues[4],
                  )
                  ?.let { groupEntries.add(it) }
            }
            continue
          }

          val fieldMatch = FIELD_REGEX.find(line)
          if (fieldMatch != null) {
            flushGroup()
            val origCls = currentOriginalClass
            val obfCls = currentObfClass
            if (origCls != null && obfCls != null && origCls in interestingClasses) {
              val type = fieldMatch.groupValues[1]
              val name = fieldMatch.groupValues[2]
              val obfName = fieldMatch.groupValues[3]
              fields[obfCls to obfName] = MappedField(origCls, name, type, obfCls, obfName)
            }
            continue
          }

          if (line.startsWith("      # ")) {
            if (line.contains("residualsignature") && groupEntries.isNotEmpty()) {
              val idx = groupEntries.lastIndex
              val sig = extractJsonString(line, "signature")
              groupEntries[idx] = groupEntries[idx].copy(residualSignature = sig)
            }
            continue
          }

          if (line.isNotBlank() && !line.startsWith("#")) {
            flushGroup()
          }
        }
      }
      flushGroup()

      return R8Mapping(pgMapHash, classes, fields, methods)
    }

    private fun parseMethodSignature(
        signature: String,
        enclosingOriginalClass: String,
        obfClass: String,
        obfName: String,
    ): MappedMethod? {
      val openParen = signature.indexOf('(')
      val closeParen = signature.lastIndexOf(')')
      if (openParen <= 0 || closeParen < openParen) return null
      val beforeParen = signature.substring(0, openParen).trim()
      val lastSpace = beforeParen.lastIndexOf(' ')
      if (lastSpace <= 0) return null
      val returnType = beforeParen.substring(0, lastSpace).trim()
      val qualifiedName = beforeParen.substring(lastSpace + 1).trim()
      val paramsText = signature.substring(openParen + 1, closeParen).trim()
      val params =
          if (paramsText.isEmpty()) emptyList() else paramsText.split(',').map { it.trim() }

      val dot = qualifiedName.lastIndexOf('.')
      val originalClass: String
      val originalName: String
      if (dot >= 0) {
        originalClass = qualifiedName.substring(0, dot)
        originalName = qualifiedName.substring(dot + 1)
      } else {
        originalClass = enclosingOriginalClass
        originalName = qualifiedName
      }
      return MappedMethod(
          originalClass = originalClass,
          originalName = originalName,
          originalReturnType = returnType,
          originalParams = params,
          obfuscatedClass = obfClass,
          obfuscatedName = obfName,
          residualSignature = null,
          isOutermost = false,
      )
    }

    private fun extractJsonString(line: String, key: String): String? {
      val marker = "\"$key\":\""
      val start = line.indexOf(marker)
      if (start < 0) return null
      val from = start + marker.length
      val end = line.indexOf('"', from)
      return if (end < 0) null else line.substring(from, end)
    }
  }

  fun originalClassName(obfuscated: String): String? = classesByObfuscated[obfuscated]?.originalName

  fun field(obfuscatedClass: String, obfuscatedName: String): MappedField? =
      fieldsByObfuscated[obfuscatedClass to obfuscatedName]

  fun methods(obfuscatedClass: String, obfuscatedName: String): List<MappedMethod> =
      methodsByObfuscated[obfuscatedClass to obfuscatedName].orEmpty()
}
