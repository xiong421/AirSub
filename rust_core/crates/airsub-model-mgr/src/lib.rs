use std::fs::File;
use std::io::{BufReader, Read};
use std::path::Path;

use anyhow::{bail, Context, Result};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub const DEFAULT_HF_MIRROR: &str = "https://hf-mirror.com";
pub const OFFICIAL_HF_ENDPOINT: &str = "https://huggingface.co";

pub const SENSEVOICE_REPO: &str = "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17";
pub const SAKURA_7B_REPO: &str = "SakuraLLM/Sakura-7B-Qwen2.5-v1.0-GGUF";
pub const SAKURA_7B_DEFAULT_FILE: &str = "sakura-7b-qwen2.5-v1.0-iq4xs.gguf";

/// 模型下载清单项（仅保留 SenseVoiceSmall int8 + Sakura-7B-Qwen2.5-v1.0 唯一主线）
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ModelArtifactSpec {
    pub id: String,
    pub display_name: String,
    pub repo_id: String,
    pub filename: String,
    pub approx_size_mb: u32,
    pub mirror_url: String,
    pub official_url: String,
}

pub fn required_model_specs() -> Vec<ModelArtifactSpec> {
    vec![
        ModelArtifactSpec {
            id: "sensevoice_model".to_string(),
            display_name: "SenseVoiceSmall int8 日语语音识别模型".to_string(),
            repo_id: SENSEVOICE_REPO.to_string(),
            filename: "model.int8.onnx".to_string(),
            approx_size_mb: 229,
            mirror_url: format!(
                "{}/{}/resolve/main/model.int8.onnx",
                DEFAULT_HF_MIRROR, SENSEVOICE_REPO
            ),
            official_url: format!(
                "{}/{}/resolve/main/model.int8.onnx",
                OFFICIAL_HF_ENDPOINT, SENSEVOICE_REPO
            ),
        },
        ModelArtifactSpec {
            id: "sensevoice_tokens".to_string(),
            display_name: "SenseVoiceSmall 词表 (tokens.txt)".to_string(),
            repo_id: SENSEVOICE_REPO.to_string(),
            filename: "tokens.txt".to_string(),
            approx_size_mb: 1,
            mirror_url: format!(
                "{}/{}/resolve/main/tokens.txt",
                DEFAULT_HF_MIRROR, SENSEVOICE_REPO
            ),
            official_url: format!(
                "{}/{}/resolve/main/tokens.txt",
                OFFICIAL_HF_ENDPOINT, SENSEVOICE_REPO
            ),
        },
        ModelArtifactSpec {
            id: "sakura_7b_iq4xs".to_string(),
            display_name: "Sakura-7B-Qwen2.5-v1.0 (IQ4_XS 主力高精)".to_string(),
            repo_id: SAKURA_7B_REPO.to_string(),
            filename: SAKURA_7B_DEFAULT_FILE.to_string(),
            approx_size_mb: 4054,
            mirror_url: format!(
                "{}/{}/resolve/main/{}",
                DEFAULT_HF_MIRROR, SAKURA_7B_REPO, SAKURA_7B_DEFAULT_FILE
            ),
            official_url: format!(
                "{}/{}/resolve/main/{}",
                OFFICIAL_HF_ENDPOINT, SAKURA_7B_REPO, SAKURA_7B_DEFAULT_FILE
            ),
        },
    ]
}

/// GGUF 模型头部校验结果（支持校验官方 IQ4_XS 以及用户导入的更低量化 Sakura-7B 如 IQ3_M/IQ3_XS/Q3_K_M/Q4_0）
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GgufValidation {
    pub valid: bool,
    pub path: String,
    pub size_mb: u64,
    pub gguf_version: u32,
    pub quant_label: String,
    pub detail: String,
}

pub fn infer_quant_label(filename: &str) -> String {
    let lower = filename.to_ascii_lowercase();
    for (needle, label) in [
        ("iq4_xs", "IQ4_XS"),
        ("iq4xs", "IQ4_XS"),
        ("iq4_nl", "IQ4_NL"),
        ("iq3_m", "IQ3_M"),
        ("iq3_xs", "IQ3_XS"),
        ("iq3_xxs", "IQ3_XXS"),
        ("iq3_s", "IQ3_S"),
        ("iq2_m", "IQ2_M"),
        ("iq2_s", "IQ2_S"),
        ("iq2_xs", "IQ2_XS"),
        ("iq2_xxs", "IQ2_XXS"),
        ("q4_0", "Q4_0"),
        ("q4_k_m", "Q4_K_M"),
        ("q4_k_s", "Q4_K_S"),
        ("q3_k_l", "Q3_K_L"),
        ("q3_k_m", "Q3_K_M"),
        ("q3_k_s", "Q3_K_S"),
        ("q2_k", "Q2_K"),
        ("q5_k_m", "Q5_K_M"),
        ("q6_k", "Q6_K"),
        ("q6k", "Q6_K"),
    ] {
        if lower.contains(needle) {
            return label.to_string();
        }
    }
    "GGUF".to_string()
}

pub fn validate_gguf_file(path: impl AsRef<Path>) -> GgufValidation {
    let p = path.as_ref();
    let path_str = p.to_string_lossy().to_string();
    let file_name = p
        .file_name()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_default();
    let quant_label = infer_quant_label(&file_name);

    let meta = match std::fs::metadata(p) {
        Ok(m) => m,
        Err(e) => {
            return GgufValidation {
                valid: false,
                path: path_str,
                size_mb: 0,
                gguf_version: 0,
                quant_label,
                detail: format!("文件不存在或无权读取: {}", e),
            };
        }
    };
    let size_mb = meta.len() / (1024 * 1024);
    if meta.len() < 16 {
        return GgufValidation {
            valid: false,
            path: path_str,
            size_mb,
            gguf_version: 0,
            quant_label,
            detail: "文件过小，不是合法 GGUF 模型".to_string(),
        };
    }

    let mut f = match File::open(p) {
        Ok(f) => f,
        Err(e) => {
            return GgufValidation {
                valid: false,
                path: path_str,
                size_mb,
                gguf_version: 0,
                quant_label,
                detail: format!("打开文件失败: {}", e),
            };
        }
    };
    let mut header = [0u8; 8];
    if let Err(e) = f.read_exact(&mut header) {
        return GgufValidation {
            valid: false,
            path: path_str,
            size_mb,
            gguf_version: 0,
            quant_label,
            detail: format!("读取 GGUF 魔数失败: {}", e),
        };
    }
    if &header[0..4] != b"GGUF" {
        return GgufValidation {
            valid: false,
            path: path_str,
            size_mb,
            gguf_version: 0,
            quant_label,
            detail: "文件头不是 GGUF 魔数（可能下载未完成或格式错误）".to_string(),
        };
    }
    let version = u32::from_le_bytes([header[4], header[5], header[6], header[7]]);
    if size_mb < 1500 {
        return GgufValidation {
            valid: false,
            path: path_str,
            size_mb,
            gguf_version: version,
            quant_label,
            detail: format!(
                "文件体积仅 {} MB，不完整或非 Sakura-7B 量化模型（7B 低量化至少约 2.1GB~4.1GB）",
                size_mb
            ),
        };
    }

    GgufValidation {
        valid: true,
        path: path_str,
        size_mb,
        gguf_version: version,
        quant_label: quant_label.clone(),
        detail: format!("校验通过 ✓ (GGUF v{}, {}, {} MB)", version, quant_label, size_mb),
    }
}

pub fn compute_file_sha256(path: impl AsRef<Path>) -> Result<String> {
    let f = File::open(path.as_ref())
        .with_context(|| format!("无法打开文件计算 SHA256: {}", path.as_ref().display()))?;
    let mut reader = BufReader::with_capacity(1024 * 1024, f);
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 256 * 1024];
    loop {
        let n = reader.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let digest = hasher.finalize();
    Ok(digest.iter().map(|b| format!("{:02x}", b)).collect())
}

pub fn verify_model_bundle(sv_model: &Path, sv_tokens: &Path, sakura_gguf: &Path) -> Result<()> {
    if !sv_model.is_file() {
        bail!("缺少 SenseVoiceSmall 模型: {}", sv_model.display());
    }
    if !sv_tokens.is_file() {
        bail!("缺少 SenseVoiceSmall 词表: {}", sv_tokens.display());
    }
    let check = validate_gguf_file(sakura_gguf);
    if !check.valid {
        bail!("Sakura-7B 模型校验失败: {}", check.detail);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn infers_quant_labels() {
        assert_eq!(infer_quant_label("sakura-7b-qwen2.5-v1.0-iq4xs.gguf"), "IQ4_XS");
        assert_eq!(infer_quant_label("sakura-7b-qwen2.5-v1.0-IQ3_M.gguf"), "IQ3_M");
        assert_eq!(infer_quant_label("sakura-7b-qwen2.5-v1.0-IQ3_XS.gguf"), "IQ3_XS");
        assert_eq!(infer_quant_label("sakura-7b-qwen2.5-v1.0-Q3_K_M.gguf"), "Q3_K_M");
        assert_eq!(infer_quant_label("sakura-7b-qwen2.5-v1.0-Q4_0.gguf"), "Q4_0");
    }

    #[test]
    fn required_specs_only_include_sensevoice_and_sakura7b() {
        let specs = required_model_specs();
        assert_eq!(specs.len(), 3);
        assert!(specs.iter().any(|s| s.id == "sakura_7b_iq4xs"));
        assert!(!specs.iter().any(|s| s.id.contains("hymt") || s.id.contains("4b")));
    }
}
