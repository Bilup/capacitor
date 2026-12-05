# R8 目前是关闭的（见 docs/ARCHITECTURE.md §2.4）。
# 这份规则先写好，等真机验证通过、准备开启 minifyEnabled 时直接用。

# JS 桥：@JavascriptInterface 标注的方法被 WebView 通过反射调用，
# R8 看不到引用会把它们裁掉 —— 而且不会构建失败，只会在运行时静默失效。
-keepclassmembers class org.bilup.app.web.Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class org.bilup.app.web.Bridge { *; }

# 保留行号，崩溃堆栈才有意义
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# WebView 的回调由框架反射调用（setWebViewClient 等），保守起见保留名字
-keep class org.bilup.app.web.BilupWebViewClient { *; }
