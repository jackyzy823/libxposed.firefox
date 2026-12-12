package io.github.libxposed.firefox

import android.os.Build
import android.os.Environment
import android.util.AtomicFile
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.libxposed.api.XposedInterface.Invoker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.libxposed.api.XposedModuleInterface.SystemServerStartingParam
import java.io.File
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaMethod
import mozilla.components.browser.session.storage.RecoverableBrowserState
import mozilla.components.browser.session.storage.SessionStorage
import mozilla.components.browser.session.storage.serialize.BrowserStateReader
import mozilla.components.browser.session.storage.serialize.BrowserStateWriter
import mozilla.components.browser.state.state.BrowserState
import mozilla.components.browser.state.state.ContentState
import mozilla.components.browser.state.state.TabSessionState
import mozilla.components.browser.state.state.recover.RecoverableTab
import mozilla.components.browser.state.state.recover.TabState

class ModuleMainKt : XposedModule() {
  companion object {
    const val TAG = "XposedFirefox"
  }

  private lateinit var process: String

  override fun onModuleLoaded(param: ModuleLoadedParam) {
    log(Log.INFO, TAG, "onModuleLoaded: " + param.processName)
    process = param.processName
    // detach on :crashhelper_disable_art_image_ or org.mozilla.fenix:tab_disable_art_image_12
    // etc....
    if (param.processName.contains(":")) {
      log(Log.INFO, TAG, "onModuleLoaded: detach for " + param.processName)
      // since libxposed 102
      detach()
    }

    // log(Log.INFO, TAG, "framework: $frameworkName($frameworkVersionCode) API $apiVersion")
    //
    // val hasProp: (Long) -> Boolean = { prop -> frameworkProperties.and(prop) != 0L }
    // log(Log.INFO, TAG, "system supported: " + hasProp(PROP_CAP_SYSTEM))
    // log(Log.INFO, TAG, "remote supported: " + hasProp(PROP_CAP_REMOTE))
    // log(Log.INFO, TAG, "api protection: " + hasProp(PROP_RT_API_PROTECTION))
  }

  override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
    log(Log.INFO, TAG, "onHotReloading")
    param.setSavedInstanceState("Hello from last generation")
    return true
  }

  override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
    log(
        Log.INFO,
        TAG,
        "onHotReloaded: ${param.processName}, ${param.oldHookHandles.size} old hooks",
    )
    log(Log.INFO, TAG, "savedInstanceState: " + param.savedInstanceState)
    param.oldHookHandles.forEach { it.unhook() }
  }

  @RequiresApi(Build.VERSION_CODES.Q)
  override fun onPackageLoaded(param: PackageLoadedParam) {
    log(Log.INFO, TAG, "onPackageLoaded: " + param.packageName)
    log(Log.INFO, TAG, "default classloader is " + param.defaultClassLoader)
  }

  // private fun getField(obj: Any, name: String): Any {
  //     //cache m?
  //     val m = (obj as Object).javaClass.getDeclaredMethod(name)
  //     //.apply { isAccessible = true }
  //     return m.get(obj)
  // }
  //

  // T:Any -> requires T not-nullable
  private fun <T : Any> objCopy(obj: T, resolvedCopyMethod: java.lang.reflect.Method? = null): T {
    val clazz = obj.javaClass
    val methods = clazz.declaredMethods
    val copyMethod =
        resolvedCopyMethod
            ?: methods.firstOrNull {
              // log(Log.INFO, TAG, "finding copy method" + it)
              it.name == "copy\$default"
            }
            ?: methods
                .filter { m ->
                  // In obfuscated builds (Fenix 162+), copy$default is renamed (e.g. a, l).
                  // Identify it structurally: static, returns own class, takes own class first
                  // and ends with int mask(s) (plus an optional Object marker in unminified jars).
                  Modifier.isStatic(m.modifiers) &&
                      m.returnType == clazz &&
                      m.parameterTypes.firstOrNull() == clazz &&
                      hasTrailingMask(m.parameterTypes)
                }
                .maxByOrNull { it.parameterCount }
            ?: throw NoSuchMethodException("No copy method found on ${clazz.name}")

    val paramTypes = copyMethod.parameterTypes
    val hasObjectMarker =
        paramTypes.lastOrNull() == Any::class.java &&
            paramTypes.getOrNull(paramTypes.size - 2) == Int::class.javaPrimitiveType
    val maskEndIndex = if (hasObjectMarker) paramTypes.size - 2 else paramTypes.size - 1

    // Calculate the number of copy$default's mask. It is dependes on how many fields do a data
    // class have. (not how many arguments in copy$default function)
    // Int max is 2^32 (aka -1) which could represents for 32 fields.
    // if 32 < fields <= 64, you need two 2 to represents it. and so on.
    // Bits of mask 1: use original object's field 0: use arguments passed by copy$default
    //
    // Every int mask bit set to 1 (-1) tells copy$default to copy the field from obj instead of
    // using the corresponding argument. All trailing int parameters are set to -1 so we do not
    // depend on the exact field/mask count (R8 may strip unused parameters or the Object marker).
    val maskStartIndex =
        (maskEndIndex downTo 1).takeWhile { paramTypes[it] == Int::class.javaPrimitiveType }.last()
    if (maskStartIndex > maskEndIndex) {
      throw IllegalArgumentException("No int mask in ${copyMethod.name} on ${clazz.name}")
    }

    // log(Log.INFO, TAG, "Calc mask: " + marks + " for: args count " + fieldSize)

    val dummyArgs =
        Array(paramTypes.size) { i ->
          when {
            i == 0 -> obj
            i in maskStartIndex..maskEndIndex -> -1
            else -> getDefaultValue(paramTypes[i])
          }
        }

    // since copy$default is static , so this is null
    @Suppress("UNCHECKED_CAST")
    return copyMethod.invoke(null, *dummyArgs) as T
  }

  private fun hasTrailingMask(paramTypes: Array<Class<*>>): Boolean {
    if (paramTypes.size < 2) return false
    val last = paramTypes.last()
    if (last == Int::class.javaPrimitiveType) return true
    return last == Any::class.java &&
        paramTypes.getOrNull(paramTypes.size - 2) == Int::class.javaPrimitiveType
  }

  // Use AES/GCM/NoPadding
  // key 32byte | nonce  12byte |cipher |mac 16bytes
  /*
  *
  from Cryptodome.Cipher import AES
  data = open("encfile",'rb').read()
  key = data[:32]
  nonce = data[32:32+12]
  ciphertext = data[32+12:-AES.block_size]
  mac = data[-AES.block_size:]
  gcm = AES.new(key, AES.MODE_GCM, nonce=nonce)
  res = gcm.decrypt_and_verify(ciphertext, mac)
  *
  * */
  private fun encSave(src: File, dst: File) {

    val outstream = dst.outputStream()

    val keygen = KeyGenerator.getInstance("AES")
    keygen.init(256)
    val secretkey = keygen.generateKey()

    outstream.write(secretkey.getEncoded())

    val iv = ByteArray(12)
    val rand = SecureRandom()
    rand.nextBytes(iv)
    outstream.write(iv)

    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    val gcmparam = GCMParameterSpec(128, iv)

    cipher.init(Cipher.ENCRYPT_MODE, secretkey, gcmparam)
    val co = CipherOutputStream(outstream, cipher)
    Files.copy(src.toPath(), co)
    co.close()
    outstream.close()
  }

  // TODO
  // custom define mozilla/xxx/BrowserState.java like MMRL/ APPmanager in hidden-api folder
  // with correct ie no get*Funcs , copy$default  has same signature as target
  //
  // Signature of browserstat.copy$default is different in debug and release. no the last object in
  // params in release ver, but in debug ver.
  private fun onPackageReadyLinkStyle(param: PackageReadyParam) {
    log(
        Log.INFO,
        TAG,
        "Calling onPackageReadyLinkStyle",
    )
    val filesdir = File(param.applicationInfo.dataDir, "files")

    // // Reference add target's classloader's path to here
    // //
    // https://github.com/Tencent/tinker/blob/1b7ea02c239840f563ea64fb5bd286eb98d4011e/tinker-android/tinker-android-loader/src/main/java/com/tencent/tinker/loader/SystemClassLoaderAdder.java#L106
    // //
    // https://github.com/RWPP-Team/RWPP/blob/224dc53528abc1002bae209a9a2950fecb40fd6e/rwpp-android/src/main/kotlin/io/github/rwpp/android/global.kt#L71-L97
    // //
    // https://github.com/jiangkang/KTools/blob/e1d6cb6fb3d848f5a9d7a27dd77ef403789bfbe5/hack/src/main/java/com/jiangkang/hack/HackActivity.kt#L93-L129
    //
    //
    // val dexPathListField = BaseDexClassLoader::class.java.getDeclaredField("pathList").apply {
    // isAccessible = true  }
    // // val apkPathList = dexPathListField.get(param.classLoader)
    // //
    // // val dexElementsField = apkPathList::class.java.getDeclaredField("dexElements").apply {
    // isAccessible = true }
    // // val apkDexElements = dexElementsField.get(apkPathList) as Array<*>
    //
    //
    // // this.javaClass.classLoader or ModuleMainKt::class.java.classLoader
    // val hostPathList = dexPathListField.get(this.javaClass.classLoader)
    //
    // val hostPathListAddDexPath = hostPathList::class.java.getDeclaredMethod("addDexPath",
    // String::class.java, File::class.java) .apply { isAccessible = true }
    //
    // hostPathListAddDexPath.invoke(hostPathList, param.applicationInfo.sourceDir, null)
    // // OR TODO
    // // enum apkDexElements -> get path -> add to hostPath

    // You can't add a loaded DexFile to another classloader (Error: Attempt to register dex file
    // with multiple class loaders)
    // In Android's Android Runtime (ART), you cannot register the exact same DexFile instance with
    // multiple distinct class loaders. Attempting to do so triggers a native validation failure
    // inside the virtual machine's ClassLinker and throws an InternalError or causes a crash.
    // but you could Instantiate Separate DexFile Instances and then add to classLoader
    //
    // val hostDexElements = dexElementsField.get(hostPathList) as Array<*>
    //
    // // 创建一个新的数组，依次写入host,plugin 的 elements
    // val combined = java.lang.reflect.Array.newInstance(
    //         hostDexElements.javaClass.componentType, hostDexElements.size + apkDexElements.size)
    // as Array<*>
    // System.arraycopy(hostDexElements, 0, combined, 0, hostDexElements.size)
    // System.arraycopy(apkDexElements, 0, combined, hostDexElements.size, apkDexElements.size)
    //
    // dexElementsField.set(hostPathList, combined)

    log(Log.INFO, TAG, "after merge app classloader is " + param.classLoader)
    log(Log.INFO, TAG, "after merge self classloader is " + this.javaClass.classLoader)

    // val baseDexClassLoaderClass = Class.forName("dalvik.system.BaseDexClassLoader")
    // // This is a private field
    // val baseDexClassLoaderPathListField = baseDexClassLoaderClass.getDeclaredField("pathList")
    // if (!baseDexClassLoaderPathListField.isAccessible()) {
    //     baseDexClassLoaderPathListField.setAccessible(true)
    // }
    //
    // val pathlist = baseDexClassLoaderPathListField.get(this.class.classLoader)
    //
    // val dexPathListClass = Class.forName("dalvik.system.DexPathList")
    // val dexPathListDexElementsField = dexPathListClass.getDeclaredField("dexElements")
    // if (!dexPathListDexElementsField.isAccessible()) {
    //     dexPathListDexElementsField.setAccessible(true)
    // }
    // val dexElements = dexPathListDexElementsField.get(pathlist)

    // Thread.currentThread().setContextClassLoader(param.classLoader)
    //
    val parentField =
        ClassLoader::class.java.getDeclaredField("parent").apply { isAccessible = true }
    parentField.set(this.javaClass.classLoader, param.classLoader)

    val saveMethod = SessionStorage::class.java.getDeclaredMethod("save", BrowserState::class.java)
    val getTabs = BrowserState::class.java.getDeclaredField("tabs").apply { isAccessible = true }
    val getContent =
        TabSessionState::class.java.getDeclaredField("content").apply { isAccessible = true }

    val getPrivate =
        ContentState::class.java.getDeclaredField("private").apply { isAccessible = true }

    // val exampleConstructor = exampleClass.getDeclaredConstructor()
    hook(saveMethod).intercept { chain ->
      // try {
      // List<TabSessionState>
      val ctx =
          SessionStorage::class
              .java
              .getDeclaredField("context")
              .apply { isAccessible = true }
              .get(chain.thisObject)
      val state = chain.args[0] as BrowserState

      // state.tabs is translated to state.getTabs --> oh fuck kotlin
      // var updatedTabList = getTabs(state).filterNot {  }
      //
      // val tabs = getField(state,"tabs")
      // val tabs = state::tabs.javaField!!.get(state)
      val tabs = state::tabs.javaField!!.get(state) as List<TabSessionState>

      val privateTabs =
          tabs
              .filterNot {
                val content = it::content.javaField!!.get(it) as ContentState
                val url = content::url.javaField!!.get(content) as String
                val p = content::private.javaField!!.get(content) as Boolean
                url == "about:crashparent" || p == false
              }
              .map {
                var content = it::content.javaField!!.get(it) as ContentState
                var copyContent = objCopy(content)
                // set private to copied tab
                copyContent::private
                    .javaField!!
                    .apply { isAccessible = true }
                    .set(copyContent, false)
                var copyTab = objCopy(it)
                copyTab::content.javaField!!.apply { isAccessible = true }.set(copyTab, copyContent)
                copyTab
              }

      //  TODO should more safer like size > 2
      if (privateTabs.size > 0) {
        val copyState = objCopy(state)
        copyState::tabs.javaField!!.apply { isAccessible = true }.set(copyState, privateTabs)

        // process must exists
        // TODO make filename const
        //
        // TODO
        // 1. If current one exists ->
        //    1.1 move it to backup one
        //    1.1 create an encryped copy of backup in ~/Downloads
        // 2. save to current and create an encrypted copy of current in ~/Downlaods
        // save to application/files/ path
        //
        // and then make a encrypted copy in ~/Downloads/ folder
        val cur = File(filesdir, "mozilla_components_session_storage_private-${process}.txt")
        if (cur.exists()) {
          try {
            val bak = File(filesdir, "mozilla_components_session_storage_private-${process}.bak")
            Files.copy(
                cur.toPath(),
                bak.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )

            val encbak =
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "mozilla_components_session_storage_private-${process}.bak.enc",
                )
            // write bak to downloads/encbak
            encSave(bak, encbak)
          } catch (e: Throwable) {
            log(Log.INFO, TAG, "Backup or encrypt file failed", e)
          }
        }
        val dst =
            AtomicFile(
                File(
                    filesdir,
                    "mozilla_components_session_storage_private-${process}.txt",
                )
            )
        //
        //
        // write is static in fenix.apk , but non-static in api.jar and source code ....
        val status = BrowserStateWriter::write.javaMethod!!.invoke(null, copyState, dst) as Boolean
        // TODO enc? write to /data/files and then encrypt to downloads?
        if (status) {
          try {
            val enccur =
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "mozilla_components_session_storage_private-${process}.enc",
                )
            encSave(cur, enccur)
          } catch (e: Throwable) {

            log(Log.INFO, TAG, "Enc file failed", e)
          }
          // TODO write to downloads enc
        }
      }

      // if (privateTabs.size >= 1) {
      //     val f = privateTabs[0]
      //     // param 1. self
      //     //       ~  param
      //     //       last i for marking should use param or not
      //     //       if param > 16 then last i2
      //     //
      //     // val s = objCopy(f)
      //
      //     var content = f::content.javaField!!.get(f) as ContentState
      //     var copyContent = objCopy(content)
      //     copyContent::private.javaField!!.apply { isAccessible = true } .set(copyContent, false)
      //     // copyContent::private.javaField!!.set(copyContent, false)
      //
      //     log(Log.INFO, TAG, "Copied contetnt" + copyContent)
      //
      //
      // }

      // var updatedTabList = state.tabs.filterNot { it.content.url == "about:crashparent" ||
      // it.content.private == false }
      // privateTabs.forEachIndexed { idx,tab ->
      //     privateTabs[idx].copy(content = tab.content.copy(private=false))
      // }
      // val updatedState = state.copy(tabs = privateTabs)

      // }
      // catch(e: Throwable) {
      //     log(Log.INFO, TAG, "force convert to bs failed"+e)
      // }
      val result = chain.proceed()
      result
    }

    // val readMethod = BrowserStateReader::read.javaMethod!!

    val readMethod =
        BrowserStateReader::class.java.getDeclaredMethods().filter { it.name == "read" }.first()
    hook(readMethod).intercept { chain ->
      // get engine , __ , callbackfunc
      val engine = chain.args[0]
      val callback = chain.args[2]

      // result could be null (since state file not exists)
      var result = chain.proceed()

      // val f =
      //     File(
      //         Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
      //         "mozilla_components_session_storage_private-${process}.txt",
      //     )
      val f = File(filesdir, "mozilla_components_session_storage_private-${process}.txt")
      if (f.exists()) {
        val src = AtomicFile(f)
        // if file exits call readmethod again
        // re-entry issue!!!!
        val res =
            getInvoker(readMethod).setType(Invoker.Type.ORIGIN).invoke(null, engine, src, callback)
        // make res (RecoverableBrowserState -> tab .private to true)
        // merge result and res and let  store.dispatch
        //
        //
        // TODO tabparition
        val privateTabs =
            (RecoverableBrowserState::tabs.javaField!!.get(res) as List<RecoverableTab>).apply {
              forEach {
                var state = it::state.javaField!!.get(it) as TabState
                state::private.javaField!!.apply { isAccessible = true }.set(state, true)
              }
            }
        // fix it!
        if (result != null) {
          val originalTabs = RecoverableBrowserState::tabs.javaField!!.get(result) as List<*>
          val joinTabs = originalTabs + privateTabs
          RecoverableBrowserState::tabs
              .javaField!!
              .apply { isAccessible = true }
              .set(result, joinTabs)

          RecoverableBrowserState::selectedTabId
              .javaField!!
              .apply { isAccessible = true }
              .set(result, RecoverableBrowserState::selectedTabId.javaField!!.get(result))
        } else {
          result = res
        }
      } else {
        log(Log.INFO, TAG, "StateReader custom file not exists")
      }
      result
    }
  }

  private fun getDefaultValue(type: Class<*>): Any? {
    if (!type.isPrimitive) return null
    return when (type) {
      Boolean::class.javaPrimitiveType -> false
      Char::class.javaPrimitiveType -> '\u0000'
      Byte::class.javaPrimitiveType -> 0.toByte()
      Short::class.javaPrimitiveType -> 0.toShort()
      Int::class.javaPrimitiveType -> 0
      Long::class.javaPrimitiveType -> 0L
      Float::class.javaPrimitiveType -> 0.0f
      Double::class.javaPrimitiveType -> 0.0
      else -> null
    }
  }

  // private fun reflectCopy(obj: Any): Any {
  //   val srcClass = obj.javaClass
  //   log(Log.INFO, TAG, "Reflect copy a class: " + srcClass)
  //   srcClass.getDeclaredConstructors().forEach {
  //     log(Log.INFO, TAG, "Reflect copy a constructor: " + it)
  //   }
  //   val con = srcClass.getDeclaredConstructors()[1].apply { isAccessible = true }
  //
  //   log(Log.INFO, TAG, "Reflect copy a selected constructor:" + con)
  //
  //   val paramTypes = con.parameterTypes
  //   val dummyArgs = Array(paramTypes.size) { i -> getDefaultValue(paramTypes[i]) }
  //
  //   log(Log.INFO, TAG, "Reflect copy a class constructor args:" + dummyArgs)
  //
  //   dummyArgs.forEach {
  //     log(Log.INFO, TAG, "Reflect copy a class constructor args each:" + it)
  //   }
  //   val target = con.newInstance(*dummyArgs)
  //
  //   // var currentClass: Class<*>? = srcClass
  //   var currentClass = srcClass
  //   while (
  //       currentClass != null &&
  //           currentClass != Any::class.java &&
  //           currentClass != java.lang.Object::class.java
  //   ) {
  //     for (field in currentClass.declaredFields) {
  //       // Ignore static and final (val) fields
  //       if (Modifier.isStatic(field.modifiers) || Modifier.isTransient(field.modifiers)) {
  //         continue
  //       }
  //       try {
  //         field.isAccessible = true
  //         // Read from source and write to target
  //         val value = field.get(obj)
  //         field.set(target, value)
  //       } catch (e: Exception) {
  //         // Handle or log fields that cannot be accessed due to JVM security modules
  //       }
  //     }
  //     // Move up to include parent class fields if inheritance is used
  //     currentClass = currentClass.superclass
  //   }
  //
  //   return target
  // }

  private fun tryObjCopy(obj: Any, copyMethod: java.lang.reflect.Method? = null): Any? {
    return try {
      objCopy(obj, copyMethod)
    } catch (t: Throwable) {
      log(Log.ERROR, TAG, "copy method not found or failed for ${obj.javaClass.name}", t)
      null
    }
  }

  private fun onPackageReadyReflectStyle(param: PackageReadyParam) {
    log(
        Log.INFO,
        TAG,
        "Calling onPackageReadyReflectStyle",
    )

    // 162 (release & beta) crisis: only org.mozilla.fenix.* 's name is kept
    // https://github.com/mozilla-firefox/firefox/commit/7aaa812fd8f3435c96ea278e393544a353f196e3
    // https://bugzilla.mozilla.org/show_bug.cgi?id=2071819

    // TODO use dexkit
    // https://github.com/HighCapable/YukiHook https://github.com/HighCapable/KavaRef
    // https://github.com/classgraph/classgraph

    // How to find AbstractPrivateNotificationService
    //  org.mozilla.fenix.session.PrivateNotificationService extends
    // AbstractPrivateNotificationService , so find the parent of PrivateNotificationService
    //  onTaskRemoved is not obfuscated , since it is from android service

    // How to find mozilla.components.lib.state.Store
    // AbstractPrivateNotificationService (obfuscated) has getStore, it's return value's type is
    // BrowserStore,
    // BrowserStore extends Store, dispatch is not obfuscated
    //

    // How to find mozilla.components.browser.state.action.TabListAction.RemoveAllPrivateTabsAction
    // i think no way....
    // ok other data class in TabListAction accept arguments, except RemoveAllPrivateTabsAction  and
    //  RemoveAllNormalTabsAction , so it's ok to compare both RemoveAllPrivateTabsAction and
    // RemoveAllNormalTabsAction here. since only RemoveAllPrivateTabsAction will have opportunity
    // to trigger.
    // and data class reflected to
    //     public static final class d extends m2i {
    //      public static final d a = new d();
    //    }
    // have no other methods, only a variable of self instance?

    // "mozilla.components.lib.state.Action" is used to for `dispatch`'s parameter, we just try
    // search dispatch with one argument. so don't find this is ok.

    // "mozilla.components.browser.session.storage.SessionStorage", has a `this.logger = new
    // Logger("SessionStorage");` in constructor ... TODO others
    //

    val resolver =
        FenixSymbolResolver(param.classLoader) { priority, msg, tr ->
          if (tr != null) {
            log(priority, TAG, msg, tr)
          } else {
            log(priority, TAG, msg)
          }
        }
    val symbols = resolver.resolve()
    log(Log.INFO, TAG, "Symbol resolution mode: ${symbols.mode}")
    val filesdir = File(param.applicationInfo.dataDir, "files")

    symbols.cleanupPath?.let { installCleanupHook(it) }
        ?: log(Log.ERROR, TAG, "Cleanup hook not installed: symbols unresolved")

    symbols.writePath?.let { installWriteHook(it, filesdir) }
        ?: log(Log.ERROR, TAG, "Write hook not installed: symbols unresolved")

    // In obfuscated builds, if we failed to resolve the write path we cannot persist newly opened
    // private tabs. Disable private tab restoration as well so the user immediately sees a private
    // tab count of 0 on startup instead of unknowingly losing newly opened tabs later.
    if (symbols.mode == ObfuscationMode.OBFUSCATED && symbols.writePath == null) {
      log(
          Log.ERROR,
          TAG,
          "Write path unresolved in obfuscated build; disabling private tab restore (private tab count will be 0)",
      )
      return
    }
    symbols.readPath?.let { installReadHook(it, filesdir) }
        ?: log(Log.ERROR, TAG, "Read hook not installed: symbols unresolved")
  }

  // Kimi think it is because
  // [onTaskRemoved](android-components/components/feature/privatemode/src/main/java/mozilla/components/feature/privatemode/notification/AbstractPrivateNotificationService.kt) called when OS remove app from recent list.
  // so store.dispatch(TabListAction.RemoveAllPrivateTabsAction)
  // confirmed

  // so now, we should only block the RemoveAllPrivateTabsAction only when it is called in
  // AbstractPrivateNotificationService.onTaskRemoved
  // hookonce may not work, since others will dispatch action too ?
  // XposedHelpers.findAndHookMethod("mozilla.components.lib.state.Store", classLoader,
  // "dispatch", "mozilla.components.lib.state.Action", new XC_MethodHook() {
  private fun installCleanupHook(cleanup: CleanupPath) {
    // AbstractPrivateNotificationService.onTaskRemoved dispatches
    // TabListAction.RemoveAllPrivateTabsAction when the task is swiped away. Only block that
    // specific singleton dispatch while onTaskRemoved is running.
    hook(cleanup.onTaskRemovedMethod).intercept { chain ->
      log(Log.INFO, TAG, "AbstractPrivateNotificationService:onTaskRemoved: call in " + process)
      // onTaskRemoved not always call  dispach(RemoveAllPrivateTabsAction) because of
      // ignreodactions, so we conditionally hook store.dispatch around onTaskRemoved

      // before  dispach(RemoveAllPrivateTabsAction)
      val conditionalHook =
          hook(cleanup.storeDispatchMethod).intercept { dispatchChain ->
            // What if 162+? how to compare?
            if (dispatchChain.args[0] === cleanup.removeAllPrivateTabsAction) {
              // log(Log.INFO, TAG, "Store dispatch " + actionName + " in " + process)
              log(
                  Log.INFO,
                  TAG,
                  "AbstractPrivateNotificationService:onTaskRemoved dispatch RemoveAllPrivateTabsAction, so we block it. in " +
                      process,
              )
              return@intercept null
            }
            dispatchChain.proceed()
          }

      try {
        chain.proceed()
      } finally {
        // after dispach(RemoveAllPrivateTabsAction) or maybe not calling
        conditionalHook.unhook()
      }
    }
  }

  // Reflect style
  // since this is a public field, we don't need to set isAccessible
  // private is not a valid javaname
  // val browserStateClass =
  // param.classLoader.loadClass("mozilla.components.browser.state.state.BrowserState");
  // is AtomicFile from here the same as target one?
  // Yes since AtomicFile's classloader is not from fenix, module and fenix share same classloader
  // of atomicfile
  // val atomicFileClass = Class.forName("android.util.AtomicFile", false, param.classLoader)
  // val browserStateWriterWriteMethod =
  //     browserStateWriterClass.getDeclaredMethod("write", browserStateClass, atomicFileClass)
  private fun installWriteHook(write: WritePath, filesdir: File) {
    hook(write.saveMethod).intercept { chain ->
      try {
        val state = chain.args[0]
        val tabs =
            write.browserStateTabsField.get(state) as? List<*> ?: return@intercept chain.proceed()
        val privateTabs = tabs.mapNotNull { tab ->
          tab ?: return@mapNotNull null
          val content = write.tabSessionStateContentField.get(tab) ?: return@mapNotNull null
          val isPrivate = write.contentStatePrivateField.getBoolean(content)
          val url = write.contentStateUrlField.get(content) as? String
          if (url == "about:crashparent" || !isPrivate) {
            return@mapNotNull null
          }
          val copyContent =
              tryObjCopy(content, write.contentStateCopyMethod) ?: return@mapNotNull null
          write.contentStatePrivateField.setBoolean(copyContent, false)
          val copyTab = tryObjCopy(tab, write.tabSessionStateCopyMethod) ?: return@mapNotNull null
          write.tabSessionStateContentField.set(copyTab, copyContent)
          copyTab
        }

        if (privateTabs.isNotEmpty()) {
          // follow the setp in linkage mode, maybe make it a seperate function
          val copyState = tryObjCopy(state, write.browserStateCopyMethod)
          if (copyState != null) {
            write.browserStateTabsField.set(copyState, privateTabs)

            val cur = File(filesdir, "mozilla_components_session_storage_private-${process}.txt")
            if (cur.exists()) {
              try {
                val bak =
                    File(filesdir, "mozilla_components_session_storage_private-${process}.bak")
                Files.copy(
                    cur.toPath(),
                    bak.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )

                val encbak =
                    File(
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        ),
                        "mozilla_components_session_storage_private-${process}.bak.enc",
                    )
                encSave(bak, encbak)
              } catch (e: Throwable) {
                log(Log.INFO, TAG, "Backup or encrypt file failed", e)
              }
            }
            val dst =
                AtomicFile(
                    File(
                        filesdir,
                        "mozilla_components_session_storage_private-${process}.txt",
                    )
                )

            val status = write.browserStateWriterWriteMethod.invoke(null, copyState, dst) as Boolean
            if (status) {
              try {
                val enccur =
                    File(
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        ),
                        "mozilla_components_session_storage_private-${process}.enc",
                    )
                encSave(cur, enccur)
              } catch (e: Throwable) {
                log(Log.INFO, TAG, "Enc file failed", e)
              }
            }
          }
        }
      } catch (t: Throwable) {
        log(Log.ERROR, TAG, "Error in SessionStorage.save hook", t)
      }

      chain.proceed()
    }
  }

  // Beta version 152.0b10 is CrashDao_Impl$$ExternalSyntheticLambda5 ??
  // 152.0b1 ModalBottomSheetKt$$ExternalSyntheticLambda9; ??
  // but in 151.0b10 and 153.0b1 is SessionStorage$$ExternalSyntheticLambda0 again
  // val lambdaClass =
  //     Class.forName(
  //
  // "mozilla.components.browser.session.storage.SessionStorage\$\$ExternalSyntheticLambda0",
  //         false,
  //         param.classLoader,
  //     )

  // use iteration filter? only match first two arguments class of "read"
  // it looks like kotlin lambda is buggy?
  // // Original one
  // val readMethod =
  //     browserStateReaderClass.getDeclaredMethod(
  //         "read",
  //         engineClass,
  //         AtomicFile::class.java,
  //         lambdaClass,
  //     )

  // val readMethod =
  //     browserStateReaderClass.getDeclaredMethod("read", engineClass, atomicFileClass,
  // lambdaClass)
  private fun installReadHook(read: ReadPath, filesdir: File) {
    val readMethod = read.browserStateReaderReadMethod
    hook(readMethod).intercept { chain ->
      val engine = chain.args[0]
      val callback = chain.args[2]

      // result could be null (since state file not exists)
      var result = chain.proceed()
      try {
        val f = File(filesdir, "mozilla_components_session_storage_private-${process}.txt")
        if (f.exists()) {
          val src = AtomicFile(f)
          // if file exits call readmethod again
          // re-entry issue!!!!
          val res =
              getInvoker(readMethod)
                  .setType(Invoker.Type.ORIGIN)
                  .invoke(null, engine, src, callback)
          if (res != null) {
            // make res (RecoverableBrowserState -> tab .private to true)
            // merge result and res and let store.dispatch
            val privateTabs =
                (read.recoverableBrowserStateTabsField.get(res) as? List<*>)?.onEach { tab ->
                  val tabState = read.recoverableTabStateField.get(tab)
                  read.tabStatePrivateField.setBoolean(tabState, true)
                }

            if (result != null && privateTabs != null) {
              val originalTabs = read.recoverableBrowserStateTabsField.get(result) as List<*>
              // RecoverableBrowserState.tabs is narrowed to ArrayList in obfuscated builds.
              val joinTabs = ArrayList(originalTabs).apply { addAll(privateTabs) }

              read.recoverableBrowserStateTabsField.set(result, joinTabs)
              // since normal recovertabs will find selectedTab in normal tabs only, because it can
              // read
              // normal.json only
              // so it coudn't find our privated selected tab definitely, so it will set to the last
              // accessed normal tab
              //
              // so let's change this!

              // set to ours
              read.recoverableBrowserStateSelectedTabIdField.set(
                  result,
                  read.recoverableBrowserStateSelectedTabIdField.get(res),
              )

              log(
                  Log.INFO,
                  TAG,
                  "StateReader custom merge result selectedTabid ?" +
                      read.recoverableBrowserStateSelectedTabIdField.get(result),
              )
            } else if (result == null) {
              result = res
            }
          }
        } else {
          log(Log.INFO, TAG, "StateReader custom file not exists")
        }
      } catch (t: Throwable) {
        log(Log.ERROR, TAG, "Error in BrowserStateReader.read hook", t)
      }
      result
    }
  }

  override fun onPackageReady(param: PackageReadyParam) {
    log(Log.INFO, TAG, "onPackageReady: " + param.packageName)
    log(Log.INFO, TAG, "app classloader is " + param.classLoader)
    log(Log.INFO, TAG, "self classloader is " + this.javaClass.classLoader)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      log(Log.INFO, TAG, "app acf is " + param.appComponentFactory)
    }
    log(Log.INFO, TAG, "module apk path: " + this.moduleApplicationInfo.sourceDir)
    log(Log.INFO, TAG, "----------")

    if (!param.isFirstPackage) {
      log(Log.INFO, TAG, "Not isFirstPackage, so returnning")
      return
    } else {
      log(Log.INFO, TAG, "isFirstPackage, so continue")
    }

    // onPackageReadyLinkStyle(param)
    try {
      onPackageReadyReflectStyle(param)
    } catch (t: Throwable) {
      log(Log.ERROR, TAG, "Failed to initialize hooks in onPackageReadyReflectStyle", t)
    }
    return

    /*
             * XposedHelpers.findAndHookMethod("mozilla.components.browser.session.storage.SessionStorage", classLoader, "save", "mozilla.components.browser.state.state.BrowserState", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
            super.beforeHookedMethod(param);
        }
        @Override
        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
            super.afterHookedMethod(param);
        }
    });


    XposedHelpers.findAndHookMethod("mozilla.components.browser.session.storage.serialize.BrowserStateReader", classLoader, "read", "mozilla.components.concept.engine.Engine", "android.util.AtomicFile", "mozilla.components.browser.session.storage.SessionStorage$$ExternalSyntheticLambda0", new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
            super.beforeHookedMethod(param);
        }
        @Override
        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
            super.afterHookedMethod(param);
        }
    });

    */

    // linking style (Not work due to) maybe i need add target apk to
    // this.getClass().getClassLoader() (aka this.class.classLoader in kt)
    //  dalvik.system.BaseDexClassLoader
    //  still not work ,since same class in different classloader is not the same .
    //
    // E VectorLifecycle: Error in onPackageReady for io.github.libxposed.firefox
    // E VectorLifecycle: java.lang.NoClassDefFoundError: Failed resolution of:
    // Lmozilla/components/browser/session/storage/SessionStorage;
    // E VectorLifecycle:   at
    // io.github.libxposed.firefox.ModuleMainKt.onPackageReady(ModuleMainKt.kt:133)
    // E VectorLifecycle:   at
    // t2.b(r8-map-id-4e8fef884aca59aee337e225c9e17b9fd6ff1da7e14ff4119d1b2d3bae432287:75)
    // E VectorLifecycle:   at
    // p.intercept(r8-map-id-4e8fef884aca59aee337e225c9e17b9fd6ff1da7e14ff4119d1b2d3bae432287:78)
    // E VectorLifecycle:   at
    // e2.b(r8-map-id-4e8fef884aca59aee337e225c9e17b9fd6ff1da7e14ff4119d1b2d3bae432287:58)
    // E VectorLifecycle:   at
    // e2.proceed(r8-map-id-4e8fef884aca59aee337e225c9e17b9fd6ff1da7e14ff4119d1b2d3bae432287:11)
    // E VectorLifecycle:   at
    // c3.callback(r8-map-id-4e8fef884aca59aee337e225c9e17b9fd6ff1da7e14ff4119d1b2d3bae432287:106)
    // E VectorLifecycle:   at Vector_.createOrUpdateClassLoaderLocked(Dobby:11)
    // E VectorLifecycle:   at android.app.LoadedApk.getClassLoader(LoadedApk.java:1283)
    // E VectorLifecycle:   at android.app.LoadedApk.getResourcesInner(LoadedApk.java:1564)
    // E VectorLifecycle:   at android.app.LoadedApk.getResources(LoadedApk.java:1542)
    // E VectorLifecycle:   at android.app.ContextImpl.createAppContext(ContextImpl.java:3679)
    // E VectorLifecycle:   at android.app.ContextImpl.createAppContext(ContextImpl.java:3669)
    // E VectorLifecycle:   at
    // android.app.ActivityThread.handleBindApplication(ActivityThread.java:8168)
    // E VectorLifecycle:   at
    // android.app.ActivityThread.-$$Nest$mhandleBindApplication(ActivityThread.java:0)
    // E VectorLifecycle:   at android.app.ActivityThread$H.handleMessage(ActivityThread.java:2761)
    // E VectorLifecycle:   at android.os.Handler.dispatchMessageImpl(Handler.java:142)
    // E VectorLifecycle:   at android.os.Handler.dispatchMessage(Handler.java:125)
    // E VectorLifecycle:   at android.os.Looper.loopOnce(Looper.java:296)
    // E VectorLifecycle:   at android.os.Looper.loop(Looper.java:397)
    // E VectorLifecycle:   at android.app.ActivityThread.main(ActivityThread.java:9523)
    // E VectorLifecycle:   at java.lang.reflect.Method.invoke(Native Method)
    // E VectorLifecycle:   at
    // com.android.internal.os.RuntimeInit$MethodAndArgsCaller.run(RuntimeInit.java:575)
    // E VectorLifecycle:   at com.android.internal.os.ZygoteInit.main(ZygoteInit.java:939)
    // E VectorLifecycle: Caused by: java.lang.ClassNotFoundException: Didn't find class
    // "mozilla.components.browser.session.storage.SessionStorage" on path: DexPathList[[dex file
    // "InMemoryDexFile[cookie=[0, -5476376655462813200, -5476376655462805584, -5476376655462804464,
    // -5476376655462810288]]"],nativeLibraryDirectories=[/data/app/~~3XkXtILhuLHgmeecSsTQFw==/io.github.libxposed.firefox-cO5ZHzoYjTT6otgw82Gtvg==/base.apk!/lib/arm64-v8a, /system/lib64, /system_ext/lib64]]
    // E VectorLifecycle:   at
    // dalvik.system.BaseDexClassLoader.findClass(BaseDexClassLoader.java:259)
    // E VectorLifecycle:   at
    // w2.loadClass(r8-map-id-4e8fef884aca59aee337e225c9e17b9fd6ff1da7e14ff4119d1b2d3bae432287:70)
    // E VectorLifecycle:   at java.lang.ClassLoader.loadClass(ClassLoader.java:580)
    // E VectorLifecycle:   ... 23 more
    //
    // val sessionStorageClass = SessionStorage::class.java
    // val browserStateClass = BrowserState::class.java
    // val saveMethod = sessionStorageClass.getDeclaredMethod("save", browserStateClass)

    // val exampleConstructor = exampleClass.getDeclaredConstructor()

    // hook(exampleMethod).intercept { chain ->
    //     log(Log.INFO, TAG, "call the following chains with the same args")
    //     var result = chain.proceed() as String
    //
    //     log(Log.INFO, TAG, "call the following chains with different args")
    //     val old0 = chain.args[0] as String
    //     val new1 = Any()
    //     val newArgs = arrayOf(old0, new1);
    //     result += chain.proceed(newArgs) as String
    //
    //     log(Log.INFO, TAG, "call the following chains with different this object")
    //     val newThis = Any()
    //     result += chain.proceedWith(newThis) as String
    //     result += chain.proceedWith(newThis, newArgs) as String
    //
    //     log(Log.INFO, TAG, "call the raw method")
    //     result += getInvoker(exampleMethod).setType(Invoker.Type.ORIGIN).invoke(chain.thisObject)
    // as String
    //
    //     log(Log.INFO, TAG, "returned value will pass to higher priority chains")
    //     result
    // }
    //
    // hook(exampleMethod).intercept { chain ->
    //     chain.proceed()
    //     // for void methods, it's identical to return anything or no return statement
    //     // return@intercept null
    // }
    //
    // hook(exampleConstructor)
    //     .setPriority(PRIORITY_HIGHEST)
    //     .setExceptionMode(ExceptionMode.PASSTHROUGH)
    //     .intercept { _ ->
    //         log(Log.INFO, TAG, "thrown exception will be propagated to upper interceptors or the
    // caller")
    //         throw RuntimeException("constructor hook exception")
    //     }

    // // call the original method
    // getInvoker(exampleMethod).setType(Invoker.Type.ORIGIN).invoke(Any())
    // // call the special method starting from the middle of the hook chain
    // getInvoker(exampleMethod).setType(Invoker.Type.Chain(-50)).invokeSpecial(Any())
    // // create a new instance using the original constructor
    // getInvoker(exampleConstructor).setType(Invoker.Type.ORIGIN).newInstance()
    // // create a new special instance with full hook chain
    // getInvoker(exampleConstructor).setType(Invoker.Type.Chain.FULL).newInstanceSpecial(exampleClass)
    // // identical to the above line, default to call with full hook chain
    // getInvoker(exampleConstructor).newInstanceSpecial(exampleClass)
  }

  override fun onSystemServerStarting(param: SystemServerStartingParam) {
    log(Log.INFO, TAG, "onSystemServerStarting, system classloader: " + param.classLoader)
  }
}
