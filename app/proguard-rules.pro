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

# BouncyCastle: BouncyCastleProvider.setup() registers algorithms reflectively via
# `<pkg>.<Name>$Mappings`, and JCA looks up SPI implementation classes by name. Keep only the
# provider packages required by AkaSSH (Mosh AES-OCB, SshKeyManager, CryptoBootstrap) and JSch,
# excluding unused legacy/vulnerable suites (GOST, X.509/PKIX, FrodoKEM, Camellia, SEED, SM2/3/4,
# IDEA, RC2/4/5/6, Serpent, ARIA, TEA/XTEA, etc.).
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.jcajce.provider.config.** { *; }
-keep class org.bouncycastle.jcajce.provider.util.** { *; }
-keep class org.bouncycastle.jcajce.provider.drbg.** { *; }
-keep class org.bouncycastle.jcajce.provider.kdf.** { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.BC { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.BC$* { *; }
-keep class org.bouncycastle.jcajce.provider.keystore.bc.** { *; }

# Asymmetric: Ed25519/Ed448/X25519/X448, EC/ECDSA/ECDH (excluding SM2 GM*), RSA, DH, DSA.
-keep class org.bouncycastle.jcajce.provider.asymmetric.EdEC { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EdEC$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.edec.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EC { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.EC$* { *; }
-keep class !org.bouncycastle.jcajce.provider.asymmetric.ec.GM*, !org.bouncycastle.jcajce.provider.asymmetric.ec.*GOST*, org.bouncycastle.jcajce.provider.asymmetric.ec.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DH { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DH$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.dh.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DSA { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.DSA$* { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.dsa.** { *; }
-keep class !org.bouncycastle.jcajce.provider.asymmetric.util.GOST3410Util, org.bouncycastle.jcajce.provider.asymmetric.util.** { *; }

# Symmetric & KDFs: AES, ChaCha20/Poly1305, Blowfish, Twofish, 3DES, PBKDF2/PBE/SCrypt/Argon2.
-keep class org.bouncycastle.jcajce.provider.symmetric.SymmetricAlgorithmProvider { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.util.** { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.AES$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ChaCha { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ChaCha$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Poly1305 { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Poly1305$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Blowfish { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Blowfish$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Twofish { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.Twofish$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.DESede { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.DESede$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2 { *; }
-keep class !org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2$*GOST*, org.bouncycastle.jcajce.provider.symmetric.PBEPBKDF2$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPKCS12 { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.PBEPKCS12$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.OpenSSLPBKDF { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.OpenSSLPBKDF$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.SCRYPT { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.SCRYPT$* { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ARGON2 { *; }
-keep class org.bouncycastle.jcajce.provider.symmetric.ARGON2$* { *; }

# Digests & HMACs: SHA-1/224/256/384/512, MD5, BLAKE2b/2s.
-keep class org.bouncycastle.jcajce.provider.digest.BCMessageDigest { *; }
-keep class org.bouncycastle.jcajce.provider.digest.DigestAlgorithmProvider { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA224 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA224$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA384 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA384$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA512$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.MD5 { *; }
-keep class org.bouncycastle.jcajce.provider.digest.MD5$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.Blake2b { *; }
-keep class org.bouncycastle.jcajce.provider.digest.Blake2b$* { *; }
-keep class org.bouncycastle.jcajce.provider.digest.Blake2s { *; }
-keep class org.bouncycastle.jcajce.provider.digest.Blake2s$* { *; }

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
