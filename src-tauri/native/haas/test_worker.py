"""Synthetic token timing fixtures. No model or external packages required."""

import unittest

from worker import timed_segments


class Timings(unittest.TestCase):
    def phrases(self, pieces, gaps, lengths=None):
        lengths = lengths or [5] * len(pieces)
        events = []
        start = 0
        for i, frames in enumerate(lengths):
            events.append((i, start, start + frames))
            start += frames + (gaps[i] if i < len(gaps) else 0)
        text, rows = timed_segments(pieces, lambda ids: "".join(pieces[i] for i in ids),
                                    events, 0.08, start * 0.08)
        self.assertEqual(text, "".join(pieces))
        self.assertEqual(text, "".join(row["text"] for row in rows))
        self.assertTrue(all(a["end"] <= b["start"] for a, b in zip(rows, rows[1:])))
        self.assertTrue(all(row["start"] in [a * 0.08 for _, a, _ in events] and
                            row["end"] in [b * 0.08 for _, _, b in events] for row in rows))
        return [row["text"] for row in rows]

    def test_comma_and_particle_keep_breaths_inside_a_sentence(self):
        self.assertEqual(self.phrases(["今日は", "、", "海に", "行きます", "。"], [1, 8, 7, 8]),
                         ["今日は、海に行きます。"])
        self.assertEqual(self.phrases(["明日は、", "お休み。"], [12]), ["明日は、", "お休み。"])

    def test_brief_answers_repetitions_and_sentence_endings(self):
        self.assertEqual(self.phrases(["はい、", "はい。"], [4]), ["はい、", "はい。"])
        self.assertEqual(self.phrases(["はい、", "はい。"], [0]), ["はい、はい。"])
        self.assertEqual(self.phrases(["はい、", "はい、", "大丈夫です", "次は私です"], [6, 7, 3]),
                         ["はい、", "はい、", "大丈夫です", "次は私です"])
        self.assertEqual(self.phrases(["大丈夫です", "か", "？", "！", "はい。"], [5, 1, 0, 0]),
                         ["大丈夫ですか？！", "はい。"])
        self.assertEqual(self.phrases(["「本当？", "」", "って", "言った。"], [0, 2, 7]),
                         ["「本当？」って言った。"])

    def test_long_sentence_prefers_a_real_comma_and_never_invents_a_time(self):
        self.assertEqual(self.phrases(["今日は晴れたので", "、", "公園に行こう。"], [1, 1], [44, 2, 42]),
                         ["今日は晴れたので、", "公園に行こう。"])
        self.assertEqual(self.phrases(["切れ目の", "ない長い台詞"], [0], [44, 44]),
                         ["切れ目のない長い台詞"])

    @staticmethod
    def split(events, duration=4.0):
        pieces = ["あ", "。", "い", "う", "<0xC2>", "<0xA5>"]

        def decode(labels):
            return "".join(pieces[i] for i in labels).replace("<0xC2><0xA5>", "¥")

        return timed_segments(pieces, decode, events, 0.08, duration)

    def test_pause_and_punctuation_preserve_original_frame_offsets(self):
        text, segments = self.split([(0, 2, 4), (1, 4, 5), (2, 5, 8), (3, 20, 22)])
        self.assertEqual(text, "あ。いう")
        self.assertEqual([s["text"] for s in segments], ["あ。", "い", "う"])
        self.assertEqual(segments[0]["start"], 0.16)
        self.assertEqual(segments[1]["start"], 0.4)
        self.assertEqual(segments[2]["start"], 1.6)
        self.assertTrue(all(a["end"] <= b["start"] for a, b in zip(segments, segments[1:])))

    def test_same_frame_and_multibyte_pieces_stay_together(self):
        self.assertEqual(len(self.split([(0, 1, 2), (1, 2, 3), (2, 2, 3)])[1]), 1)
        self.assertEqual(self.split([(4, 0, 1), (5, 8, 9)])[1][0]["text"], "¥")

    def test_word_start_marker_does_not_hide_a_stop_or_become_a_cue(self):
        pieces = ["大丈夫。", "▁", "次は私。"]
        def decode(ids):
            return "".join(pieces[i] for i in ids).replace("▁", " ").strip()
        _, rows = timed_segments(pieces, decode, [(0, 1, 8), (1, 8, 9), (2, 14, 20)], 0.08, 2.0)
        self.assertEqual([s["text"] for s in rows], ["大丈夫。", "次は私。"])

    def test_empty_and_padded_tail(self):
        self.assertEqual(self.split([]), ("", []))
        self.assertEqual(self.split([(0, 6, 8)], 0.52)[1][0]["end"], 0.52)
        self.assertEqual(self.split([(0, 7, 8)], 0.52), ("あ", []))


if __name__ == "__main__":
    unittest.main()
