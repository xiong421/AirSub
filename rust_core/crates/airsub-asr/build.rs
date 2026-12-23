use std::env;
use std::path::PathBuf;

fn main() {
    println!("cargo:rerun-if-env-changed=AIRSUB_SHERPA_INCLUDE_DIR");
    println!("cargo:rerun-if-env-changed=AIRSUB_SHERPA_LIB_DIR");
    println!("cargo:rerun-if-changed=csrc/sherpa_asr_bridge.c");

    if env::var_os("CARGO_FEATURE_NATIVE_SHERPA").is_none() {
        return;
    }

    let include_dir = env::var("AIRSUB_SHERPA_INCLUDE_DIR")
        .expect("启用 native-sherpa 特性时必须设置 AIRSUB_SHERPA_INCLUDE_DIR");
    let lib_dir = env::var("AIRSUB_SHERPA_LIB_DIR")
        .expect("启用 native-sherpa 特性时必须设置 AIRSUB_SHERPA_LIB_DIR");

    cc::Build::new()
        .file("csrc/sherpa_asr_bridge.c")
        .include(&include_dir)
        .opt_level(3)
        .compile("airsub_sherpa_asr_bridge");

    let lib_path = PathBuf::from(&lib_dir);
    println!("cargo:rustc-link-search=native={}", lib_path.display());
    println!("cargo:rustc-link-lib=dylib=sherpa-onnx-c-api");
}
