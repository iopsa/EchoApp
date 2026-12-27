# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
# Stage 14 release keeps: the JS bridge is called by reflection from
# the WebView (method names must survive R8), and the install result
# receiver is referenced from the manifest/broadcast intents.
-keepclassmembers class echo.celestine.app.CloneBridge {
    @android.webkit.JavascriptInterface public *;
}
-keep class echo.celestine.app.CloneBridge { *; }
-keep class echo.celestine.app.InstallResultReceiver { *; }
-keep class echo.celestine.app.engine.** { *; }

# Stage 18: release must open on device. Tauri/Wry and the plugin
# runtime are reached through JNI/reflection by name; keep them and
# our own package whole instead of relying on the generated rules
# alone. Still slim (dex ~2 MB); correctness over a few hundred KB.
-keep class echo.celestine.app.** { *; }
-keep class app.tauri.** { *; }
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class * extends android.app.Activity { *; }
-keep class * extends android.content.BroadcastReceiver { *; }
