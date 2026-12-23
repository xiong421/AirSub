use std::env;
use std::path::PathBuf;

fn main() {
    println!("cargo:rerun-if-env-changed=AIRSUB_LLAMA_INCLUDE_DIR");
    println!("cargo:rerun-if-env-changed=AIRSUB_GGML_INCLUDE_DIR");
    println!("cargo:rerun-if-env-changed=AIRSUB_LLAMA_LIB_DIR");
    println!("cargo:rerun-if-env-changed=AIRSUB_LLAMA_STATIC");
    println!("cargo:rerun-if-changed=csrc/sakura_llama_bridge.h");
    println!("cargo:rerun-if-changed=csrc/sakura_llama_bridge.cpp");

    if env::var_os("CARGO_FEATURE_NATIVE_LLAMA").is_none() {
        return;
    }

    let llama_inc = env::var("AIRSUB_LLAMA_INCLUDE_DIR")
        .expect("启用 native-llama 特性时必须设置 AIRSUB_LLAMA_INCLUDE_DIR");
    let ggml_inc = env::var("AIRSUB_GGML_INCLUDE_DIR")
        .expect("启用 native-llama 特性时必须设置 AIRSUB_GGML_INCLUDE_DIR");
    let lib_dir = env::var("AIRSUB_LLAMA_LIB_DIR")
        .expect("启用 native-llama 特性时必须设置 AIRSUB_LLAMA_LIB_DIR");

    let target_os = env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let mut build = cc::Build::new();
    build
        .cpp(true)
        .file("csrc/sakura_llama_bridge.cpp")
        .include("csrc")
        .include(&llama_inc)
        .include(&ggml_inc)
        .opt_level(3);

    if target_os == "windows" {
        build.flag("/std:c++17").flag("/EHsc");
    } else {
        build.flag("-std=c++17");
    }

    build.compile("airsub_sakura_llama_bridge");

    let lib_path = PathBuf::from(&lib_dir);
    println!("cargo:rustc-link-search=native={}", lib_path.display());

    let use_static = env::var("AIRSUB_LLAMA_STATIC").unwrap_or_default() == "1";
    let use_backend_dl = env::var("AIRSUB_LLAMA_BACKEND_DL").unwrap_or_else(|_| {
        if target_os == "android" { "1".to_string() } else { "0".to_string() }
    }) == "1";
    let link_kind = if use_static { "static" } else { "dylib" };

    println!("cargo:rustc-link-lib={}=llama", link_kind);
    println!("cargo:rustc-link-lib={}=ggml", link_kind);
    println!("cargo:rustc-link-lib={}=ggml-base", link_kind);
    if !use_backend_dl {
        println!("cargo:rustc-link-lib={}=ggml-cpu", link_kind);
    }

    if target_os == "android" {
        println!("cargo:rustc-link-lib=c++_shared");
        println!("cargo:rustc-link-lib=log");
        println!("cargo:rustc-link-lib=dl");
    }
}
