# CircleDrop Android phone release keep rules (R8 full mode).
# Compose, AndroidX, Lifecycle, and Coroutines ship their own consumer rules.

# Preserve readable source file/line metadata for crash diagnostics (no secrets).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Preserve custom TLS/certificate, pairing, protocol, and LocalSend classes that
# interact with Android platform TLS/Keystore/Notification/Service callbacks.
-keep class com.dropit.core.DeviceCertIdentity { *; }
-keep class com.dropit.core.TlsPinning { *; }
-keep class com.dropit.core.Protocol { *; }
-keep class com.dropit.core.PairingManager { *; }
-keep class com.dropit.core.ClipboardHandler { *; }

# Keep Android entry points declared in AndroidManifest.xml (defensive).
-keep public class com.dropit.sender.MainActivity { *; }
-keep public class com.dropit.sender.TransferService { *; }
-keep public class com.dropit.sender.PhoneReceiveService { *; }

# Keep android.util.Log.d/v stripped in release if ever added; Log.i/w/e keep Run 5B redaction.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
