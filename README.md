This is a *very very very* personal project.

I suffered from Firefox always been killed by OnePlus aggreesive background killer Athena and always crashing itself for no reason when i'm using private browsing.

So i mimicked how Firefox itself persisting and restoring normal tabs.

It will save to Public Download (encrypted) for backup and Firefox's data/files folder (for restoring)



Here's something i learned from making xposed module.

1. Since firefox is an open-source project. It is easy to use the class symbols from its published android-components.
This is so-called linkage mode. You can use its symbol via `compileOnly(org.mozilla....)`.

However there're a lot of problems beyond.

a. different classLoader.
The same name class in your xposed module is not the same class in Firefox App, since they have different classLoader.

I use `Vector` as Lsposed runtime, and as the document said
> The `VectorModuleClassLoader` is attached exclusively to the Xposed Framework's classloader branch, preventing the target app from discovering the module via reflection or `ClassLoader.getParent()` chain-walking.

so i have to manually set this xposed module's VectorModuleClassLoader's parent to target's classLoader

b. proguard issue
(see guardsqure.com proguard manul configuration optimizations -> class/marking/final method/marking/static field/generalization/class and etc)
Firefox use proguard to optimize apk, however this cause the problem.  Proguard will remove data class's getter/setter if it think nobody use it. and make some method static if it found there's no instance related calls in the method.

For example `BrowserState` has `tabs` properties in Kotlin, and in dependecy jar, it has getTabs and setTabs. However in target APK, they are gone. `tabs` is private in dependency jar, but public final in target APK.

data class has `copy$default` function, in dependency jar, it has a last argument `Object obj` which isn't used anywhere. and in target APK, this argument is removed. This make call `copy` (which will call `copy$default` underingly) in xposed side failed due to missing one last argument.

So you must call `copy$default` by yourself, which is a nightmare, since it's hard to call. You must calculate the count of mask (it depends on fields of the object, not the count of arguments of `copy$default`), and set their bits to all 1, which makes the arguments in `copy$default` won't override the value from the object to be copied passed in the first argument.

So this make the method signature differing between dependencies jar and target apk.



TODO
1. don't delete private thumbnail when restart?
2. Replace infinite mark for >=100 tabs
3. Write to context.getFiledir (how to get context? xposedbridge use internal api activitythread )
4. save selectedid ? and restore ?
5. sign with a constant key , ie https://download.dcloud.net.cn/keystore/Test.keystore
6. Try {} catch before chain.proceed to prevent affecting normal functionality

It requires root to copy private_state_file from Downloads to app filesdir, so the file will became root-owned in filesdir. And Firefox can't read files owned by root and thus restore failed.
The best way is to create txt by opening one private tab (then it will save to filesdir with correct permission). then you can `cat ~/Download/to_replace.txt > filesdir/to_be_replaced.txt`

## Fenix 162+ obfuscation

Starting with Fenix 162, `mozilla.components.*` class/method/field names are obfuscated by R8 in
release, beta, and nightly builds. At runtime `FenixSymbolResolver` probes canonical class names on
the target package's `ClassLoader` (never version codes): non-obfuscated builds (debug, F-Droid,
<162) resolve directly by name, while obfuscated builds resolve via DexKit using
`FenixDexQueries.kt` (string literals, structural types, and primary-constructor field order).
If the write path cannot be resolved in an obfuscated build, private-tab restoration is disabled so
the restored private tab count stays 0 instead of silently losing newly opened tabs.

To verify symbol resolution against a new Firefox Android release on a host machine (using
Taskcluster's R8 `mapping.txt` as ground truth, matched by `r8.pg_map_hash`), see
[`tools/symbol-verifier/`](tools/symbol-verifier/README.md).
