# Keep WebRTC JNI / reflection classes
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

# Keep Firebase / Firestore models
-keepclassmembers class com.example.signaling.** { *; }
-keep @androidx.annotation.Keep class * { *; }
