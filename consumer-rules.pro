# JNI resolves the Android bootstrap by class and method name.
-keep class moe.tlaster.iroh.IrohAndroid { native <methods>; }
# JNA looks up C entry points and struct fields by their Java names.
-keep class moe.tlaster.iroh.internal.** implements com.sun.jna.Library { *; }
-keep class moe.tlaster.iroh.internal.** extends com.sun.jna.Structure { *; }
-keep interface moe.tlaster.iroh.internal.** extends com.sun.jna.Callback { *; }
