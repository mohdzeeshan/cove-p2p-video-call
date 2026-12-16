# Release builds are minified with R8 and resource shrinking (see app/build.gradle).
# Rules are kept narrow; each block says why it exists.

# libwebrtc: its native code calls into Java by name (JNI FindClass/GetMethodID, @CalledByNative,
# classes loaded by name) and Java calls native methods. The AAR ships no consumer rules, so both
# packages stay untouched. org.jni_zero is the JNI helper bundled in the same jar: the native
# library loads org.jni_zero.JniZero by name, and without this rule PeerConnectionFactory
# initialisation aborts with ClassNotFoundException / "JNI DETECTED ERROR".
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
# The jar references JNI stub classes (org.jni_zero.*Jni, org.webrtc.*Jni) it does not contain.
-dontwarn org.webrtc.**
-dontwarn org.jni_zero.**

# React Native's own consumer rules already keep NativeModule implementations, @ReactProp setters,
# @DoNotStrip members and the bridge/TurboModule packages. These add what the app relies on: the
# Codegen spec (the module extends it and the C++ side binds to its method names) and the
# annotations React reads at runtime.
-keep class com.localcall.specs.** { *; }
-keepattributes RuntimeVisibleAnnotations,Signature,InnerClasses,EnclosingMethod
-keep @com.facebook.react.module.annotations.ReactModule class * { *; }
-keepclassmembers class * {
    @com.facebook.react.bridge.ReactMethod *;
}
