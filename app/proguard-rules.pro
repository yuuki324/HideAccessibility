# ---------------------------------------------------------------------------
# libxposed API 102 & Service R8 优化与防检测混淆配置
# ---------------------------------------------------------------------------

-dontwarn io.github.libxposed.**

# 允许混淆 XposedModule 入口类名，并由 R8 自动同步改写 META-INF/xposed/java_init.list，
# 消除明文入口类名特征的同时确保框架正常反射实例化与派发生命周期回调。
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
    public void onModuleLoaded(...);
    public void onSystemServerStarting(...);
    public void onPackageReady(...);
    public boolean onHotReloading(...);
    public void onHotReloaded(...);
}

# 严格隔离进程类边界：hook 包与 PackageNames 引用了 compileOnly 的 io.github.libxposed.api.*（仅存在于 system_server），
# 保留类边界禁止 R8 将其合并进 App UI 进程加载的类，但允许对其执行无用代码裁剪与名称混淆。
-keep,allowshrinking,allowobfuscation class app.hide.accessibility.hook.** { *; }
-keep,allowshrinking,allowobfuscation class app.hide.accessibility.utils.PackageNames { *; }

# libxposed-service 的 ContentProvider 与 Binder / Parcelable 通信桩（总计仅 ~20 KB）
-keep class io.github.libxposed.service.** { *; }
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}

# 将混淆后的内部类扁平收敛至根包，减小 DEX 字符串常量池体积并擦除包层级特征
-repackageclasses

# 消除 Kotlin 编译生成的参数非空校验调用及参数名字符串，兼顾热路径执行效率、体积精简与反逆向
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNullParameter(...);
    public static void checkExpressionValueIsNotNull(...);
    public static void checkNotNullExpressionValue(...);
    public static void checkParameterIsNotNull(...);
    public static void checkReturnedValueIsNotNull(...);
}
