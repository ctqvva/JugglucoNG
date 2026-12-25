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
-repackageclasses
-verbose
-keep,allowshrinking,allowoptimization class com.garmin.android.connectiq.IQDevice
-keep,allowshrinking,allowoptimization class com.garmin.android.connectiq.IQApp
-keep,allowshrinking,allowoptimization class android.widget.Spinner
#-keep class com.garmin.android.connectiq.IQMessage # Needed?
#-keep class tk.glucodata.MainActivity
#-keep,allowshrinking,allowoptimization class tk.glucodata.nums.item # Doesnt work

#-keepclassmembernames class tk.glucodata.GlucoseCurve { # doesnt work. Only refered from native code
#	void summaryready() ;
#}

# Anytime / Yuwell CT3 — keep ist.com.sdk JNI bridge intact.
# libalgorithm-jni.so resolves Java_ist_com_sdk_AlgorithmTools_* by exact symbol
# name, and reads/writes the data classes via JNI reflection (Get/Set Field IDs
# matched by name + signature).
-keep class ist.com.sdk.AlgorithmTools { *; }
-keepclasseswithmembernames class ist.com.sdk.AlgorithmTools { native <methods>; }
-keep class ist.com.sdk.LatestData { *; }
-keep class ist.com.sdk.HistoryData { *; }
-keep class ist.com.sdk.CurrentGlucose { *; }
-keep class ist.com.sdk.KRDecodeData { *; }
-keep class ist.com.sdk.SDKVersion { *; }
-keep class com.github.luben.zstd.** { *; }


# ML Kit structured meal responses are decoded by generated schema adapters.
-keep class tk.glucodata.ui.journal.MealPlate { *; }
-keep class tk.glucodata.ui.journal.MealIngredient { *; }
