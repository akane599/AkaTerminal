# Compose and Material Icons ship their own R8 rules, so there's no blanket keep here: R8
# shrinks and optimizes them. A keep on androidx.compose.** kept all ~11k icon classes
# (half the dex) and blocked R8's Compose optimizations.
-dontwarn androidx.compose.**

# App code.
-keep class com.ivarna.akassh.** { *; }

# Embedded terminal (terminal-view + :terminal-emulator).
-keep class com.termux.** { *; }

# JSch loads its ciphers, key exchanges, signatures, MACs and compression by class name from
# its config table (Class.forName), so R8 sees no reference to them. The classes it can't find
# are optional integrations we don't ship (agent sockets, loggers, GSS-API).
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**

# BouncyCastle: the JCE provider registers its algorithms by class name.
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
# Used directly: AES-OCB (Mosh) and Ed25519/X25519 (keys, key exchange).
-keep class org.bouncycastle.crypto.modes.OCBBlockCipher { *; }
-keep class org.bouncycastle.crypto.engines.AESEngine { *; }
-keep class org.bouncycastle.crypto.**.Ed25519* { *; }
-keep class org.bouncycastle.crypto.**.X25519* { *; }
-dontwarn org.bouncycastle.**

# kotlinx.serialization looks serializers up through each @Serializable class's companion. The
# library ships the general rules; these keep ours even if the app keep above is narrowed.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses
-keepclassmembers @kotlinx.serialization.Serializable class com.ivarna.akassh.** {
    static ** Companion;
}
-keepclasseswithmembers class com.ivarna.akassh.** {
    kotlinx.serialization.KSerializer serializer(...);
}
