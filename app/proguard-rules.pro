# osmdroid uses reflection in places; keep its model classes
-keep class org.osmdroid.** { *; }
-dontwarn org.osmdroid.**
# Play Services location
-dontwarn com.google.android.gms.**
# Kotlin coroutines internal service loader noise
-dontwarn kotlinx.coroutines.**
