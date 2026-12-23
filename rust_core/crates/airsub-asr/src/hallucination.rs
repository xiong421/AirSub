use std::sync::OnceLock;

use regex::Regex;

const EXACT_HALLUCINATIONS: &[&str] = &[
    "ご視聴ありがとうございました",
    "ご視聴ありがとうございました。",
    "ご視聴いただきありがとうございました",
    "ご視聴いただきありがとうございました。",
    "チャンネル登録よろしくお願いします",
    "チャンネル登録よろしくお願いします。",
    "チャンネル登録お願いします",
    "高評価よろしくお願いします",
    "おやすみなさい",
    "字幕提供",
    "字幕制作",
    "視聴ありがとうございました",
    "お疲れ様でした",
    "ありがとうございました",
    "ん",
    "あ",
    "う",
    "え",
    "お",
    "っ",
    "ー",
];

const VALID_SHORT_JA: &[&str] = &[
    "はい",
    "いいえ",
    "うん",
    "ううん",
    "だめ",
    "ダメ",
    "やめて",
    "待って",
    "本当",
    "ほんと",
    "なに",
    "何",
    "なぜ",
    "どうして",
    "すごい",
    "やばい",
    "行くよ",
    "行こう",
    "ごめん",
    "ありがとう",
    "おはよう",
    "ただいま",
    "おかえり",
    "もしもし",
    "よし",
    "ほら",
    "ねえ",
    "おい",
    "まあ",
    "えっ",
];

fn is_cjk_or_jp_punct(c: char) -> bool {
    matches!(c,
        '\u{3040}'..='\u{30ff}' |
        '\u{4e00}'..='\u{9fff}' |
        '、' | '。' | '！' | '？' | '「' | '」' | '『' | '』' | '（' | '）'
    )
}

fn is_kana_only(s: &str) -> bool {
    !s.is_empty() && s.chars().all(|c| matches!(c, '\u{3040}'..='\u{30ff}'))
}

/// 清理 SenseVoice 等模型在日文字符间插入的多余半角空格（线性时间零回溯）
fn strip_cjk_spaces(s: &str) -> String {
    let chars: Vec<char> = s.chars().collect();
    let mut out = String::with_capacity(s.len());
    let mut i = 0usize;
    while i < chars.len() {
        if chars[i].is_whitespace() {
            let prev = out.chars().last();
            let mut j = i + 1;
            while j < chars.len() && chars[j].is_whitespace() {
                j += 1;
            }
            let next = chars.get(j).copied();
            if prev.map(is_cjk_or_jp_punct).unwrap_or(false)
                && next.map(is_cjk_or_jp_punct).unwrap_or(false)
            {
                i = j;
                continue;
            }
            out.push(' ');
            i = j;
        } else {
            out.push(chars[i]);
            i += 1;
        }
    }
    out.trim().to_string()
}

/// 检测同一 1~6 字短串是否连续重复 >= 4 次（典型 ASR 解码死循环）
fn has_short_repeat_loop(s: &str) -> bool {
    let chars: Vec<char> = s.chars().collect();
    let n = chars.len();
    for unit_len in 1..=6 {
        if n < unit_len * 4 {
            continue;
        }
        for start in 0..=(n - unit_len * 4) {
            let pat = &chars[start..start + unit_len];
            let mut reps = 1usize;
            let mut pos = start + unit_len;
            while pos + unit_len <= n && &chars[pos..pos + unit_len] == pat {
                reps += 1;
                if reps >= 4 {
                    return true;
                }
                pos += unit_len;
            }
        }
    }
    false
}

struct CompiledPatterns {
    tag_prefix: Regex,
    punct_only: Regex,
    watch_thanks: Regex,
    subscribe: Regex,
    like_req: Regex,
    credit_prefix: Regex,
    music_wrap: Regex,
}

fn patterns() -> &'static CompiledPatterns {
    static PATS: OnceLock<CompiledPatterns> = OnceLock::new();
    PATS.get_or_init(|| CompiledPatterns {
        tag_prefix: Regex::new(r"^\s*(?:[\[\(（【][^\]\)）】]{1,12}[\]\)）】]\s*)+").unwrap(),
        punct_only: Regex::new(r"^[。、．，,\.!\?！？…・\s♪♫★☆\(\)（）\[\]【】「」『』\-ー~〜]+$")
            .unwrap(),
        watch_thanks: Regex::new(r"ご視聴.*ありがとう").unwrap(),
        subscribe: Regex::new(r"チャンネル.*登録").unwrap(),
        like_req: Regex::new(r"高評価.*お願い").unwrap(),
        credit_prefix: Regex::new(r"^(?:字幕|翻訳|制作|提供){1,2}[:：]").unwrap(),
        music_wrap: Regex::new(r"^[\s♪♫]+.*[\s♪♫]+$").unwrap(),
    })
}

/// 清理日语 ASR 输出并过滤电影 BGM/静音幻觉与无意义极短纯假名碎片；判定噪声则返回空串。
pub fn clean_and_filter_ja(text: &str) -> String {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let pats = patterns();
    let stripped_tags = pats.tag_prefix.replace(trimmed, "");
    let cleaned = strip_cjk_spaces(&stripped_tags);
    if cleaned.is_empty() {
        return String::new();
    }

    let normalized = cleaned
        .trim_end_matches(|c: char| "。！？!?…・.,、 ".contains(c))
        .trim();
    if normalized.is_empty() {
        return String::new();
    }
    if EXACT_HALLUCINATIONS.contains(&cleaned.as_str())
        || EXACT_HALLUCINATIONS.contains(&normalized)
    {
        return String::new();
    }

    let char_count = normalized.chars().count();
    if char_count <= 2 && is_kana_only(normalized) && !VALID_SHORT_JA.contains(&normalized) {
        return String::new();
    }

    if pats.punct_only.is_match(&cleaned)
        || pats.watch_thanks.is_match(&cleaned)
        || pats.subscribe.is_match(&cleaned)
        || pats.like_req.is_match(&cleaned)
        || pats.credit_prefix.is_match(&cleaned)
        || pats.music_wrap.is_match(&cleaned)
        || has_short_repeat_loop(&cleaned)
    {
        return String::new();
    }

    cleaned
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn removes_hallucinations_and_kana_noise() {
        assert_eq!(clean_and_filter_ja("ご視聴ありがとうございました。"), "");
        assert_eq!(clean_and_filter_ja("チャンネル登録よろしくお願いします"), "");
        assert_eq!(clean_and_filter_ja("♪ ♫ ♪"), "");
        assert_eq!(clean_and_filter_ja("きう？"), "");
        assert_eq!(clean_and_filter_ja("あああああ"), "");
        assert_eq!(clean_and_filter_ja("ちょっとちょっとちょっとちょっと"), "");
    }

    #[test]
    fn keeps_valid_short_ja_and_strips_cjk_spaces() {
        assert_eq!(clean_and_filter_ja("はい！"), "はい！");
        assert_eq!(clean_and_filter_ja("ちょっと 待って、 それ 本当 なの？"), "ちょっと待って、それ本当なの？");
        assert_eq!(clean_and_filter_ja("[音楽] 大丈夫だよ"), "大丈夫だよ");
    }
}
