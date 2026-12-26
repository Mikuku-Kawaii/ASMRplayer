"""Offline Haas-ja runner. The host supplies mono float32 PCM, never media paths."""

import json
import os
import sys
from pathlib import Path


def emit(message):
    # Same bounded request/response protocol as the other embedded Python models.
    print("ASMR_CT2:" + json.dumps(message, ensure_ascii=True, allow_nan=False), flush=True)


STOPS = "。！？!?"
COMMAS = "、，,"
CLOSING = "」』）】”’"
REPLIES = {"はい", "うん", "いいえ", "ううん", "えっ", "え", "あっ", "そう", "へえ", "こんにちは", "こんばんは"}
ENDINGS = ("です", "ます", "でした", "ました", "ですね", "ですよ", "だよ", "だね",
           "だよね", "でしょ", "でしょう", "だな", "だぞ", "かな", "よね", "ないよ", "いいよ")


def phrase_break(left, right, gap_ms):
    """Prefer a complete thought to a breath. A long pause still stands on its own."""
    tail = left.rstrip(CLOSING)
    if gap_ms >= 960:
        return True
    if tail.endswith(tuple(STOPS)):
        return not (left.endswith(tuple(CLOSING)) and right.startswith(("って", "とい", "と思")))
    stem = tail.rstrip(COMMAS)
    if stem in REPLIES:
        # The comma itself may already occupy several encoder frames.
        repeated = right.rstrip(STOPS + COMMAS + CLOSING) == stem
        return gap_ms >= (320 if repeated else 480)
    # Don't separate particles, quoted speech or the ending of a polite question.
    if right.startswith(("です", "ます", "でした", "ました", "って", "けど", "ので", "のに")):
        return False
    if stem.endswith(ENDINGS):
        return gap_ms >= 240 and not right.startswith(("か", "ね", "よ", "が", "けど", "から", "とい"))
    if tail.endswith(tuple(COMMAS)) or stem.endswith(("を", "に", "の", "は", "が", "へ", "って", "ので", "けど", "ながら", "から")):
        return False
    return gap_ms >= 480


def timed_segments(pieces, decode, events, seconds_per_frame, duration):
    """Cut only between emitted tokens. Never estimate locations from character counts."""
    if not events:
        return "", []
    labels = [event[0] for event in events]
    text = decode(labels)
    if not text:
        return "", []
    # Consider only real boundaries between decoder frames. Decode short runs so
    # Japanese endings are visible even when they span several vocabulary pieces.
    candidates = [0]
    for i in range(1, len(events)):
        token, start, _ = events[i]
        previous, last, end = events[i - 1]
        if start <= last or start < end or (pieces[token].startswith("<0x") and pieces[previous].startswith("<0x")):
            continue
        following = pieces[token].lstrip("▁")
        if following and following[0] in STOPS + COMMAS + CLOSING + "…ー":
            continue
        if (round((start - end) * seconds_per_frame * 1000) >= 240
                or pieces[previous].endswith(tuple(STOPS + COMMAS + CLOSING))):
            if pieces[previous] == "▁" and candidates[-1] == i - 1:
                continue
            candidates.append(i)
    candidates.append(len(events))
    parts = [decode(labels[a:b]) for a, b in zip(candidates, candidates[1:])]
    cuts = [0]
    left = parts[0]
    for index, right in zip(candidates[1:-1], parts[1:]):
        gap = round((events[index][1] - events[index - 1][2]) * seconds_per_frame * 1000)
        if left and right and phrase_break(left, right, gap):
            cuts.append(index)
            left = ""
        left += right
    cuts.append(len(events))

    def segment(a, b, phrase):
        return {
            "text": phrase,
            "start": events[a][1] * seconds_per_frame,
            "end": min(duration, events[b - 1][2] * seconds_per_frame),
        }

    # Split long runs near the middle at a comma or actual pause. Never cut
    # through a token merely to hit a preferred subtitle length.
    def lines(a, b):
        phrase = decode(labels[a:b])
        span = events[b - 1][2] - events[a][1]
        if span * seconds_per_frame > 6.4 or len(phrase) > 36:
            middle = (events[a][1] + events[b - 1][2]) / 2
            choices = []
            for i in candidates:
                if not a < i < b:
                    continue
                prev, nxt = events[i - 1][2], events[i][1]
                if min(prev - events[a][1], events[b - 1][2] - nxt) * seconds_per_frame < 0.8:
                    continue
                comma = pieces[labels[i - 1]].endswith(tuple(COMMAS))
                if comma or (nxt - prev) * seconds_per_frame >= 0.48:
                    choices.append((abs((prev + nxt) / 2 - middle) / span - 0.15 * comma, i))
            if choices:
                _, i = min(choices)
                yield from lines(a, i)
                yield from lines(i, b)
                return
        if phrase:
            yield segment(a, b, phrase)

    result = [row for a, b in zip(cuts, cuts[1:]) for row in lines(a, b)]
    if "".join(row["text"] for row in result).replace(" ", "") != text.replace(" ", ""):
        result = [segment(0, len(events), text)]
    if any(not 0 <= row["start"] < row["end"] <= duration for row in result):
        # Keep the region-level transcript when the encoder's final frame is padded.
        return text, []
    return text, result


class Haas:
    def __init__(self, model):
        # One ONNX thread pool per task. The native decoder does small BLAS operations.
        os.environ["OPENBLAS_NUM_THREADS"] = "1"
        os.environ["MKL_NUM_THREADS"] = "1"
        import numpy as np
        import onnxruntime as ort
        from decoder import NativeDecoderWeights
        from runtime import FORMAT_VERSION, MelConfig, MelFrontend, Tokenizer

        self.np = np
        config = json.loads((model / "config.json").read_text(encoding="utf-8"))
        if (config["format"], config["model"], config["sample_rate"], config["precision"]) != (
            FORMAT_VERSION, "Haas-ja-v1.5", 16000, "int8"
        ):
            raise ValueError("unexpected model")
        self.config = config
        self.mode = config["modes"].index("verbatim")
        self.frame = config["mel"]["hop"] * config["subsampling"] / config["sample_rate"]
        self.frontend = MelFrontend(model, MelConfig(**config["mel"]))
        self.tokenizer = Tokenizer(model, config["punctuation"])
        self.weights = NativeDecoderWeights(model / "decoder.bin")
        options = ort.SessionOptions()
        options.intra_op_num_threads = min(4, os.cpu_count() or 1)
        options.inter_op_num_threads = 1
        self.encoder = ort.InferenceSession(
            str(model / "encoder.onnx"), options, providers=["CPUExecutionProvider"]
        )
        self.inputs = {
            "speaker_embedding": np.zeros((1, config["speaker_embedding_dim"]), dtype=np.float32),
            "speaker_weight": np.zeros(1, dtype=np.float32),
        }

    def transcribe(self, pcm):
        from decoder import NativeDecoderSession, greedy_chunk

        np = self.np
        audio = np.frombuffer(pcm, dtype="<f4")
        if not np.isfinite(audio).all():
            raise ValueError("invalid samples")
        result = {
            "text": "", "segments": [], "detected_language": "ja",
            "config": {"backend": "haas_ja", "model": self.config["model"],
                       "mode": "verbatim", "precision": "int8", "frame_ms": self.frame * 1000},
        }
        if audio.size < 2 * self.config["mel"]["hop"] or not np.any(audio):
            return result
        encoded, length = self.encoder.run(None, {"mel": self.frontend(audio)[None], **self.inputs})
        projected = np.ascontiguousarray(encoded[0, :int(length[0])], dtype=np.float32)
        # Reuse only the weights. Each region and context retry has independent state.
        decoder = NativeDecoderSession(
            self.weights, self.config["durations"], self.config["max_symbols"], mode=self.mode
        )
        events = []

        def joint(frame):
            # _emit receives the next frame, so capture the actual onset at the joint.
            token, advance = decoder._joint(projected[frame])
            if token != decoder.blank_id:
                events.append((token, frame, frame + max(advance, 1)))
            return token, advance

        greedy_chunk(len(projected), [], joint, decoder._emit,
                     blank_id=decoder.blank_id, max_symbols=decoder.max_symbols)
        result["text"], result["segments"] = timed_segments(
            self.tokenizer.pieces, self.tokenizer.text, events, self.frame, audio.size / 16000
        )
        return result


def main():
    recognizer = Haas(Path(sys.argv[1]) / "model")
    emit({"device": "Haas-ja-v1.5 · CPU INT8"})
    stream = sys.stdin.buffer
    while header := stream.readline(32768):
        if not header.endswith(b"\n"):
            raise ValueError("invalid header")
        request = json.loads(header)
        count = request["count"]
        if type(count) is not int or not 0 < count <= 320000 or request["language"] != "ja":
            raise ValueError("invalid request")
        pcm = stream.read(count * 4)
        if len(pcm) != count * 4:
            raise EOFError
        emit(recognizer.transcribe(pcm))


if __name__ == "__main__":
    try:
        main()
    except Exception:
        emit({"error": "Haas 日语识别失败，请在字幕识别设置中检测模型与运行库"})
        sys.exit(1)
