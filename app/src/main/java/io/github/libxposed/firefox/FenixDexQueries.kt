package io.github.libxposed.firefox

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

data class DexWriteSymbols(
    val sessionStorageSave: MethodData,
    val browserState: ClassData,
    val browserStateTabs: FieldData,
    val browserStateSelectedTabId: FieldData,
    val browserStateCopy: MethodData?,
    val tabSessionState: ClassData,
    val tabSessionStateContent: FieldData,
    val tabSessionStateCopy: MethodData?,
    val contentState: ClassData,
    val contentStateUrl: FieldData,
    val contentStatePrivate: FieldData,
    val contentStateCopy: MethodData?,
    val browserStateWriterWrite: MethodData,
)

data class DexReadSymbols(
    val browserStateReaderRead: MethodData,
    val recoverableBrowserState: ClassData,
    val recoverableBrowserStateTabs: FieldData,
    val recoverableBrowserStateSelectedTabId: FieldData,
    val recoverableTab: ClassData,
    val recoverableTabState: FieldData,
    val tabState: ClassData,
    val tabStatePrivate: FieldData,
)

data class DexCleanupSymbols(
    val abstractPrivateNotificationService: ClassData,
    val onTaskRemoved: MethodData,
    val store: ClassData,
    val storeDispatch: MethodData,
    val action: ClassData,
    val removeAllPrivateTabsAction: FieldData,
)

data class DexSymbols(
    val write: DexWriteSymbols?,
    val read: DexReadSymbols?,
    val cleanup: DexCleanupSymbols?,
    val errors: List<String>,
)

/**
 * Pure DexKit queries shared by the Android module and the host-side symbol verifier.
 *
 * This file must not depend on Android framework classes or load classes via reflection, so the
 * exact same queries can run on a host JVM against any Fenix APK.
 */
object FenixDexQueries {
  const val CLS_SESSION_STORAGE = "mozilla.components.browser.session.storage.SessionStorage"
  const val CLS_BROWSER_STATE = "mozilla.components.browser.state.state.BrowserState"
  const val CLS_TAB_SESSION_STATE = "mozilla.components.browser.state.state.TabSessionState"
  const val CLS_CONTENT_STATE = "mozilla.components.browser.state.state.ContentState"
  const val CLS_BROWSER_STATE_WRITER =
      "mozilla.components.browser.session.storage.serialize.BrowserStateWriter"
  const val CLS_BROWSER_STATE_READER =
      "mozilla.components.browser.session.storage.serialize.BrowserStateReader"
  const val CLS_RECOVERABLE_BROWSER_STATE =
      "mozilla.components.browser.session.storage.RecoverableBrowserState"
  const val CLS_RECOVERABLE_TAB = "mozilla.components.browser.state.state.recover.RecoverableTab"
  const val CLS_TAB_STATE = "mozilla.components.browser.state.state.recover.TabState"
  const val CLS_STORE = "mozilla.components.lib.state.Store"
  const val CLS_ACTION = "mozilla.components.lib.state.Action"
  const val CLS_BROWSER_STORE = "mozilla.components.browser.state.store.BrowserStore"
  const val CLS_REMOVE_ALL_PRIVATE_TABS_ACTION =
      "mozilla.components.browser.state.action.TabListAction\$RemoveAllPrivateTabsAction"
  const val CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE =
      "mozilla.components.feature.privatemode.notification.AbstractPrivateNotificationService"

  fun resolve(bridge: DexKitBridge, logger: (String) -> Unit = {}): DexSymbols {
    val errors = mutableListOf<String>()
    val classes =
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
                .addSearchGroup("ContentState", listOf("ContentState(url="), StringMatchType.Equals)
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
                .addSearchGroup("TabState", listOf("TabState(id="), StringMatchType.Equals)
                .addSearchGroup(
                    "BrowserStore",
                    listOf("Duplicate tabs found"),
                    StringMatchType.Equals,
                )
        )

    val methods =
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

    val browserStateCd = unique(classes["BrowserState"].orEmpty(), "BrowserState", errors)
    val tabSessionStateCd = unique(classes["TabSessionState"].orEmpty(), "TabSessionState", errors)
    val contentStateCd = unique(classes["ContentState"].orEmpty(), "ContentState", errors)
    val recoverableStateCd =
        unique(classes["RecoverableBrowserState"].orEmpty(), "RecoverableBrowserState", errors)
    val recoverableTabCd = unique(classes["RecoverableTab"].orEmpty(), "RecoverableTab", errors)
    val tabStateCd = unique(classes["TabState"].orEmpty(), "TabState", errors)
    val browserStoreCd = unique(classes["BrowserStore"].orEmpty(), "BrowserStore", errors)

    val saveMethodData = browserStateCd?.let {
      unique(
          methods["SessionStorage.save"].orEmpty().filter { m ->
            m.paramTypeNames == listOf(it.name) && m.returnTypeName == "boolean"
          },
          "SessionStorage.save(${it.name})",
          errors,
      )
    }
    val writerStateMd = browserStateCd?.let {
      unique(
          methods["WriterKt.state"].orEmpty().filter { m ->
            m.paramTypeNames == listOf("android.util.JsonWriter", it.name)
          },
          "BrowserStateWriterKt.state",
          errors,
      )
    }
    // Fenix 163+ R8 inlines BrowserStateWriterKt.tab into BrowserStateWriterKt.state.
    val writerTabMd = tabSessionStateCd?.let { tss ->
      methods["WriterKt.tab"]
          .orEmpty()
          .filter { m ->
            m.paramTypeNames == listOf("android.util.JsonWriter", tss.name)
          }
          .singleOrNull() ?: writerStateMd
    }
    val readerSessionMd = recoverableStateCd?.let {
      unique(
          methods["ReaderKt.browsingSession"].orEmpty().filter { m ->
            m.paramTypeNames.firstOrNull() == "android.util.JsonReader" &&
                m.returnTypeName == it.name
          },
          "BrowserStateReaderKt.browsingSession",
          errors,
      )
    }
    // Fallback to browsingSession if R8 inlines BrowserStateReaderKt.tab into it.
    val readerTabMd = recoverableTabCd?.let { rt ->
      methods["ReaderKt.tab"]
          .orEmpty()
          .filter { m ->
            m.paramTypeNames.firstOrNull() == "android.util.JsonReader" &&
                m.returnTypeName == rt.name
          }
          .singleOrNull() ?: readerSessionMd
    }

    val write =
        capture("writePath", errors) {
          val bs = requireNotNull(browserStateCd)
          val tss = requireNotNull(tabSessionStateCd)
          val cs = requireNotNull(contentStateCd)
          val saveMd = requireNotNull(saveMethodData)
          val writerState = requireNotNull(writerStateMd)
          val writerTab = requireNotNull(writerTabMd)

          val writeMd =
              unique(
                  writerState.callers.filter { m ->
                    Modifier.isStatic(m.modifiers) &&
                        m.paramTypeNames == listOf(bs.name, "android.util.AtomicFile") &&
                        m.returnTypeName == "boolean"
                  },
                  "BrowserStateWriter.write (via WriterKt.state)",
                  errors,
              )
                  ?: unique(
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
                      errors,
                  )

          // BrowserStateWriterKt.state writes selectedTabId (only String of BrowserState),
          // iterates tabs (only List of BrowserState) and filters tab.content.private
          // (only boolean of ContentState read there).
          // When WriterKt.tab is inlined into WriterKt.state (Fenix 163+), fields such as
          // TabSessionState.content are read multiple times; deduplicate by field name first.
          val bsTabsFd =
              unique(
                  writerState
                      .readFieldsOf(bs)
                      .filter { it.typeName == "java.util.List" }
                      .distinctBy { it.name },
                  "BrowserState.tabs",
                  errors,
              )
          val bsSelectedTabIdFd =
              unique(
                  writerState
                      .readFieldsOf(bs)
                      .filter { it.typeName == "java.lang.String" }
                      .distinctBy { it.name },
                  "BrowserState.selectedTabId",
                  errors,
              )
          val tssContentFd =
              unique(
                  writerState
                      .readFieldsOf(tss)
                      .filter { it.typeName == cs.name }
                      .distinctBy { it.name },
                  "TabSessionState.content",
                  errors,
              )

          // Kotlin data class primary constructors assign this.f0 = p0, this.f1 = p1, ... in
          // declaration order. For ContentState, constructor param 0 is url and param 1 is
          // private. Cross-check with BrowserStateWriterKt.state / .tab field reads.
          // WriterKt.state reads ContentState.private first (in the !tab.content.private filter)
          // before any inlined WriterKt.tab reads (e.g. desktopMode).
          val csCtorWrites = primaryConstructorWrites(cs)
          val csPrivateFromWriter =
              writerState.readFieldsOf(cs).firstOrNull { it.typeName == "boolean" }
          val csPrivateFd =
              csCtorWrites
                  .firstOrNull { it.typeName == "boolean" }
                  ?.also {
                    if (csPrivateFromWriter != null && it.name != csPrivateFromWriter.name) {
                      logger(
                          "ContentState.private mismatch: ctor=${it.name} writer=${csPrivateFromWriter.name}"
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
                      logger(
                          "ContentState.url mismatch: ctor=${it.name} writer=${csUrlFromWriter.name}"
                      )
                    }
                  } ?: csUrlFromWriter

          DexWriteSymbols(
              sessionStorageSave = requireNotNull(saveMd),
              browserState = bs,
              browserStateTabs = requireNotNull(bsTabsFd),
              browserStateSelectedTabId = requireNotNull(bsSelectedTabIdFd),
              browserStateCopy = findCopyDefault(bs, errors),
              tabSessionState = tss,
              tabSessionStateContent = requireNotNull(tssContentFd),
              tabSessionStateCopy = findCopyDefault(tss, errors),
              contentState = cs,
              contentStateUrl = requireNotNull(csUrlFd),
              contentStatePrivate = requireNotNull(csPrivateFd),
              contentStateCopy = findCopyDefault(cs, errors),
              browserStateWriterWrite = requireNotNull(writeMd),
          )
        }

    val read =
        capture("readPath", errors) {
          val rbs = requireNotNull(recoverableStateCd)
          val rt = requireNotNull(recoverableTabCd)
          val ts = requireNotNull(tabStateCd)
          val sessionMd = requireNotNull(readerSessionMd)
          val tabMd = requireNotNull(readerTabMd)

          val readMd =
              unique(
                  sessionMd.callers.filter { m ->
                    Modifier.isStatic(m.modifiers) &&
                        m.paramCount == 3 &&
                        m.paramTypeNames[1] == "android.util.AtomicFile" &&
                        m.returnTypeName == rbs.name
                  },
                  "BrowserStateReader.read (via ReaderKt.browsingSession)",
                  errors,
              )
                  ?: unique(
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
                      errors,
                  )

          val rbsTabsFd =
              unique(
                  rbs.fields.filter { f ->
                    !Modifier.isStatic(f.modifiers) &&
                        (f.typeName == "java.util.List" || f.typeName == "java.util.ArrayList")
                  },
                  "RecoverableBrowserState.tabs",
                  errors,
              )
          val rbsSelectedTabIdFd =
              unique(
                  rbs.fields.filter { f ->
                    !Modifier.isStatic(f.modifiers) && f.typeName == "java.lang.String"
                  },
                  "RecoverableBrowserState.selectedTabId",
                  errors,
              )
          val rtStateFd =
              unique(
                  tabMd.readFieldsOf(rt).filter { it.typeName == ts.name }.distinctBy { it.name },
                  "RecoverableTab.state",
                  errors,
              )

          // In TabState's primary constructor, private is the first boolean property (before
          // index / hasFormData / desktopMode). BrowserStateReaderKt.tab also reads it first
          // among TabState booleans.
          val tsPrivateFromReader = tabMd.readFieldsOf(ts).firstOrNull { it.typeName == "boolean" }
          val tsPrivateFd =
              primaryConstructorWrites(ts)
                  .firstOrNull { it.typeName == "boolean" }
                  ?.also {
                    if (tsPrivateFromReader != null && it.name != tsPrivateFromReader.name) {
                      logger(
                          "TabState.private mismatch: ctor=${it.name} reader=${tsPrivateFromReader.name}"
                      )
                    }
                  } ?: tsPrivateFromReader

          DexReadSymbols(
              browserStateReaderRead = requireNotNull(readMd),
              recoverableBrowserState = rbs,
              recoverableBrowserStateTabs = requireNotNull(rbsTabsFd),
              recoverableBrowserStateSelectedTabId = requireNotNull(rbsSelectedTabIdFd),
              recoverableTab = rt,
              recoverableTabState = requireNotNull(rtStateFd),
              tabState = ts,
              tabStatePrivate = requireNotNull(tsPrivateFd),
          )
        }

    val cleanup =
        capture("cleanupPath", errors) {
          val eraseMethod =
              methods["PrivateService.ERASE"].orEmpty().firstOrNull { m ->
                m.paramTypeNames == listOf("android.content.Intent", "int", "int")
              } ?: throw IllegalStateException("AbstractPrivateNotificationService not found")
          val serviceCd =
              eraseMethod.declaredClass
                  ?: throw IllegalStateException("Declaring class of ERASE method is null")
          val onTaskRemovedMd =
              unique(
                  serviceCd.methods.filter { m ->
                    m.name == "onTaskRemoved" &&
                        m.paramTypeNames == listOf("android.content.Intent")
                  },
                  "AbstractPrivateNotificationService.onTaskRemoved",
                  errors,
              )

          val storeCd =
              browserStoreCd?.superClass
                  ?: onTaskRemovedMd
                      ?.invokes
                      ?.firstOrNull { m ->
                        m.name == "dispatch" &&
                            m.paramCount == 1 &&
                            Modifier.isInterface(m.paramTypes[0].modifiers)
                      }
                      ?.declaredClass
                  ?: throw IllegalStateException("Store class not found")
          val actionCd = bridge.getClassData(CLS_ACTION)
          val dispatchMd =
              unique(
                  storeCd.methods.filter { m ->
                    m.returnTypeName == "void" &&
                        m.paramCount == 1 &&
                        Modifier.isInterface(m.paramTypes[0].modifiers) &&
                        (actionCd == null || m.paramTypes[0].name == actionCd.name)
                  },
                  "Store.dispatch",
                  errors,
              )
          val actionType = requireNotNull(dispatchMd).paramTypes[0]

          // onTaskRemoved dispatches the RemoveAllPrivateTabsAction singleton to Store.dispatch.
          // Find the static field read in onTaskRemoved whose type implements Action.
          val removeAllPrivateFd =
              unique(
                  requireNotNull(onTaskRemovedMd)
                      .usingFields
                      .filter { u ->
                        u.usingType == FieldUsingType.Read &&
                            Modifier.isStatic(u.field.modifiers) &&
                            isSubtypeOf(u.field.type, actionType)
                      }
                      .map { it.field },
                  "RemoveAllPrivateTabsAction singleton",
                  errors,
              )

          DexCleanupSymbols(
              abstractPrivateNotificationService = serviceCd,
              onTaskRemoved = requireNotNull(onTaskRemovedMd),
              store = storeCd,
              storeDispatch = dispatchMd,
              action = actionType,
              removeAllPrivateTabsAction = requireNotNull(removeAllPrivateFd),
          )
        }

    return DexSymbols(write, read, cleanup, errors)
  }

  private inline fun <T> capture(label: String, errors: MutableList<String>, block: () -> T): T? =
      try {
        block()
      } catch (t: Throwable) {
        errors.add("$label: ${t.message ?: t.toString()}")
        null
      }

  private fun <T> unique(items: List<T>, label: String, errors: MutableList<String>): T? {
    if (items.size != 1) {
      errors.add("Expected exactly 1 match for $label, found ${items.size}")
      return null
    }
    return items[0]
  }

  private fun findCopyDefault(cls: ClassData, errors: MutableList<String>): MethodData? {
    cls.methods
        .firstOrNull { it.name == "copy\$default" }
        ?.let {
          return it
        }
    val fieldCount = cls.fields.count { !Modifier.isStatic(it.modifiers) }
    val maxMasks = (fieldCount + 31) / 32
    val candidates =
        cls.methods.filter { m ->
          if (!Modifier.isStatic(m.modifiers)) return@filter false
          if (m.returnTypeName != cls.name) return@filter false
          if (m.paramCount < 2 || m.paramTypes[0].name != cls.name) return@filter false
          val pts = m.paramTypeNames
          var maskEnd = pts.size - 1
          if (pts[maskEnd] == "java.lang.Object" && maskEnd >= 1 && pts[maskEnd - 1] == "int") {
            maskEnd--
          } else if (pts[maskEnd] != "int") {
            return@filter false
          }
          var trailingInts = 0
          var i = maskEnd
          while (i >= 1 && pts[i] == "int") {
            trailingInts++
            i--
          }
          trailingInts in 1..(maxMasks + 1)
        }
    return unique(candidates, "copy\$default(${cls.name})", errors)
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

  private fun isSubtypeOf(type: ClassData, superType: ClassData): Boolean {
    if (type.name == superType.name) return true
    if (type.interfaces.any { isSubtypeOf(it, superType) }) return true
    return type.superClass?.let { isSubtypeOf(it, superType) } ?: false
  }
}
