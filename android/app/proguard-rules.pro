# PrismCine Release ProGuard / R8 Rules
# 保护 JNA、Rust UniFFI 绑定与 libmpv JNI 回调不被混淆或裁剪

-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }

-keep class uniffi.cinedeck_core.** { *; }
-keepclassmembers class uniffi.cinedeck_core.** { *; }

-keep class tv.danmaku.ijk.media.player.** { *; }
-keepclassmembers class tv.danmaku.ijk.media.player.** { *; }

-keep class androidx.media3.** { *; }
-keepclassmembers class androidx.media3.** { *; }

-dontwarn com.sun.jna.**
-dontwarn java.awt.**
-dontwarn javax.naming.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
