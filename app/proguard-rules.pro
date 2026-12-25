# Preserve Kotlin metadata, annotations, and generic signatures for kotlinx.serialization & Retrofit
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod, RuntimeVisibleAnnotations

# kotlinx.serialization runtime & generated serializers across DTOs and sealed repository state
-keepclassmembers class kotlinx.serialization.** { *; }
-keep,includedescriptorclasses class com.vaultchat.app.**$$serializer { *; }
-keepclassmembers class com.vaultchat.app.** {
    *** Companion;
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    public static ** Companion;
}
-keepclassmembers class <1>$Companion {
    public kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.vaultchat.app.** { *; }

# Room entities, DAOs, and generated database implementation
-keep class com.vaultchat.app.data.local.entity.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }

# Firebase Cloud Messaging service and notification action receiver
-keep class com.vaultchat.app.core.notification.VaultChatMessagingService { *; }
-keep class com.vaultchat.app.core.notification.NotificationActionReceiver { *; }

# WebRTC native JNI callbacks
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Retrofit / OkHttp / Coroutines warnings
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn retrofit2.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
