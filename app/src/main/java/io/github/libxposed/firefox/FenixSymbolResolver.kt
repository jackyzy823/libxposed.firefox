package io.github.libxposed.firefox

import android.content.Intent
import android.util.AtomicFile
import android.util.Log
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.BatchFindClassUsingStrings
import org.luckypray.dexkit.query.BatchFindMethodUsingStrings
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.FieldData
import org.luckypray.dexkit.result.FieldUsingType
import org.luckypray.dexkit.result.MethodData

enum class ObfuscationMode {
  NON_OBFUSCATED,
  OBFUSCATED,
}

data class WritePath(
    val sessionStorageClass: Class<*>,
    val saveMethod: Method,
    val browserStateClass: Class<*>,
    val browserStateTabsField: Field,
    val tabSessionStateClass: Class<*>,
    val tabSessionStateContentField: Field,
    val contentStateClass: Class<*>,
    val contentStateUrlField: Field,
    val contentStatePrivateField: Field,
    val browserStateWriterWriteMethod: Method,
)

data class ReadPath(
    val browserStateReaderReadMethod: Method,
    val recoverableBrowserStateTabsField: Field,
    val recoverableBrowserStateSelectedTabIdField: Field,
    val recoverableTabStateField: Field,
    val tabStatePrivateField: Field,
)

data class CleanupPath(
    val onTaskRemovedMethod: Method,
    val storeDispatchMethod: Method,
    val removeAllPrivateTabsAction: Any,
)

data class FenixSymbols(
    val mode: ObfuscationMode,
    val writePath: WritePath?,
    val readPath: ReadPath?,
    val cleanupPath: CleanupPath?,
)

/**
 * Resolves Fenix / android-components classes, methods and fields at runtime.
 *
 * Instead of relying on version codes or package names, we probe canonical android-components class
 * names to decide whether the installed APK is obfuscated (Fenix 162+ release builds strip most
 * `mozilla.components.*` names). Non-obfuscated builds (debug, F-Droid, <162) are resolved directly
 * by name without touching DEX parsing. Obfuscated builds are resolved with DexKit using stable
 * string literals (Kotlin data class `toString()` prefixes, persisted JSON keys and intent actions)
 * and structural type constraints.
 */
class FenixSymbolResolver(
    private val loader: ClassLoader,
    private val logger: (priority: Int, msg: String, tr: Throwable?) -> Unit,
) {
  companion object {
    private const val CLS_SESSION_STORAGE =
        "mozilla.components.browser.session.storage.SessionStorage"
    private const val CLS_BROWSER_STATE = "mozilla.components.browser.state.state.BrowserState"
    private const val CLS_TAB_SESSION_STATE =
        "mozilla.components.browser.state.state.TabSessionState"
    private const val CLS_CONTENT_STATE = "mozilla.components.browser.state.state.ContentState"
    private const val CLS_BROWSER_STATE_WRITER =
        "mozilla.components.browser.session.storage.serialize.BrowserStateWriter"
    private const val CLS_BROWSER_STATE_READER =
        "mozilla.components.browser.session.storage.serialize.BrowserStateReader"
    private const val CLS_RECOVERABLE_BROWSER_STATE =
        "mozilla.components.browser.session.storage.RecoverableBrowserState"
    private const val CLS_RECOVERABLE_TAB =
        "mozilla.components.browser.state.state.recover.RecoverableTab"
    private const val CLS_TAB_STATE = "mozilla.components.browser.state.state.recover.TabState"
    private const val CLS_STORE = "mozilla.components.lib.state.Store"
    private const val CLS_ACTION = "mozilla.components.lib.state.Action"
    private const val CLS_REMOVE_ALL_PRIVATE_TABS_ACTION =
        "mozilla.components.browser.state.action.TabListAction\$RemoveAllPrivateTabsAction"
    private const val CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE =
        "mozilla.components.feature.privatemode.notification.AbstractPrivateNotificationService"

    private val CANONICAL_PROBE_CLASSES =
        listOf(
            CLS_SESSION_STORAGE,
            CLS_BROWSER_STATE,
            CLS_BROWSER_STATE_WRITER,
            CLS_BROWSER_STATE_READER,
            CLS_STORE,
            CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE,
        )

    private fun loadClassOrNull(loader: ClassLoader, name: String): Class<*>? =
        try {
          Class.forName(name, false, loader)
        } catch (_: Throwable) {
          null
        }
  }

  fun detectMode(): ObfuscationMode {
    val missing = CANONICAL_PROBE_CLASSES.filter { loadClassOrNull(loader, it) == null }
    return if (missing.isEmpty()) {
      ObfuscationMode.NON_OBFUSCATED
    } else {
      log(Log.INFO, "Obfuscated package detected (missing canonical classes: $missing)")
      ObfuscationMode.OBFUSCATED
    }
  }

  fun resolve(): FenixSymbols {
    val mode = detectMode()
    if (mode == ObfuscationMode.NON_OBFUSCATED) {
      val named = resolveByName()
      if (named.writePath != null && named.readPath != null && named.cleanupPath != null) {
        log(Log.INFO, "Resolved all symbols by canonical names (non-obfuscated build)")
        return named
      }
      log(Log.WARN, "Canonical name resolution incomplete, falling back to DexKit")
    }
    return resolveWithDexKit(mode)
  }

  private fun log(priority: Int, msg: String, tr: Throwable? = null) {
    logger(priority, msg, tr)
  }

  private fun <T> attempt(label: String, block: () -> T): T? =
      try {
        block()
      } catch (t: Throwable) {
        log(Log.ERROR, "Failed to resolve $label", t)
        null
      }

  private fun <T> uniqueOrNull(items: List<T>, label: String): T? {
    if (items.size != 1) {
      log(Log.ERROR, "Expected exactly 1 match for $label, found ${items.size}: $items")
      return null
    }
    return items[0]
  }

  private fun resolveByName(): FenixSymbols {
    val writePath =
        attempt("writePath (by name)") {
          val sessionStorage = Class.forName(CLS_SESSION_STORAGE, false, loader)
          val browserState = Class.forName(CLS_BROWSER_STATE, false, loader)
          val tabSessionState = Class.forName(CLS_TAB_SESSION_STATE, false, loader)
          val contentState = Class.forName(CLS_CONTENT_STATE, false, loader)
          val writer = Class.forName(CLS_BROWSER_STATE_WRITER, false, loader)
          WritePath(
              sessionStorageClass = sessionStorage,
              saveMethod = sessionStorage.getDeclaredMethod("save", browserState),
              browserStateClass = browserState,
              browserStateTabsField =
                  browserState.getDeclaredField("tabs").apply { isAccessible = true },
              tabSessionStateClass = tabSessionState,
              tabSessionStateContentField =
                  tabSessionState.getDeclaredField("content").apply { isAccessible = true },
              contentStateClass = contentState,
              contentStateUrlField =
                  contentState.getDeclaredField("url").apply { isAccessible = true },
              contentStatePrivateField =
                  contentState.getDeclaredField("private").apply { isAccessible = true },
              browserStateWriterWriteMethod =
                  writer.getDeclaredMethod("write", browserState, AtomicFile::class.java),
          )
        }

    val readPath =
        attempt("readPath (by name)") {
          val reader = Class.forName(CLS_BROWSER_STATE_READER, false, loader)
          val recoverableState = Class.forName(CLS_RECOVERABLE_BROWSER_STATE, false, loader)
          val recoverableTab = Class.forName(CLS_RECOVERABLE_TAB, false, loader)
          val tabState = Class.forName(CLS_TAB_STATE, false, loader)
          val engine = Class.forName("mozilla.components.concept.engine.Engine", false, loader)
          val readMethod =
              uniqueOrNull(
                  reader.declaredMethods.filter {
                    it.name == "read" &&
                        it.parameterCount == 3 &&
                        it.parameterTypes[0] == engine &&
                        it.parameterTypes[1] == AtomicFile::class.java
                  },
                  "BrowserStateReader.read",
              )!!
          ReadPath(
              browserStateReaderReadMethod = readMethod,
              recoverableBrowserStateTabsField =
                  recoverableState.getDeclaredField("tabs").apply { isAccessible = true },
              recoverableBrowserStateSelectedTabIdField =
                  recoverableState.getDeclaredField("selectedTabId").apply { isAccessible = true },
              recoverableTabStateField =
                  recoverableTab.getDeclaredField("state").apply { isAccessible = true },
              tabStatePrivateField =
                  tabState.getDeclaredField("private").apply { isAccessible = true },
          )
        }

    val cleanupPath =
        attempt("cleanupPath (by name)") {
          val service = Class.forName(CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE, true, loader)
          val store = Class.forName(CLS_STORE, true, loader)
          val action = Class.forName(CLS_ACTION, true, loader)
          val removeAllPrivateTabs =
              Class.forName(CLS_REMOVE_ALL_PRIVATE_TABS_ACTION, true, loader)
                  .getDeclaredField("INSTANCE")
                  .get(null) ?: error("RemoveAllPrivateTabsAction.INSTANCE is null")
          CleanupPath(
              onTaskRemovedMethod = service.getDeclaredMethod("onTaskRemoved", Intent::class.java),
              storeDispatchMethod = store.getDeclaredMethod("dispatch", action),
              removeAllPrivateTabsAction = removeAllPrivateTabs,
          )
        }

    return FenixSymbols(ObfuscationMode.NON_OBFUSCATED, writePath, readPath, cleanupPath)
  }

  private fun createBridge(): DexKitBridge? {
    val loaded =
        try {
          System.loadLibrary("dexkit")
          true
        } catch (t: Throwable) {
          log(Log.ERROR, "Failed to load libdexkit.so", t)
          false
        }
    if (!loaded) return null

    return try {
      DexKitBridge.create(loader, true)
    } catch (t: Throwable) {
      log(Log.ERROR, "Failed to create DexKitBridge from target ClassLoader", t)
      null
    }
  }

  private fun resolveWithDexKit(mode: ObfuscationMode): FenixSymbols {
    val bridge = createBridge() ?: return FenixSymbols(mode, null, null, null)
    bridge.use {
      log(Log.INFO, "Resolving symbols with DexKit (${bridge.getDexNum()} DEX files)")
      val classes =
          attempt("DexKit batch class lookup") {
            bridge.batchFindClassUsingStrings(
                BatchFindClassUsingStrings()
                    .addSearchGroup(
                        "BrowserState",
                        listOf("BrowserState(tabs="),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "TabSessionState",
                        listOf("TabSessionState(id="),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "ContentState",
                        listOf("ContentState(url="),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "RecoverableBrowserState",
                        listOf("RecoverableBrowserState(tabs="),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "RecoverableTab",
                        listOf("RecoverableTab(engineSessionState="),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "TabState",
                        listOf("TabState(id="),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "BrowserStore",
                        listOf("Duplicate tabs found"),
                        StringMatchType.Equals,
                    )
            )
          } ?: return FenixSymbols(mode, null, null, null)

      fun classData(key: String, canonicalName: String): ClassData? {
        loadClassOrNull(loader, canonicalName)?.let { canonical ->
          return bridge.getClassData(canonical)
        }
        return uniqueOrNull(classes[key].orEmpty(), canonicalName)
      }

      val browserStateCd = classData("BrowserState", CLS_BROWSER_STATE)
      val tabSessionStateCd = classData("TabSessionState", CLS_TAB_SESSION_STATE)
      val contentStateCd = classData("ContentState", CLS_CONTENT_STATE)
      val recoverableStateCd = classData("RecoverableBrowserState", CLS_RECOVERABLE_BROWSER_STATE)
      val recoverableTabCd = classData("RecoverableTab", CLS_RECOVERABLE_TAB)
      val tabStateCd = classData("TabState", CLS_TAB_STATE)
      val browserStoreCd =
          classData("BrowserStore", "mozilla.components.browser.state.store.BrowserStore")

      val methods =
          attempt("DexKit batch method lookup") {
            bridge.batchFindMethodUsingStrings(
                BatchFindMethodUsingStrings()
                    .addSearchGroup(
                        "SessionStorage.save",
                        listOf(
                            "about:crashparent",
                            "Selected tab ID set, but tab with matching ID not found. Clearing selection.",
                        ),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "PrivateService.ERASE",
                        listOf("mozilla.components.feature.privatemode.action.ERASE"),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "WriterKt.state",
                        listOf("sessionStateTuples", "selectedTabId"),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "WriterKt.tab",
                        listOf("parentUuid", "searchTerm", "engineSession"),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "ReaderKt.browsingSession",
                        listOf("sessionStateTuples", "selectedTabId"),
                        StringMatchType.Equals,
                    )
                    .addSearchGroup(
                        "ReaderKt.tab",
                        listOf("parentUuid", "searchTerm"),
                        StringMatchType.Equals,
                    )
            )
          } ?: return FenixSymbols(mode, null, null, null)

      fun findSaveMethod(bs: ClassData): MethodData? =
          uniqueOrNull(
              methods["SessionStorage.save"].orEmpty().filter {
                it.paramTypeNames == listOf(bs.name) && it.returnTypeName == "boolean"
              },
              "SessionStorage.save(${bs.name})",
          )

      fun findWriterState(bs: ClassData): MethodData? =
          uniqueOrNull(
              methods["WriterKt.state"].orEmpty().filter {
                it.paramTypeNames == listOf("android.util.JsonWriter", bs.name)
              },
              "BrowserStateWriterKt.state",
          )

      fun findWriterTab(tss: ClassData): MethodData? =
          methods["WriterKt.tab"]
              .orEmpty()
              .filter {
                it.paramTypeNames == listOf("android.util.JsonWriter", tss.name)
              }
              .singleOrNull()

      fun findReaderSession(rbs: ClassData): MethodData? =
          uniqueOrNull(
              methods["ReaderKt.browsingSession"].orEmpty().filter {
                it.paramTypeNames.firstOrNull() == "android.util.JsonReader" &&
                    it.returnTypeName == rbs.name
              },
              "BrowserStateReaderKt.browsingSession",
          )

      fun findReaderTab(rt: ClassData): MethodData? =
          methods["ReaderKt.tab"]
              .orEmpty()
              .filter {
                it.paramTypeNames.firstOrNull() == "android.util.JsonReader" &&
                    it.returnTypeName == rt.name
              }
              .singleOrNull()

      val saveMethodData = browserStateCd?.let { findSaveMethod(it) }
      val writerStateMd = browserStateCd?.let { findWriterState(it) }
      val writerTabMd = tabSessionStateCd?.let { findWriterTab(it) }
      val readerSessionMd = recoverableStateCd?.let { findReaderSession(it) }
      val readerTabMd = recoverableTabCd?.let { findReaderTab(it) }

      val writePath =
          attempt("writePath (DexKit)") {
            val bs = browserStateCd!!
            val tss = tabSessionStateCd!!
            val cs = contentStateCd!!
            val saveMd = saveMethodData!!
            val writerState = writerStateMd!!
            // Fenix 163+ R8 inlines BrowserStateWriterKt.tab into BrowserStateWriterKt.state.
            val writerTab = writerTabMd ?: writerState

            val writeMd =
                uniqueOrNull(
                    writerState.callers.filter {
                      Modifier.isStatic(it.modifiers) &&
                          it.paramTypeNames == listOf(bs.name, "android.util.AtomicFile") &&
                          it.returnTypeName == "boolean"
                    },
                    "BrowserStateWriter.write (via WriterKt.state)",
                )
                    ?: uniqueOrNull(
                        bridge.findMethod(
                            FindMethod()
                                .matcher(
                                    MethodMatcher()
                                        .modifiers(Modifier.PUBLIC or Modifier.STATIC)
                                        .returnType("boolean")
                                        .paramTypes(bs.name, "android.util.AtomicFile")
                                )
                        ),
                        "BrowserStateWriter.write (by signature)",
                    )!!

            // BrowserStateWriterKt.state writes selectedTabId (only String of BrowserState),
            // iterates tabs (only List of BrowserState) and filters tab.content.private
            // (only boolean of ContentState read there).
            val bsTabsFd =
                uniqueOrNull(
                    writerState.readFieldsOf(bs).filter { it.typeName == "java.util.List" },
                    "BrowserState.tabs",
                )!!
            val tssContentFd =
                uniqueOrNull(
                    writerState.readFieldsOf(tss).filter { it.typeName == cs.name },
                    "TabSessionState.content",
                )!!
            // Kotlin data class primary constructors assign this.f0 = p0, this.f1 = p1, ... in
            // declaration order. For ContentState, constructor param 0 is url and param 1 is
            // private. Cross-check with BrowserStateWriterKt.state / .tab field reads.
            val csCtorWrites = primaryConstructorWrites(cs)
            val csPrivateFromWriter =
                uniqueOrNull(
                    writerState.readFieldsOf(cs).filter { it.typeName == "boolean" },
                    "ContentState.private",
                )!!
            val csPrivateFd =
                csCtorWrites
                    .firstOrNull { it.typeName == "boolean" }
                    ?.also {
                      if (it.name != csPrivateFromWriter.name) {
                        log(
                            Log.WARN,
                            "ContentState.private mismatch: ctor=${it.name} writer=${csPrivateFromWriter.name}",
                        )
                      }
                    } ?: csPrivateFromWriter

            val csUrlFromWriter =
                writerTab.readFieldsOf(cs).firstOrNull { it.typeName == "java.lang.String" }
            val csUrlFd =
                csCtorWrites
                    .firstOrNull { it.typeName == "java.lang.String" }
                    ?.also {
                      if (csUrlFromWriter != null && it.name != csUrlFromWriter.name) {
                        log(
                            Log.WARN,
                            "ContentState.url mismatch: ctor=${it.name} writer=${csUrlFromWriter.name}",
                        )
                      }
                    }
                    ?: csUrlFromWriter
                    ?: throw IllegalStateException("ContentState.url not found")

            WritePath(
                sessionStorageClass = saveMd.getClassInstance(loader),
                saveMethod = saveMd.getMethodInstance(loader),
                browserStateClass = bs.getInstance(loader),
                browserStateTabsField = bsTabsFd.getFieldInstance(loader).accessible(),
                tabSessionStateClass = tss.getInstance(loader),
                tabSessionStateContentField = tssContentFd.getFieldInstance(loader).accessible(),
                contentStateClass = cs.getInstance(loader),
                contentStateUrlField = csUrlFd.getFieldInstance(loader).accessible(),
                contentStatePrivateField = csPrivateFd.getFieldInstance(loader).accessible(),
                browserStateWriterWriteMethod = writeMd.getMethodInstance(loader),
            )
          }

      val readPath =
          attempt("readPath (DexKit)") {
            val rbs = recoverableStateCd!!
            val rt = recoverableTabCd!!
            val ts = tabStateCd!!
            val sessionMd = readerSessionMd!!
            // Fallback to browsingSession if R8 inlines BrowserStateReaderKt.tab into it.
            val tabMd = readerTabMd ?: sessionMd

            val readMd =
                uniqueOrNull(
                    sessionMd.callers.filter {
                      Modifier.isStatic(it.modifiers) &&
                          it.paramCount == 3 &&
                          it.paramTypeNames[1] == "android.util.AtomicFile" &&
                          it.returnTypeName == rbs.name
                    },
                    "BrowserStateReader.read (via ReaderKt.browsingSession)",
                )
                    ?: uniqueOrNull(
                        bridge.findMethod(
                            FindMethod()
                                .matcher(
                                    MethodMatcher()
                                        .modifiers(Modifier.PUBLIC or Modifier.STATIC)
                                        .returnType(rbs.name)
                                        .paramTypes(null, "android.util.AtomicFile", null)
                                )
                        ),
                        "BrowserStateReader.read (by signature)",
                    )!!

            val rbsTabsFd =
                uniqueOrNull(
                    rbs.fields.filter {
                      !Modifier.isStatic(it.modifiers) &&
                          (it.typeName == "java.util.List" || it.typeName == "java.util.ArrayList")
                    },
                    "RecoverableBrowserState.tabs",
                )!!
            val rbsSelectedTabIdFd =
                uniqueOrNull(
                    rbs.fields.filter {
                      !Modifier.isStatic(it.modifiers) && it.typeName == "java.lang.String"
                    },
                    "RecoverableBrowserState.selectedTabId",
                )!!
            val rtStateFd =
                uniqueOrNull(
                    tabMd.readFieldsOf(rt).filter { it.typeName == ts.name },
                    "RecoverableTab.state",
                )!!
            // In TabState's primary constructor, private is the first boolean property (before
            // index / hasFormData / desktopMode). BrowserStateReaderKt.tab also reads it first
            // among TabState booleans.
            val tsPrivateFromReader =
                tabMd.readFieldsOf(ts).firstOrNull { it.typeName == "boolean" }
            val tsPrivateFd =
                primaryConstructorWrites(ts)
                    .firstOrNull { it.typeName == "boolean" }
                    ?.also {
                      if (tsPrivateFromReader != null && it.name != tsPrivateFromReader.name) {
                        log(
                            Log.WARN,
                            "TabState.private mismatch: ctor=${it.name} reader=${tsPrivateFromReader.name}",
                        )
                      }
                    }
                    ?: tsPrivateFromReader
                    ?: throw IllegalStateException("TabState.private not found")

            ReadPath(
                browserStateReaderReadMethod = readMd.getMethodInstance(loader),
                recoverableBrowserStateTabsField = rbsTabsFd.getFieldInstance(loader).accessible(),
                recoverableBrowserStateSelectedTabIdField =
                    rbsSelectedTabIdFd.getFieldInstance(loader).accessible(),
                recoverableTabStateField = rtStateFd.getFieldInstance(loader).accessible(),
                tabStatePrivateField = tsPrivateFd.getFieldInstance(loader).accessible(),
            )
          }

      val cleanupPath =
          attempt("cleanupPath (DexKit)") {
            val eraseMethod =
                methods["PrivateService.ERASE"].orEmpty().firstOrNull {
                  it.paramTypeNames == listOf("android.content.Intent", "int", "int")
                } ?: throw IllegalStateException("AbstractPrivateNotificationService not found")
            val serviceCd =
                eraseMethod.declaredClass
                    ?: throw IllegalStateException("Declaring class of ERASE method is null")
            val onTaskRemovedMd =
                uniqueOrNull(
                    serviceCd.methods.filter {
                      it.name == "onTaskRemoved" &&
                          it.paramTypeNames == listOf("android.content.Intent")
                    },
                    "AbstractPrivateNotificationService.onTaskRemoved",
                )!!

            val storeCd =
                browserStoreCd?.superClass
                    ?: onTaskRemovedMd.invokes
                        .firstOrNull {
                          it.name == "dispatch" &&
                              it.paramCount == 1 &&
                              Modifier.isInterface(it.paramTypes[0].modifiers)
                        }
                        ?.declaredClass
                    ?: throw IllegalStateException("Store class not found")
            val actionCd =
                loadClassOrNull(loader, CLS_ACTION)?.let { cls -> bridge.getClassData(cls) }
            val dispatchMd =
                uniqueOrNull(
                    storeCd.methods.filter {
                      it.returnTypeName == "void" &&
                          it.paramCount == 1 &&
                          Modifier.isInterface(it.paramTypes[0].modifiers) &&
                          (actionCd == null || it.paramTypes[0].name == actionCd.name)
                    },
                    "Store.dispatch",
                )!!
            val actionType = dispatchMd.paramTypes[0]

            // onTaskRemoved dispatches the RemoveAllPrivateTabsAction singleton to Store.dispatch.
            // Find the static field read in onTaskRemoved whose type implements Action.
            val removeAllPrivateFd =
                uniqueOrNull(
                    onTaskRemovedMd.usingFields
                        .filter {
                          it.usingType == FieldUsingType.Read &&
                              Modifier.isStatic(it.field.modifiers) &&
                              isSubtypeOf(it.field.type, actionType)
                        }
                        .map { it.field },
                    "RemoveAllPrivateTabsAction singleton",
                )!!

            CleanupPath(
                onTaskRemovedMethod = onTaskRemovedMd.getMethodInstance(loader),
                storeDispatchMethod = dispatchMd.getMethodInstance(loader),
                removeAllPrivateTabsAction =
                    removeAllPrivateFd.getFieldInstance(loader).accessible().get(null)
                        ?: throw IllegalStateException("RemoveAllPrivateTabsAction is null"),
            )
          }

      return FenixSymbols(mode, writePath, readPath, cleanupPath)
    }
  }

  private fun MethodData.readFieldsOf(owner: ClassData): List<FieldData> =
      usingFields
          .filter {
            it.usingType == FieldUsingType.Read && it.field.declaredClassName == owner.name
          }
          .map { it.field }

  private fun primaryConstructorWrites(owner: ClassData): List<FieldData> {
    val ctor =
        owner.methods
            .filter { it.isConstructor && !Modifier.isStatic(it.modifiers) }
            .maxByOrNull { it.paramCount } ?: return emptyList()
    return ctor.usingFields
        .filter { it.usingType == FieldUsingType.Write && it.field.declaredClassName == owner.name }
        .map { it.field }
  }

  private fun Field.accessible(): Field = apply { isAccessible = true }

  private fun isSubtypeOf(type: ClassData, superType: ClassData): Boolean {
    if (type.name == superType.name) return true
    if (type.interfaces.any { isSubtypeOf(it, superType) }) return true
    return type.superClass?.let { isSubtypeOf(it, superType) } ?: false
  }
}
