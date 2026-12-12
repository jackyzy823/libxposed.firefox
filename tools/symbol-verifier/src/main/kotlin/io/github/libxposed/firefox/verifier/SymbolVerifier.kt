package io.github.libxposed.firefox.verifier

import io.github.libxposed.firefox.DexCleanupSymbols
import io.github.libxposed.firefox.DexReadSymbols
import io.github.libxposed.firefox.DexSymbols
import io.github.libxposed.firefox.DexWriteSymbols
import io.github.libxposed.firefox.FenixDexQueries
import java.lang.reflect.Modifier
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.FieldData
import org.luckypray.dexkit.result.MethodData

data class CheckResult(
    val category: String,
    val symbol: String,
    val resolved: String,
    val expected: String,
    val ok: Boolean,
    val detail: String = "",
)

data class VerificationReport(
    val apkName: String,
    val obfuscated: Boolean,
    val buildId: String?,
    val apkPgMapHash: String?,
    val mappingHash: String?,
    val mappingBuildTask: String?,
    val checks: List<CheckResult>,
    val warnings: List<String>,
    val resolverErrors: List<String>,
) {
  val passed: Boolean
    get() = checks.all { it.ok } && resolverErrors.isEmpty()
}

object SymbolVerifier {
  val INTERESTING_CLASSES: Set<String> =
      setOf(
          FenixDexQueries.CLS_BROWSER_STATE,
          FenixDexQueries.CLS_TAB_SESSION_STATE,
          FenixDexQueries.CLS_CONTENT_STATE,
          FenixDexQueries.CLS_SESSION_STORAGE,
          FenixDexQueries.CLS_BROWSER_STATE_WRITER,
          FenixDexQueries.CLS_BROWSER_STATE_READER,
          FenixDexQueries.CLS_RECOVERABLE_BROWSER_STATE,
          FenixDexQueries.CLS_RECOVERABLE_TAB,
          FenixDexQueries.CLS_TAB_STATE,
          FenixDexQueries.CLS_STORE,
          FenixDexQueries.CLS_ACTION,
          FenixDexQueries.CLS_BROWSER_STORE,
          FenixDexQueries.CLS_REMOVE_ALL_PRIVATE_TABS_ACTION,
          FenixDexQueries.CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE,
      )

  private val PROBE_CLASSES =
      listOf(
          FenixDexQueries.CLS_SESSION_STORAGE,
          FenixDexQueries.CLS_BROWSER_STATE,
          FenixDexQueries.CLS_BROWSER_STATE_WRITER,
          FenixDexQueries.CLS_BROWSER_STATE_READER,
          FenixDexQueries.CLS_STORE,
          FenixDexQueries.CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE,
      )

  fun verify(
      bridge: DexKitBridge,
      apk: ApkInfo,
      mappingSource: MappingSource?,
      mapping: R8Mapping?,
  ): VerificationReport {
    val checks = mutableListOf<CheckResult>()
    val warnings = mutableListOf<String>()
    val resolverErrors = mutableListOf<String>()

    val obfuscated = PROBE_CLASSES.any { bridge.getClassData(it) == null }
    val symbols: DexSymbols =
        if (obfuscated) {
          FenixDexQueries.resolve(bridge) { warnings.add(it) }
        } else {
          resolveNonObfuscated(bridge)
        }
    resolverErrors.addAll(symbols.errors)

    symbols.write?.let { verifyWrite(it, mapping, checks) }
        ?: checks.add(CheckResult("write", "writePath", "null", "resolved", false))
    symbols.read?.let { verifyRead(it, mapping, checks) }
        ?: checks.add(CheckResult("read", "readPath", "null", "resolved", false))
    symbols.cleanup?.let { verifyCleanup(it, mapping, checks) }
        ?: checks.add(CheckResult("cleanup", "cleanupPath", "null", "resolved", false))

    return VerificationReport(
        apkName = apk.file.name,
        obfuscated = obfuscated,
        buildId = apk.buildId,
        apkPgMapHash = apk.pgMapHash,
        mappingHash = mapping?.pgMapHash,
        mappingBuildTask = mappingSource?.buildTaskId,
        checks = checks,
        warnings = warnings,
        resolverErrors = resolverErrors,
    )
  }

  /** Mirrors the Android non-obfuscated fast path (canonical names) using DexKit metadata only. */
  private fun resolveNonObfuscated(bridge: DexKitBridge): DexSymbols {
    val errors = mutableListOf<String>()
    fun cls(name: String): ClassData =
        bridge.getClassData(name) ?: throw IllegalStateException("Missing class $name")

    val write =
        try {
          val bs = cls(FenixDexQueries.CLS_BROWSER_STATE)
          val tss = cls(FenixDexQueries.CLS_TAB_SESSION_STATE)
          val cs = cls(FenixDexQueries.CLS_CONTENT_STATE)
          DexWriteSymbols(
              sessionStorageSave =
                  cls(FenixDexQueries.CLS_SESSION_STORAGE).methods.single {
                    it.name == "save" && it.paramTypeNames == listOf(bs.name)
                  },
              browserState = bs,
              browserStateTabs = bs.fields.single { it.name == "tabs" },
              browserStateSelectedTabId = bs.fields.single { it.name == "selectedTabId" },
              browserStateCopy = bs.methods.firstOrNull { it.name == "copy\$default" },
              tabSessionState = tss,
              tabSessionStateContent = tss.fields.single { it.name == "content" },
              tabSessionStateCopy = tss.methods.firstOrNull { it.name == "copy\$default" },
              contentState = cs,
              contentStateUrl = cs.fields.single { it.name == "url" },
              contentStatePrivate = cs.fields.single { it.name == "private" },
              contentStateCopy = cs.methods.firstOrNull { it.name == "copy\$default" },
              browserStateWriterWrite =
                  cls(FenixDexQueries.CLS_BROWSER_STATE_WRITER).methods.single {
                    it.name == "write" &&
                        it.paramTypeNames == listOf(bs.name, "android.util.AtomicFile")
                  },
          )
        } catch (t: Throwable) {
          errors.add("writePath (by name): ${t.message}")
          null
        }

    val read =
        try {
          val rbs = cls(FenixDexQueries.CLS_RECOVERABLE_BROWSER_STATE)
          val rt = cls(FenixDexQueries.CLS_RECOVERABLE_TAB)
          val ts = cls(FenixDexQueries.CLS_TAB_STATE)
          DexReadSymbols(
              browserStateReaderRead =
                  cls(FenixDexQueries.CLS_BROWSER_STATE_READER).methods.single {
                    it.name == "read" &&
                        it.paramCount == 3 &&
                        it.paramTypeNames[1] == "android.util.AtomicFile"
                  },
              recoverableBrowserState = rbs,
              recoverableBrowserStateTabs = rbs.fields.single { it.name == "tabs" },
              recoverableBrowserStateSelectedTabId = rbs.fields.single { it.name == "selectedTabId" },
              recoverableTab = rt,
              recoverableTabState = rt.fields.single { it.name == "state" },
              tabState = ts,
              tabStatePrivate = ts.fields.single { it.name == "private" },
          )
        } catch (t: Throwable) {
          errors.add("readPath (by name): ${t.message}")
          null
        }

    val cleanup =
        try {
          val svc = cls(FenixDexQueries.CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE)
          val store = cls(FenixDexQueries.CLS_STORE)
          val action = cls(FenixDexQueries.CLS_ACTION)
          DexCleanupSymbols(
              abstractPrivateNotificationService = svc,
              onTaskRemoved =
                  svc.methods.single {
                    it.name == "onTaskRemoved" &&
                        it.paramTypeNames == listOf("android.content.Intent")
                  },
              store = store,
              storeDispatch =
                  store.methods.single {
                    it.name == "dispatch" && it.paramTypeNames == listOf(action.name)
                  },
              action = action,
              removeAllPrivateTabsAction =
                  cls(FenixDexQueries.CLS_REMOVE_ALL_PRIVATE_TABS_ACTION).fields.single {
                    it.name == "INSTANCE"
                  },
          )
        } catch (t: Throwable) {
          errors.add("cleanupPath (by name): ${t.message}")
          null
        }

    return DexSymbols(write, read, cleanup, errors)
  }

  private fun verifyWrite(w: DexWriteSymbols, m: R8Mapping?, out: MutableList<CheckResult>) {
    checkClass("write", "BrowserState", w.browserState, FenixDexQueries.CLS_BROWSER_STATE, m, out)
    checkField("write", "BrowserState.tabs", w.browserStateTabs, FenixDexQueries.CLS_BROWSER_STATE, "tabs", "java.util.List", m, out)
    checkField("write", "BrowserState.selectedTabId", w.browserStateSelectedTabId, FenixDexQueries.CLS_BROWSER_STATE, "selectedTabId", "java.lang.String", m, out)
    checkField("write", "TabSessionState.content", w.tabSessionStateContent, FenixDexQueries.CLS_TAB_SESSION_STATE, "content", w.contentState.name, m, out)
    checkField("write", "ContentState.url", w.contentStateUrl, FenixDexQueries.CLS_CONTENT_STATE, "url", "java.lang.String", m, out)
    checkField("write", "ContentState.private", w.contentStatePrivate, FenixDexQueries.CLS_CONTENT_STATE, "private", "boolean", m, out)
    checkMethod("write", "SessionStorage.save", w.sessionStorageSave, FenixDexQueries.CLS_SESSION_STORAGE, "save", "boolean", listOf(w.browserState.name), m, out)
    checkMethod("write", "BrowserStateWriter.write", w.browserStateWriterWrite, FenixDexQueries.CLS_BROWSER_STATE_WRITER, "write", "boolean", listOf(w.browserState.name, "android.util.AtomicFile"), m, out)
    checkCopyMethod("BrowserState", w.browserState, w.browserStateCopy, m, out)
    checkCopyMethod("TabSessionState", w.tabSessionState, w.tabSessionStateCopy, m, out)
    checkCopyMethod("ContentState", w.contentState, w.contentStateCopy, m, out)
  }

  private fun verifyRead(r: DexReadSymbols, m: R8Mapping?, out: MutableList<CheckResult>) {
    checkClass("read", "RecoverableBrowserState", r.recoverableBrowserState, FenixDexQueries.CLS_RECOVERABLE_BROWSER_STATE, m, out)
    checkClass("read", "RecoverableTab", r.recoverableTab, FenixDexQueries.CLS_RECOVERABLE_TAB, m, out)
    checkClass("read", "TabState", r.tabState, FenixDexQueries.CLS_TAB_STATE, m, out)
    checkField("read", "RecoverableBrowserState.tabs", r.recoverableBrowserStateTabs, FenixDexQueries.CLS_RECOVERABLE_BROWSER_STATE, "tabs", null, m, out) { it.typeName == "java.util.List" || it.typeName == "java.util.ArrayList" }
    checkField("read", "RecoverableBrowserState.selectedTabId", r.recoverableBrowserStateSelectedTabId, FenixDexQueries.CLS_RECOVERABLE_BROWSER_STATE, "selectedTabId", "java.lang.String", m, out)
    checkField("read", "RecoverableTab.state", r.recoverableTabState, FenixDexQueries.CLS_RECOVERABLE_TAB, "state", r.tabState.name, m, out)
    checkField("read", "TabState.private", r.tabStatePrivate, FenixDexQueries.CLS_TAB_STATE, "private", "boolean", m, out)
    val readParams = r.browserStateReaderRead.paramTypeNames
    checkMethod("read", "BrowserStateReader.read", r.browserStateReaderRead, FenixDexQueries.CLS_BROWSER_STATE_READER, "read", r.recoverableBrowserState.name, readParams, m, out) {
      it.paramCount == 3 && it.paramTypeNames[1] == "android.util.AtomicFile" && Modifier.isStatic(it.modifiers)
    }
  }

  private fun verifyCleanup(c: DexCleanupSymbols, m: R8Mapping?, out: MutableList<CheckResult>) {
    checkClass("cleanup", "AbstractPrivateNotificationService", c.abstractPrivateNotificationService, FenixDexQueries.CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE, m, out)
    checkClass("cleanup", "Store", c.store, FenixDexQueries.CLS_STORE, m, out)
    checkClass("cleanup", "Action", c.action, FenixDexQueries.CLS_ACTION, m, out)
    checkMethod("cleanup", "onTaskRemoved", c.onTaskRemoved, FenixDexQueries.CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE, "onTaskRemoved", "void", listOf("android.content.Intent"), m, out)
    checkMethod("cleanup", "Store.dispatch", c.storeDispatch, FenixDexQueries.CLS_STORE, "dispatch", "void", listOf(c.action.name), m, out)

    val fd = c.removeAllPrivateTabsAction
    val structOk =
        Modifier.isStatic(fd.modifiers) &&
            Modifier.isFinal(fd.modifiers) &&
            fd.typeName == fd.type.name &&
            Modifier.isInterface(c.action.modifiers)
    out.add(
        CheckResult(
            category = "cleanup",
            symbol = "RemoveAllPrivateTabsAction.INSTANCE (singleton)",
            resolved = fd.descriptor,
            expected = "${FenixDexQueries.CLS_REMOVE_ALL_PRIVATE_TABS_ACTION}.INSTANCE (static final, implements Action)",
            ok = structOk,
        )
    )
    if (m != null) {
      val mapped = m.field(fd.declaredClassName, fd.name)
      val ok =
          if (mapped != null) {
            mapped.originalClass == FenixDexQueries.CLS_REMOVE_ALL_PRIVATE_TABS_ACTION &&
                mapped.originalName == "INSTANCE"
          } else {
            // R8 omits unchanged fields (e.g. `INSTANCE -> INSTANCE` in non-obfuscated builds).
            fd.declaredClassName == FenixDexQueries.CLS_REMOVE_ALL_PRIVATE_TABS_ACTION &&
                fd.name == "INSTANCE"
          }
      out.add(
          CheckResult(
              category = "cleanup[mapping]",
              symbol = "RemoveAllPrivateTabsAction.INSTANCE",
              resolved = fd.descriptor,
              expected = "${FenixDexQueries.CLS_REMOVE_ALL_PRIVATE_TABS_ACTION}.INSTANCE",
              ok = ok,
              detail = mapped?.let { "${it.originalClass}.${it.originalName}" } ?: "not in mapping",
          )
      )
    }
  }

  private fun checkClass(
      category: String,
      label: String,
      cd: ClassData,
      expectedOriginal: String,
      m: R8Mapping?,
      out: MutableList<CheckResult>,
  ) {
    val isAction = expectedOriginal == FenixDexQueries.CLS_ACTION
    val structOk =
        if (isAction) {
          Modifier.isInterface(cd.modifiers) && cd.fields.isEmpty() && cd.methods.isEmpty()
        } else {
          !Modifier.isInterface(cd.modifiers)
        }
    out.add(
        CheckResult(
            category,
            "$label (class)",
            "${cd.name} (interface=${Modifier.isInterface(cd.modifiers)}, fields=${cd.fields.size}, methods=${cd.methods.size})",
            if (isAction) "marker interface" else "non-interface class",
            structOk,
        )
    )
    if (m != null) {
      val mapped = m.originalClassName(cd.name)
      val ok = mapped == expectedOriginal || (mapped == null && cd.name == expectedOriginal)
      out.add(
          CheckResult(
              "$category[mapping]",
              "$label (class)",
              "${cd.name} -> ${mapped ?: "<not in mapping>"}",
              expectedOriginal,
              ok,
          )
      )
    }
  }

  private fun checkField(
      category: String,
      label: String,
      fd: FieldData?,
      expectedClass: String,
      expectedName: String,
      expectedType: String?,
      m: R8Mapping?,
      out: MutableList<CheckResult>,
      typePredicate: (FieldData) -> Boolean = { f -> expectedType == null || f.typeName == expectedType },
  ) {
    if (fd == null) {
      out.add(CheckResult(category, label, "null", "$expectedClass.$expectedName", false))
      return
    }
    val structOk = typePredicate(fd) && !Modifier.isStatic(fd.modifiers)
    out.add(
        CheckResult(
            category,
            label,
            "${fd.declaredClassName}.${fd.name} : ${fd.typeName}",
            "$expectedClass.$expectedName : ${expectedType ?: "List|ArrayList"}",
            structOk,
        )
    )
    if (m != null) {
      val mapped = m.field(fd.declaredClassName, fd.name)
      val ok =
          if (mapped != null) {
            mapped.originalClass == expectedClass && mapped.originalName == expectedName
          } else {
            fd.declaredClassName == expectedClass && fd.name == expectedName
          }
      out.add(
          CheckResult(
              "$category[mapping]",
              label,
              fd.descriptor,
              "$expectedClass.$expectedName",
              ok,
              mapped?.let { "${it.originalClass}.${it.originalName} : ${it.originalType}" } ?: "not in mapping",
          )
      )
    }
  }

  private fun checkMethod(
      category: String,
      label: String,
      md: MethodData,
      expectedClass: String,
      expectedName: String,
      expectedReturn: String,
      expectedParams: List<String>,
      m: R8Mapping?,
      out: MutableList<CheckResult>,
      extraStructural: (MethodData) -> Boolean = { true },
  ) {
    val structOk =
        md.returnTypeName == expectedReturn &&
            md.paramTypeNames == expectedParams &&
            extraStructural(md)
    out.add(
        CheckResult(
            category,
            label,
            md.descriptor,
            "$expectedClass.$expectedName(${expectedParams.joinToString()}):$expectedReturn",
            structOk,
        )
    )
    if (m != null) {
      val candidates = m.methods(md.declaredClassName, md.name)
      val dexSig = methodDescriptor(md)
      val withResidual = candidates.filter { it.residualSignature != null }
      val matched: MappedMethod?
      val detail: String
      if (withResidual.isNotEmpty()) {
        matched =
            withResidual.firstOrNull {
              it.residualSignature == dexSig &&
                  it.originalClass == expectedClass &&
                  it.originalName == expectedName
            }
        detail =
            matched?.let { "residual ${it.residualSignature} (${if (it.isOutermost) "outermost" else "inline"})" }
                ?: "no residual signature match among ${candidates.size} candidate(s): " +
                    candidates.joinToString { "${it.originalClass}.${it.originalName}${it.residualSignature}" }
      } else {
        val compatible =
            candidates.filter {
              it.originalClass == expectedClass &&
                  it.originalName == expectedName &&
                  paramsCompatible(md, it)
            }
        matched = compatible.firstOrNull { it.isOutermost } ?: compatible.firstOrNull()
        detail =
            matched?.let { "${it.originalClass}.${it.originalName}(${it.originalParams.joinToString()}):${it.originalReturnType} outermost=${it.isOutermost}" }
                ?: "no match among ${candidates.size} candidate(s): " +
                    candidates.joinToString { "${it.originalClass}.${it.originalName}(${it.originalParams.joinToString()}) outermost=${it.isOutermost}" }
      }
      out.add(
          CheckResult(
              "$category[mapping]",
              label,
              "${md.declaredClassName}.${md.name}$dexSig",
              "$expectedClass.$expectedName",
              matched != null,
              detail,
          )
      )
    }
  }

  private fun checkCopyMethod(
      label: String,
      owner: ClassData,
      md: MethodData?,
      m: R8Mapping?,
      out: MutableList<CheckResult>,
  ) {
    if (md == null) {
      out.add(CheckResult("write", "$label.copy\$default", "null", "static copy method", false))
      return
    }
    val pts = md.paramTypeNames
    val fieldCount = owner.fields.count { !Modifier.isStatic(it.modifiers) }
    val maxMasks = (fieldCount + 31) / 32
    var maskEnd = pts.size - 1
    val hasMarker = pts.getOrNull(maskEnd) == "java.lang.Object" && pts.getOrNull(maskEnd - 1) == "int"
    if (hasMarker) maskEnd--
    var masks = 0
    var i = maskEnd
    while (i >= 1 && pts[i] == "int") {
      masks++
      i--
    }
    val structOk =
        Modifier.isStatic(md.modifiers) &&
            md.returnTypeName == owner.name &&
            pts.firstOrNull() == owner.name &&
            masks in 1..(maxMasks + 1)
    out.add(
        CheckResult(
            "write",
            "$label.copy\$default",
            md.descriptor,
            "static ${owner.name} (${owner.name}, ..., int[$masks]${if (hasMarker) ", Object" else ""})",
            structOk,
        )
    )
    if (m != null) {
      val candidates = m.methods(md.declaredClassName, md.name)
      val dexSig = methodDescriptor(md)
      val expectedClass = owner.name.let { m.originalClassName(it) ?: it }
      val matched =
          candidates.firstOrNull {
            it.originalClass == expectedClass &&
                it.originalName == "copy\$default" &&
                (it.residualSignature == dexSig || (it.residualSignature == null && paramsCompatible(md, it)))
          }
      out.add(
          CheckResult(
              "write[mapping]",
              "$label.copy\$default",
              "${md.declaredClassName}.${md.name}$dexSig",
              "$expectedClass.copy\$default",
              matched != null,
              matched?.let { "residual=${it.residualSignature ?: "exact"}" } ?: "not matched in mapping",
          )
      )
    }
  }

  private fun paramsCompatible(md: MethodData, mapped: MappedMethod): Boolean {
    val actual = md.paramTypeNames
    val expected = mapped.originalParams
    if (actual.size == expected.size) {
      return actual.indices.all { typeCompatible(actual[it], expected[it]) }
    }
    if (actual.size == expected.size - 1) {
      val last = expected.last()
      if (last == "java.lang.Object" || last == "kotlin.jvm.internal.DefaultConstructorMarker") {
        return actual.indices.all { typeCompatible(actual[it], expected[it]) }
      }
    }
    return false
  }

  private fun typeCompatible(actual: String, original: String): Boolean {
    if (actual == original) return true
    if (actual == "java.util.ArrayList" && original == "java.util.List") return true
    if (actual == "byte" && original == "int") return true
    return false
  }

  private fun methodDescriptor(md: MethodData): String =
      md.paramTypeNames.joinToString(separator = "", prefix = "(", postfix = ")") {
        typeToDescriptor(it)
      } + typeToDescriptor(md.returnTypeName)

  private fun typeToDescriptor(type: String): String =
      when (type) {
        "void" -> "V"
        "boolean" -> "Z"
        "byte" -> "B"
        "short" -> "S"
        "char" -> "C"
        "int" -> "I"
        "long" -> "J"
        "float" -> "F"
        "double" -> "D"
        else ->
            if (type.endsWith("[]")) "[" + typeToDescriptor(type.removeSuffix("[]"))
            else "L${type.replace('.', '/')};"
      }
}
