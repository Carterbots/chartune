# JNI bridge: native methods and the model classes constructed from C
# (SunState / PlaybackState) must keep their names and constructors.
-keep class com.chartune.walk.NativeEngine { native <methods>; }
-keep class com.chartune.walk.SunState { <init>(...); }
-keep class com.chartune.walk.PlaybackState { <init>(...); }
