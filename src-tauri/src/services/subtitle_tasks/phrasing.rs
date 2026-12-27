//! Join only the actual text on either side of an artificial decoder boundary.
//! Never copy a neighbour's words from an overlapping context retry.
use super::{SubtitleCueDto, SubtitleDocument};
use crate::domain::asr::AsrRecord;
use crate::services::{asr_quality, dialogue_review};
use std::collections::BTreeSet;

fn continuation(left: &str, right: &str) -> bool {
    let stem = |c| matches!(c, '、' | '，' | ',' | '。' | '？' | '！' | '?' | '!');
    let a = left.trim_end_matches(stem);
    let b = right.trim_end_matches(stem);
    let reply = |s: &str| {
        matches!(
            s,
            "はい"
                | "うん"
                | "いいえ"
                | "ううん"
                | "えっ"
                | "そう"
                | "あっ"
                | "こんにちは"
                | "こんばんは"
        )
    };
    !a.is_empty() && !b.is_empty() && a != b && !reply(a) && !reply(b) && open_ending(left)
}
fn open_ending(left: &str) -> bool {
    let a = left.trim_end_matches(['、', '，', ',']);
    !left.ends_with(['。', '？', '！', '!', '?', '」', '』'])
        && [
            "を",
            "が",
            "に",
            "の",
            "は",
            "へ",
            "って",
            "から",
            "ので",
            "けど",
            "ながら",
            "たり",
        ]
        .iter()
        .any(|suffix| a.ends_with(suffix))
}

// A tail ending in a connective can still merge with the next window.
// The head can also be absorbed after a seek if the preceding window is missing.
pub(super) fn waiting_for_neighbour(doc: &SubtitleDocument, cue: &SubtitleCueDto) -> bool {
    if !doc.source_key.starts_with("sensevoice:") || timed_unedited(doc, cue).is_none() {
        return false;
    }
    let chunk = cue.index / 1000;
    let start = chunk as i64 * super::CHUNK_MS;
    (chunk > 0 && cue.start_ms - start <= 480 && !doc.completed_chunks.contains(&(chunk - 1)))
        || (start + super::CHUNK_MS - cue.end_ms <= 480
            && !doc.completed_chunks.contains(&(chunk + 1))
            && open_ending(&cue.text))
}

fn timed_unedited<'a>(doc: &'a SubtitleDocument, cue: &SubtitleCueDto) -> Option<&'a AsrRecord> {
    let id = cue.index;
    let record = doc.asr_records.get(&id)?;
    if record.human_confirmed
        || record.confirmed_no_speech
        || record.selected_attempt != 0
        || record.continuation_attempt.is_some()
        || !record.dialogue_review_history.is_empty()
        || doc.non_dialogue_cues.contains(&id)
        || doc.original_corrections.contains_key(&id)
        || doc.translation_corrections.contains_key(&id)
        || doc.translations.contains_key(&id)
        || doc.translation_failures.contains_key(&id)
        || doc.model_corrections.contains_key(&id)
        || doc.model_reviews.contains_key(&id)
    {
        return None;
    }
    let core = record.attempts.first()?;
    if record.language != "ja" && core.result.detected_language.as_deref() != Some("ja") {
        return None;
    }
    let time = |seconds: f64| core.start_ms + (seconds * 1000.).round() as i64;
    (asr_quality::reliable_segments(&core.result, core.end_ms - core.start_ms)
        && core.result.segments.iter().any(|s| {
            time(s.start) == cue.start_ms && time(s.end) == cue.end_ms && s.text.trim() == cue.text
        }))
    .then_some(record)
}

pub(super) fn join_windows(
    doc: &mut SubtitleDocument,
    fresh: &BTreeSet<usize>,
    current: usize,
    context_ms: i64,
) {
    if !doc.reference_subtitles.is_empty() || !doc.source_key.starts_with("sensevoice:") {
        return;
    }
    // Reverse order keeps earlier positions valid after removing a right-hand fragment.
    for i in (1..doc.original.len()).rev() {
        let (a, b) = (&doc.original[i - 1], &doc.original[i]);
        let chunks = [a.index / 1000, b.index / 1000];
        if !chunks.contains(&current)
            || !chunks.iter().all(|n| fresh.contains(n))
            || !(0..=480).contains(&(b.start_ms - a.end_ms))
            || b.end_ms - a.start_ms > 6400
            || a.text.chars().count() + b.text.chars().count() > 36
            || !continuation(&a.text, &b.text)
        {
            continue;
        }
        let (Some(left), Some(right)) = (timed_unedited(doc, a), timed_unedited(doc, b)) else {
            continue;
        };
        if left.model != right.model
            || !matches!(left.model.as_str(), "haas_ja" | "kotoba_whisper")
            || left.attempts[0].end_ms != right.attempts[0].start_ms
            || left.attempts.len() + right.attempts.len() > 7
        {
            continue;
        }
        let tail = doc.original.remove(i);
        let cue = &mut doc.original[i - 1];
        cue.text.push_str(&tail.text);
        cue.end_ms = tail.end_ms;
        doc.rule_corrections.remove(&tail.index);
        doc.rule_corrections.remove(&cue.index);
        let extra = doc
            .asr_records
            .remove(&tail.index)
            .expect("checked right fragment");
        let kept = doc
            .asr_records
            .get_mut(&cue.index)
            .expect("checked left fragment");
        kept.continuation_attempt = Some(kept.attempts.len());
        kept.attempts.extend(extra.attempts);
        kept.pending_audio_review |= extra.pending_audio_review;
        if kept.note.is_empty() {
            kept.note = extra.note;
        }
        kept.dialogue_review = None;
        dialogue_review::finish_local_attempts(cue, kept, context_ms);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::domain::asr::SegmentEvidence;

    fn pair(engine: &str, left: &str, right: &str, gap_ms: i64) -> SubtitleDocument {
        let edge = if engine == "haas_ja" { 20_000 } else { 12_000 };
        let next = if edge == 20_000 { 1000 } else { 1 };
        let mut doc = SubtitleDocument::new("v".into(), "sensevoice:fixture".into(), vec![], true);
        for (index, begin, end, from, to, text) in [
            (0, 0, edge, edge - 1500, edge, left),
            (next, edge, edge + 8000, edge + gap_ms, edge + 1600, right),
        ] {
            let mut record = dialogue_review::tests::record();
            record.model = engine.into();
            let core = &mut record.attempts[0];
            core.start_ms = begin;
            core.end_ms = end;
            core.result.text = text.into();
            core.result.segments = vec![SegmentEvidence {
                start: (from - begin) as f64 / 1000.,
                end: (to - begin) as f64 / 1000.,
                text: text.into(),
                ..Default::default()
            }];
            doc.asr_records.insert(index, record);
            doc.original.push(SubtitleCueDto {
                index,
                start_ms: from,
                end_ms: to,
                text: text.into(),
            });
        }
        doc
    }

    #[test]
    fn only_delay_open_boundary_phrases_until_their_neighbour_arrives() {
        let mut doc = pair("haas_ja", "これは私が", "買った本です。", 140);
        doc.completed_chunks.insert(0);
        assert!(waiting_for_neighbour(&doc, &doc.original[0]));
        doc.completed_chunks.insert(1);
        assert!(!waiting_for_neighbour(&doc, &doc.original[0]));
        doc.completed_chunks.remove(&0);
        assert!(waiting_for_neighbour(&doc, &doc.original[1]));
        let complete = pair("haas_ja", "おはよう。", "こんにちは", 100);
        assert!(!waiting_for_neighbour(&complete, &complete.original[0]));
    }

    #[test]
    fn join_new_windows_in_either_order_and_keep_both_decodes() {
        for (engine, current) in [("haas_ja", 1), ("haas_ja", 0), ("kotoba_whisper", 0)] {
            let mut doc = pair(engine, "これは私が", "買った本です。", 400);
            let start = doc.original[0].start_ms;
            let end = doc.original[1].end_ms;
            let last = doc.original[1].index;
            doc.asr_records.get_mut(&last).unwrap().pending_audio_review = true;
            join_windows(&mut doc, &[0, 1].into(), current, 2000);
            let doc: SubtitleDocument =
                serde_json::from_slice(&serde_json::to_vec(&doc).unwrap()).unwrap();
            doc.validate().unwrap();
            assert_eq!(doc.original.len(), 1);
            assert_eq!(doc.original[0].text, "これは私が買った本です。");
            assert_eq!(
                (doc.original[0].start_ms, doc.original[0].end_ms),
                (start, end)
            );
            let r = &doc.asr_records[&0];
            assert_eq!(r.attempts.len(), 2);
            assert_eq!(r.attempts[1].result.text, "買った本です。");
            assert!(r.pending_audio_review);
            assert_eq!(dialogue_review::owned_cue(&doc.original[0], r).end_ms, end);
        }
    }

    #[test]
    fn preserve_replies_long_pauses_repeats_and_old_or_edited_cues() {
        for (a, b, gap) in [
            ("今日は。", "またね。", 80),
            ("これは", "はい。", 80),
            ("これは", "これは", 0),
            ("これは", "本です。", 800),
            ("こんにちは", "本です。", 0),
        ] {
            let mut doc = pair("haas_ja", a, b, gap);
            join_windows(&mut doc, &[0, 1].into(), 1, 2000);
            assert_eq!(doc.original.len(), 2);
        }
        let mut doc = pair("haas_ja", "これは", "本です。", 160);
        join_windows(&mut doc, &[1].into(), 1, 2000);
        assert_eq!(doc.original.len(), 2);
        doc.translations.insert(0, "翻译".into());
        join_windows(&mut doc, &[0, 1].into(), 1, 2000);
        assert_eq!(doc.original.len(), 2);
        doc.translations.clear();
        doc.asr_records.get_mut(&0).unwrap().attempts[0]
            .result
            .segments
            .clear();
        join_windows(&mut doc, &[0, 1].into(), 1, 2000);
        assert_eq!(doc.original.len(), 2);
    }

    #[test]
    fn a_correction_saved_while_the_second_window_runs_prevents_joining() {
        let (_tmp, service) = super::super::tests::batch_service();
        let db = &service.db;
        let mut current = pair("haas_ja", "これは", "本です。", 160);
        let mut saved = current.clone();
        saved.original.pop();
        saved.asr_records.remove(&1000);
        saved.original_corrections.insert(0, "原文修正".into());
        db.save_subtitle_document(&saved).unwrap();
        db.save_subtitle_progress(&mut current, |doc| {
            join_windows(doc, &[0, 1].into(), 1, 2000)
        })
        .unwrap();
        assert_eq!(current.original.len(), 2);
        assert_eq!(current.original_text(&current.original[0]), "原文修正");
        current.validate().unwrap();
    }
}
