# OkHttp ships its own consumer rules; these silence optional-platform warnings.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# history.json stores enum names (Phase.Done, …); keep them stable.
-keepclassmembers enum com.beamdrop.android.** { *; }
