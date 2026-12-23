use std::path::Path;
use std::sync::{Arc, Once};

use airsub_engine::{EventCallback, OfflineSubtitleEngine};
use airsub_model_mgr::{required_model_specs, validate_gguf_file};
use airsub_protocol::{EngineConfig, SubtitleEvent, SubtitleMode, ThermalLevel};
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use log::{error, info};
use serde::Serialize;

static LOG_INIT: Once = Once::new();

fn init_logging() {
    LOG_INIT.call_once(|| {
        #[cfg(target_os = "android")]
        {
            android_logger::init_once(
                android_logger::Config::default()
                    .with_max_level(log::LevelFilter::Info)
                    .with_tag("AirSubRust"),
            );
        }
    });
}

struct EngineHolder {
    engine: Option<OfflineSubtitleEngine>,
    jvm: Arc<JavaVM>,
    callback: Arc<GlobalRef>,
}

fn dispatch_event_to_kotlin(jvm: &Arc<JavaVM>, callback: &Arc<GlobalRef>, event: &SubtitleEvent) {
    let json = match serde_json::to_string(event) {
        Ok(s) => s,
        Err(e) => {
            error!("序列化字幕事件失败: {e}");
            return;
        }
    };
    let mut env = match jvm.attach_current_thread() {
        Ok(e) => e,
        Err(e) => {
            error!("attach_current_thread 失败: {e}");
            return;
        }
    };
    let j_json = match env.new_string(&json) {
        Ok(s) => s,
        Err(e) => {
            error!("创建事件 JString 失败: {e}");
            return;
        }
    };
    if let Err(e) = env.call_method(
        callback.as_obj(),
        "onEngineEventJson",
        "(Ljava/lang/String;)V",
        &[JValue::Object(&JObject::from(j_json))],
    ) {
        error!("回调 Kotlin onEngineEventJson 失败: {e}");
        let _ = env.exception_clear();
    }
}

#[derive(Serialize)]
struct DeviceCapabilities {
    arch: String,
    cpu_cores: usize,
    recommended_sakura_threads: usize,
    has_fp16: bool,
    has_dotprod: bool,
    has_i8mm: bool,
    has_adreno_opencl: bool,
    total_ram_mb: u64,
    page_size_bytes: usize,
}

fn probe_device_capabilities() -> DeviceCapabilities {
    let cpu_cores = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(8);
    // 为 4K 视频硬解与 UI 留 2 核，一加 13 8 核推荐 6 线程
    let recommended_sakura_threads = cpu_cores.saturating_sub(2).clamp(2, 6);

    let cpuinfo = std::fs::read_to_string("/proc/cpuinfo").unwrap_or_default();
    let lower = cpuinfo.to_ascii_lowercase();
    let has_fp16 = lower.contains("fphp") || lower.contains("asimdhp");
    let has_dotprod = lower.contains("asimddp");
    let has_i8mm = lower.contains("i8mm");

    let has_adreno_opencl = Path::new("/vendor/lib64/libOpenCL.so").exists()
        || Path::new("/system/vendor/lib64/libOpenCL.so").exists();

    let total_ram_mb = std::fs::read_to_string("/proc/meminfo")
        .ok()
        .and_then(|txt| {
            txt.lines()
                .find(|l| l.starts_with("MemTotal:"))
                .and_then(|l| l.split_whitespace().nth(1))
                .and_then(|kb| kb.parse::<u64>().ok())
                .map(|kb| kb / 1024)
        })
        .unwrap_or(0);

    #[cfg(unix)]
    let page_size_bytes = {
        extern "C" {
            fn sysconf(name: i32) -> isize;
        }
        // Linux _SC_PAGESIZE = 30
        let ps = unsafe { sysconf(30) };
        if ps > 0 { ps as usize } else { 4096 }
    };
    #[cfg(not(unix))]
    let page_size_bytes = 4096usize;

    DeviceCapabilities {
        arch: std::env::consts::ARCH.to_string(),
        cpu_cores,
        recommended_sakura_threads,
        has_fp16,
        has_dotprod,
        has_i8mm,
        has_adreno_opencl,
        total_ram_mb,
        page_size_bytes,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeCreate(
    env: JNIEnv,
    _class: JClass,
    callback_obj: JObject,
) -> jlong {
    init_logging();
    let jvm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(e) => {
            error!("获取 JavaVM 失败: {e}");
            return 0;
        }
    };
    let global_cb = match env.new_global_ref(callback_obj) {
        Ok(g) => Arc::new(g),
        Err(e) => {
            error!("创建 GlobalRef 失败: {e}");
            return 0;
        }
    };
    let holder = Box::new(EngineHolder {
        engine: None,
        jvm,
        callback: global_cb,
    });
    Box::into_raw(holder) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeStart(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    config_json: JString,
) -> jboolean {
    if handle == 0 {
        return JNI_FALSE;
    }
    let holder = unsafe { &mut *(handle as *mut EngineHolder) };
    let cfg_str: String = match env.get_string(&config_json) {
        Ok(s) => s.into(),
        Err(e) => {
            error!("读取 config_json 失败: {e}");
            return JNI_FALSE;
        }
    };
    let cfg: EngineConfig = match serde_json::from_str(&cfg_str) {
        Ok(c) => c,
        Err(e) => {
            error!("解析 EngineConfig JSON 失败: {e}");
            dispatch_event_to_kotlin(
                &holder.jvm,
                &holder.callback,
                &SubtitleEvent::EngineStatus {
                    ready: false,
                    stage: "error".to_string(),
                    detail: format!("引擎配置解析失败: {e}"),
                },
            );
            return JNI_FALSE;
        }
    };

    if let Some(mut old) = holder.engine.take() {
        old.shutdown();
    }

    let jvm = Arc::clone(&holder.jvm);
    let cb_ref = Arc::clone(&holder.callback);
    let event_cb: EventCallback = Arc::new(move |ev| {
        dispatch_event_to_kotlin(&jvm, &cb_ref, &ev);
    });

    #[cfg(feature = "native-full")]
    {
        match OfflineSubtitleEngine::start_native(cfg, event_cb) {
            Ok(eng) => {
                info!("AirSub 离线 Rust 引擎启动成功");
                holder.engine = Some(eng);
                JNI_TRUE
            }
            Err(e) => {
                error!("AirSub 离线引擎启动失败: {e}");
                dispatch_event_to_kotlin(
                    &holder.jvm,
                    &holder.callback,
                    &SubtitleEvent::EngineStatus {
                        ready: false,
                        stage: "error".to_string(),
                        detail: format!("模型加载失败: {e}"),
                    },
                );
                JNI_FALSE
            }
        }
    }

    #[cfg(not(feature = "native-full"))]
    {
        let _ = (cfg, event_cb);
        dispatch_event_to_kotlin(
            &holder.jvm,
            &holder.callback,
            &SubtitleEvent::EngineStatus {
                ready: false,
                stage: "error".to_string(),
                detail: "当前 libairsub_core.so 未启用 native-full 推理后端编译".to_string(),
            },
        );
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeFeedPcm(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    pcm_bytes: JByteArray,
    length: jint,
    media_active: jboolean,
) {
    if handle == 0 || length <= 0 {
        return;
    }
    let holder = unsafe { &*(handle as *const EngineHolder) };
    let Some(engine) = holder.engine.as_ref() else {
        return;
    };
    let len = length as usize;
    let mut signed_buf = vec![0i8; len];
    if env.get_byte_array_region(&pcm_bytes, 0, &mut signed_buf).is_ok() {
        let bytes: Vec<u8> = signed_buf.into_iter().map(|b| b as u8).collect();
        engine.feed_pcm16(bytes, media_active != JNI_FALSE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeFlush(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let holder = unsafe { &*(handle as *const EngineHolder) };
    if let Some(engine) = holder.engine.as_ref() {
        engine.flush();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeReset(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let holder = unsafe { &*(handle as *const EngineHolder) };
    if let Some(engine) = holder.engine.as_ref() {
        engine.reset();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeSetMode(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    mode: JString,
) {
    if handle == 0 {
        return;
    }
    let holder = unsafe { &*(handle as *const EngineHolder) };
    if let Some(engine) = holder.engine.as_ref() {
        if let Ok(s) = env.get_string(&mode) {
            let mode_str: String = s.into();
            engine.set_mode(SubtitleMode::from_str_lossy(&mode_str));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeSetThermalLevel(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    thermal_status: jint,
) {
    if handle == 0 {
        return;
    }
    let holder = unsafe { &*(handle as *const EngineHolder) };
    if let Some(engine) = holder.engine.as_ref() {
        engine.set_thermal_level(ThermalLevel::from_android_status(thermal_status));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeOnTrimMemory(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    level: jint,
) {
    if handle == 0 {
        return;
    }
    let holder = unsafe { &*(handle as *const EngineHolder) };
    if let Some(engine) = holder.engine.as_ref() {
        engine.on_trim_memory(level);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeDestroy(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    let mut holder = unsafe { Box::from_raw(handle as *mut EngineHolder) };
    if let Some(mut eng) = holder.engine.take() {
        eng.shutdown();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeValidateGguf(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let p: String = env.get_string(&path).map(Into::into).unwrap_or_default();
    let res = validate_gguf_file(&p);
    let json = serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeGetModelSpecsJson(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let specs = required_model_specs();
    let json = serde_json::to_string(&specs).unwrap_or_else(|_| "[]".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_airsub_offline_engine_NativeAirSub_nativeGetDeviceCapabilitiesJson(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let caps = probe_device_capabilities();
    let json = serde_json::to_string(&caps).unwrap_or_else(|_| "{}".to_string());
    env.new_string(json)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
