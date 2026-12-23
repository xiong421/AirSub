use std::collections::VecDeque;
use std::sync::OnceLock;

use regex::Regex;

/// Sakura-7B-Qwen2.5-v1.0 官方 System Prompt（不可魔改，与 PC 服务端 translator.py 1:1 一致）
pub const SAKURA_SYSTEM_PROMPT: &str = "你是一个轻小说翻译模型，可以流畅通顺地以日本轻小说的风格将日文翻译成简体中文，并联系上下文正确使用人称代词，不擅自添加原文中没有的代词。";

/// 构造 Sakura-7B-Qwen2.5-v1.0 官方 ChatML 多轮对话 Prompt
/// 与 KV Cache 最长公共前缀（LCP）复用天然契合：System 区块永不重算，连续两轮对白增量仅 Prefill 最新日文。
pub fn build_sakura_chatml_prompt(
    ja_text: &str,
    history: &VecDeque<(String, String)>,
    max_turns: usize,
) -> String {
    let mut prompt = String::with_capacity(512 + ja_text.len() * 2);
    prompt.push_str("<|im_start|>system\n");
    prompt.push_str(SAKURA_SYSTEM_PROMPT);
    prompt.push_str("<|im_end|>\n");

    let take_n = max_turns.min(history.len());
    let skip_n = history.len().saturating_sub(take_n);
    for (prev_ja, prev_zh) in history.iter().skip(skip_n) {
        prompt.push_str("<|im_start|>user\n将下面的日文文本翻译成中文：\n");
        prompt.push_str(prev_ja);
        prompt.push_str("<|im_end|>\n<|im_start|>assistant\n");
        prompt.push_str(prev_zh);
        prompt.push_str("<|im_end|>\n");
    }

    prompt.push_str("<|im_start|>user\n将下面的日文文本翻译成中文：\n");
    prompt.push_str(ja_text.trim());
    prompt.push_str("<|im_end|>\n<|im_start|>assistant\n");
    prompt
}

struct CleanPatterns {
    think_block: Regex,
    prefix_noise: Regex,
}

fn clean_patterns() -> &'static CleanPatterns {
    static PATS: OnceLock<CleanPatterns> = OnceLock::new();
    PATS.get_or_init(|| CleanPatterns {
        think_block: Regex::new(r"(?s)<think>.*?</think>").unwrap(),
        prefix_noise: Regex::new(r"^(?:中文|译文|翻译|字幕)[:：]\s*").unwrap(),
    })
}

/// 清理 Sakura 输出（剥离思考块、首行截断防啰嗦、去除前缀标签与外层成对引号）
pub fn clean_translation(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    let pats = clean_patterns();
    let without_think = pats.think_block.replace_all(raw, "");
    let first_line = match without_think
        .lines()
        .map(str::trim)
        .find(|ln| !ln.is_empty())
    {
        Some(ln) => ln,
        None => return String::new(),
    };
    let mut cleaned = pats.prefix_noise.replace(first_line, "").trim().to_string();
    let chars: Vec<char> = cleaned.chars().collect();
    if chars.len() >= 2 {
        let first = chars[0];
        let last = *chars.last().unwrap();
        let paired = matches!(
            (first, last),
            ('「', '」') | ('『', '』') | ('"', '"') | ('“', '”')
        );
        if paired {
            cleaned = chars[1..chars.len() - 1]
                .iter()
                .collect::<String>()
                .trim()
                .to_string();
        }
    }
    cleaned
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_exact_sakura_chatml_with_history() {
        let mut hist = VecDeque::new();
        hist.push_back((
            "ちょっと待って、それ本当なの？".to_string(),
            "等一下，那是真的吗？".to_string(),
        ));
        let p = build_sakura_chatml_prompt("うん、本当だよ。", &hist, 2);
        assert!(p.starts_with("<|im_start|>system\n你是一个轻小说翻译模型"));
        assert!(p.contains("<|im_start|>assistant\n等一下，那是真的吗？<|im_end|>"));
        assert!(p.ends_with("うん、本当だよ。<|im_end|>\n<|im_start|>assistant\n"));
    }

    #[test]
    fn cleans_prefixes_and_quotes() {
        assert_eq!(clean_translation("译文：「等一下，那是真的吗？」\n备注：口语"), "等一下，那是真的吗？");
        assert_eq!(clean_translation("<think>分析</think>\n我一定会找到你。"), "我一定会找到你。");
    }
}
