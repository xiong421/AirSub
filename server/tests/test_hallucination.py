from app.hallucination import clean_and_filter_ja


def test_filters_common_whisper_hallucinations():
    assert clean_and_filter_ja("ご視聴ありがとうございました。") == ""
    assert clean_and_filter_ja("チャンネル登録よろしくお願いします") == ""
    assert clean_and_filter_ja("字幕提供：テスト") == ""
    assert clean_and_filter_ja("♪♪♪") == ""
    assert clean_and_filter_ja("あああああああ") == ""
    assert clean_and_filter_ja("。。。") == ""


def test_keeps_real_movie_dialogue():
    assert clean_and_filter_ja("ちょっと待って、それ本当なの？") == "ちょっと待って、それ本当なの？"
    assert clean_and_filter_ja("（音楽）君の名前は？") == "君の名前は？"
    assert clean_and_filter_ja("  行こう、もう時間がない。 ") == "行こう、もう時間がない。"
