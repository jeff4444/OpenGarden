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


# Roadmap #17: Shizuku starts this class by name in its own process.
-keep class me.kavishdevar.librepods.spatial.system.HeadTrackerService { *; }

# The helper is started by name with app_process, from this APK, as the shell user.
-keep class dev.opengarden.helper.daemon.Main { public static void main(java.lang.String[]); }
-keep class dev.opengarden.helper.daemon.Tool { public static void main(java.lang.String[]); }

# On-device adb (the helper's launcher): the pairing handshake is native code that is called
# from, and calls back into, these classes by name, and the certificate code finds its own
# classes by name.
-keep class io.github.muntashirakon.** { *; }
-keep class android.sun.security.** { *; }
