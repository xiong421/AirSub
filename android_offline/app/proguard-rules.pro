# 保留 JNI 回调接口，避免混淆后 Rust 侧找不到方法签名
-keep class com.airsub.offline.engine.NativeAirSub { *; }
-keep interface com.airsub.offline.engine.NativeAirSub$Callback { *; }
-keep class * implements com.airsub.offline.engine.NativeAirSub$Callback {
    public void onEngineEventJson(java.lang.String);
}
