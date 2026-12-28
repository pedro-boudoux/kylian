# JNI entry points and structs constructed from native code (parakeet_jni.cpp).
-keep class com.kylian.dictation.local.NativeParakeet {
    native <methods>;
}
-keep class com.kylian.dictation.local.NativeToken {
    public <init>(byte[], int, int, float);
}

# The same for writer_jni.cpp.
-keep class com.kylian.dictation.writer.NativeWriter {
    native <methods>;
}
-keep class com.kylian.dictation.writer.NativeWriter$Listener {
    boolean onBytes(byte[]);
}
