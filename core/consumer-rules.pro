# LiteRT-LM and sherpa-onnx call back into Kotlin/Java from JNI; keep their APIs intact.
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
