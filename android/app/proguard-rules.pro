# Preserve Flutter embedding and platform plugin entry points.
-keep class io.flutter.** { *; }
-keep class com.google.android.gms.nearby.** { *; }

# Our own JNI exports bind this class and its native method names.
-keepclasseswithmembernames,includedescriptorclasses class fr.pmietlicki.nonetchat.monitor.RecordingOwnedFile {
    native <methods>;
}

# Flutter includes optional Play deferred-component entry points. NoNetChat
# declares no deferred components and never instantiates these classes.
# Keep the exceptions limited to their absent Play Core dependencies.
-dontwarn com.google.android.play.core.splitcompat.SplitCompatApplication
-dontwarn com.google.android.play.core.splitinstall.SplitInstallException
-dontwarn com.google.android.play.core.splitinstall.SplitInstallManager
-dontwarn com.google.android.play.core.splitinstall.SplitInstallManagerFactory
-dontwarn com.google.android.play.core.splitinstall.SplitInstallRequest$Builder
-dontwarn com.google.android.play.core.splitinstall.SplitInstallRequest
-dontwarn com.google.android.play.core.splitinstall.SplitInstallSessionState
-dontwarn com.google.android.play.core.splitinstall.SplitInstallStateUpdatedListener
-dontwarn com.google.android.play.core.tasks.OnFailureListener
-dontwarn com.google.android.play.core.tasks.OnSuccessListener
-dontwarn com.google.android.play.core.tasks.Task
