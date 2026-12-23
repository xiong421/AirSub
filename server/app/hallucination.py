from __future__ import annotations

import re

# 电影静音/BGM 段 Whisper 常见的日语幻觉短语
_EXACT_HALLUCINATIONS = {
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
}

_PATTERN_HALLUCINATIONS = [
    re.compile(r"^[。、．，,\.!\?！？…・\s♪♫★☆\(\)（）\[\]【】「」『』\-ー~〜]+$"),
    re.compile(r"ご視聴.*ありがとう"),
    re.compile(r"チャンネル.*登録"),
    re.compile(r"高評価.*お願い"),
    re.compile(r"^(?:字幕|翻訳|制作|提供){1,2}[:：]"),
    re.compile(r"^[\s♪♫]+.*[\s♪♫]+$"),
    # 同一短串连续重复 >= 4 次（典型 Whisper 解码循环）
    re.compile(r"(.{1,6})\1{3,}"),
]

_TAG_PREFIX_RE = re.compile(r"^\s*(?:[\[\(（【][^\]\)）】]{1,12}[\]\)）】]\s*)+")
_CJK_SPACE_RE = re.compile(
    r"(?<=[\u3040-\u30ff\u4e00-\u9fff、。！？「」『』（）])\s+(?=[\u3040-\u30ff\u4e00-\u9fff、。！？「」『』（）])"
)


_VALID_SHORT_JA = {
    "はい", "いいえ", "うん", "ううん", "だめ", "ダメ", "やめて", "待って",
    "本当", "ほんと", "なに", "何", "なぜ", "どうして", "すごい", "やばい",
    "行くよ", "行こう", "ごめん", "ありがとう", "おはよう", "ただいま", "おかえり",
    "もしもし", "よし", "ほら", "ねえ", "おい", "まあ", "えっ",
}

_KANA_ONLY_RE = re.compile(r"^[\u3040-\u30ffー]+$")


def clean_and_filter_ja(text: str) -> str:
    """清理识别文本并过滤常见电影 BGM/静音幻觉与极短杂音碎片，若判定为噪声则返回空字符串。"""
    if not text:
        return ""
    cleaned = text.strip()
    cleaned = re.sub(r"\s+", " ", cleaned)
    cleaned = _TAG_PREFIX_RE.sub("", cleaned).strip()
    # 清理 SenseVoice 等模型在日文字符间插入的多余半角空格
    cleaned = _CJK_SPACE_RE.sub("", cleaned).strip()
    if not cleaned:
        return ""

    normalized = cleaned.rstrip("。！？!?…・.,、 ")
    if not normalized:
        return ""
    if cleaned in _EXACT_HALLUCINATIONS or normalized in _EXACT_HALLUCINATIONS:
        return ""

    # 过滤动画/电影中喘气、脚步、拟声词产生的 1~2 字无意义纯假名碎片 (如 は？ へ？ すが？ きう？)
    if len(normalized) <= 2 and _KANA_ONLY_RE.match(normalized) and normalized not in _VALID_SHORT_JA:
        return ""

    for pat in _PATTERN_HALLUCINATIONS:
        if pat.search(cleaned):
            return ""

    return cleaned
