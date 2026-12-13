package io.github.libxposed.firefox

import android.content.Intent
import android.util.AtomicFile
import android.util.Log
import java.lang.reflect.Field
import java.lang.reflect.Method
import org.luckypray.dexkit.DexKitBridge

enum class ObfuscationMode {
  NON_OBFUSCATED,
  OBFUSCATED,
}

data class WritePath(
    val sessionStorageClass: Class<*>,
    val saveMethod: Method,
    val browserStateClass: Class<*>,
    val browserStateTabsField: Field,
    val browserStateCopyMethod: Method?,
    val tabSessionStateClass: Class<*>,
    val tabSessionStateContentField: Field,
    val tabSessionStateCopyMethod: Method?,
    val contentStateClass: Class<*>,
    val contentStateUrlField: Field,
    val contentStatePrivateField: Field,
    val contentStateCopyMethod: Method?,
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
 * by name without touching DEX parsing. Obfuscated builds are resolved with DexKit via
 * [FenixDexQueries] (shared with the host-side symbol verifier).
 */
class FenixSymbolResolver(
    private val loader: ClassLoader,
    private val logger: (priority: Int, msg: String, tr: Throwable?) -> Unit,
) {
  companion object {
    private val CANONICAL_PROBE_CLASSES =
        listOf(
            FenixDexQueries.CLS_SESSION_STORAGE,
            FenixDexQueries.CLS_BROWSER_STATE,
            FenixDexQueries.CLS_BROWSER_STATE_WRITER,
            FenixDexQueries.CLS_BROWSER_STATE_READER,
            FenixDexQueries.CLS_STORE,
            FenixDexQueries.CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE,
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
          val sessionStorage = Class.forName(FenixDexQueries.CLS_SESSION_STORAGE, false, loader)
          val browserState = Class.forName(FenixDexQueries.CLS_BROWSER_STATE, false, loader)
          val tabSessionState = Class.forName(FenixDexQueries.CLS_TAB_SESSION_STATE, false, loader)
          val contentState = Class.forName(FenixDexQueries.CLS_CONTENT_STATE, false, loader)
          val writer = Class.forName(FenixDexQueries.CLS_BROWSER_STATE_WRITER, false, loader)
          WritePath(
              sessionStorageClass = sessionStorage,
              saveMethod = sessionStorage.getDeclaredMethod("save", browserState),
              browserStateClass = browserState,
              // since this is a public field, we don't need to set isAccessible
              browserStateTabsField =
                  browserState.getDeclaredField("tabs").apply { isAccessible = true },
              browserStateCopyMethod = null,
              tabSessionStateClass = tabSessionState,
              tabSessionStateContentField =
                  tabSessionState.getDeclaredField("content").apply { isAccessible = true },
              tabSessionStateCopyMethod = null,
              contentStateClass = contentState,
              contentStateUrlField =
                  contentState.getDeclaredField("url").apply { isAccessible = true },
              // private is not a valid javaname
              contentStatePrivateField =
                  contentState.getDeclaredField("private").apply { isAccessible = true },
              contentStateCopyMethod = null,
              // is AtomicFile from here the same as target one?
              // Yes since AtomicFile's classloader is not from fenix, module and fenix share same
              // classloader
              // of atomicfile

              // val atomicFileClass = Class.forName("android.util.AtomicFile", false,
              // param.classLoader)
              // val browserStateWriterWriteMethod =
              //     browserStateWriterClass.getDeclaredMethod("write", browserStateClass,
              // atomicFileClass)
              browserStateWriterWriteMethod =
                  writer.getDeclaredMethod("write", browserState, AtomicFile::class.java),
          )
        }

    val readPath =
        attempt("readPath (by name)") {
          val reader = Class.forName(FenixDexQueries.CLS_BROWSER_STATE_READER, false, loader)
          val recoverableState =
              Class.forName(FenixDexQueries.CLS_RECOVERABLE_BROWSER_STATE, false, loader)
          val recoverableTab = Class.forName(FenixDexQueries.CLS_RECOVERABLE_TAB, false, loader)
          val tabState = Class.forName(FenixDexQueries.CLS_TAB_STATE, false, loader)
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
          val service =
              Class.forName(FenixDexQueries.CLS_ABSTRACT_PRIVATE_NOTIFICATION_SERVICE, true, loader)
          val store = Class.forName(FenixDexQueries.CLS_STORE, true, loader)
          val action = Class.forName(FenixDexQueries.CLS_ACTION, true, loader)
          val removeAllPrivateTabs =
              Class.forName(FenixDexQueries.CLS_REMOVE_ALL_PRIVATE_TABS_ACTION, true, loader)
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
      val dexSymbols =
          try {
            FenixDexQueries.resolve(bridge) { msg -> log(Log.WARN, msg) }
          } catch (t: Throwable) {
            log(Log.ERROR, "DexKit symbol resolution failed", t)
            return FenixSymbols(mode, null, null, null)
          }
      dexSymbols.errors.forEach { msg -> log(Log.ERROR, "DexKit: $msg") }

      val writePath =
          attempt("writePath (to reflection)") {
            dexSymbols.write?.let { w ->
              WritePath(
                  sessionStorageClass = w.sessionStorageSave.getClassInstance(loader),
                  saveMethod = w.sessionStorageSave.getMethodInstance(loader),
                  browserStateClass = w.browserState.getInstance(loader),
                  browserStateTabsField = w.browserStateTabs.getFieldInstance(loader),
                  browserStateCopyMethod = w.browserStateCopy?.getMethodInstance(loader),
                  tabSessionStateClass = w.tabSessionState.getInstance(loader),
                  tabSessionStateContentField = w.tabSessionStateContent.getFieldInstance(loader),
                  tabSessionStateCopyMethod = w.tabSessionStateCopy?.getMethodInstance(loader),
                  contentStateClass = w.contentState.getInstance(loader),
                  contentStateUrlField = w.contentStateUrl.getFieldInstance(loader),
                  contentStatePrivateField = w.contentStatePrivate.getFieldInstance(loader),
                  contentStateCopyMethod = w.contentStateCopy?.getMethodInstance(loader),
                  browserStateWriterWriteMethod =
                      w.browserStateWriterWrite.getMethodInstance(loader),
              )
            }
          }

      val readPath =
          attempt("readPath (to reflection)") {
            dexSymbols.read?.let { r ->
              ReadPath(
                  browserStateReaderReadMethod = r.browserStateReaderRead.getMethodInstance(loader),
                  recoverableBrowserStateTabsField =
                      r.recoverableBrowserStateTabs.getFieldInstance(loader),
                  recoverableBrowserStateSelectedTabIdField =
                      r.recoverableBrowserStateSelectedTabId.getFieldInstance(loader),
                  recoverableTabStateField = r.recoverableTabState.getFieldInstance(loader),
                  tabStatePrivateField = r.tabStatePrivate.getFieldInstance(loader),
              )
            }
          }

      val cleanupPath =
          attempt("cleanupPath (to reflection)") {
            dexSymbols.cleanup?.let { c ->
              CleanupPath(
                  onTaskRemovedMethod = c.onTaskRemoved.getMethodInstance(loader),
                  storeDispatchMethod = c.storeDispatch.getMethodInstance(loader),
                  removeAllPrivateTabsAction =
                      c.removeAllPrivateTabsAction.getFieldInstance(loader).get(null)
                          ?: error("RemoveAllPrivateTabsAction is null"),
              )
            }
          }

      return FenixSymbols(mode, writePath, readPath, cleanupPath)
    }
  }
}
