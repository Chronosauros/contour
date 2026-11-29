# release, beta and cn: shrinking, optimisation and renaming (owner 28.11.2026, Google Play R8 recommendation "Obfuscation isn't
# enabled": classes.dex 3.63 -> 3.22 MB, APK -393 KB). Google Play retraces with the mapping.txt inside the AAB; for a trace pasted from a
# GitHub or cn APK keep app/outputs/mapping/<variant>/mapping.txt of every release (retrace). The perf build stays unrenamed
# (proguard-perf.pro) for Perfetto and simpleperf. Line numbers stay in the traces; exception names stay readable in the USB log.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepnames class * extends java.lang.Throwable

# Google Play's edge-to-edge check looks for the call to androidx.activity.EdgeToEdge.enable (enableEdgeToEdge() in Kotlin). R8 inlined
# it into MainActivity, so the Release dashboard said "Edge-to-edge may not display for all users" for 1.8.0-1.8.3 although the app calls
# it. Kept, the method stays and MainActivity calls it.
-keep class androidx.activity.EdgeToEdge {
    public static void enable(...);
}
