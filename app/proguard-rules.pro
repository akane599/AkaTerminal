# Compose and Material Icons ship their own R8 rules, so there's no blanket keep here: R8
# shrinks and optimizes them. A keep on androidx.compose.** kept all ~11k icon classes
# (half the dex) and blocked R8's Compose optimizations.
-dontwarn androidx.compose.**

# App entry points (also emitted by AAPT2 from AndroidManifest.xml).
-keep class com.ivarna.akassh.AkaSshApp { <init>(); }
-keep class com.ivarna.akassh.MainActivity { <init>(); }
-keep class com.ivarna.akassh.core.service.ConnectionService { <init>(); }

# Embedded terminal: keep terminal-view View/client classes and the TerminalSessionClient
# callback boundary. R8 traces every :terminal-emulator method/field invoked by terminal-view
# and shrinks unreferenced emulator helpers.
-keep class com.termux.view.** { *; }
-keep class com.termux.terminal.TerminalSessionClient { *; }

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

# kotlinx.serialization looks serializers up through each @Serializable class's companion and
# serializes @Serializable enum names verbatim in the encrypted vault JSON.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,Signature
-keep @kotlinx.serialization.Serializable class com.ivarna.akassh.** { *; }
-keep class com.ivarna.akassh.**$$serializer { *; }
-keepclassmembers @kotlinx.serialization.Serializable class com.ivarna.akassh.** {
    static ** Companion;
}
-keepclasseswithmembers class com.ivarna.akassh.** {
    kotlinx.serialization.KSerializer serializer(...);
}
