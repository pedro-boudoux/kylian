# JNI entry points and structs constructed from native code (parakeet_jni.cpp).
-keep class com.kylian.dictation.local.NativeParakeet {
    native <methods>;
}
-keep class com.kylian.dictation.local.NativeToken {
    public <init>(byte[], int, int, float);
}

# LiteRT-LM's native code finds its Kotlin classes and their members by name.
-keep class com.google.ai.edge.litertlm.** { *; }
