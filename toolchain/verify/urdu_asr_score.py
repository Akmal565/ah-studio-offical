#!/usr/bin/env python3
"""Score ASR output, never generate it. Input JSON: model, conditions, recordings[].
Each recording requires id, reference, hypothesis, audio_sha256, human_verified.
Optional language/predicted_language and paired reference_segments/hypothesis_segments
([{text,start_ms,end_ms}]) enable LID and exact-text segment-boundary MAE.
NFC + whitespace ONLY: no punctuation/diacritic/letter/case/digit folding.
"""
import argparse
import hashlib
import json
import math
import unicodedata
from pathlib import Path


def normalize(text):
    return " ".join(unicodedata.normalize("NFC", text).split())


def align(ref, hyp):
    """Deterministic minimum edit path; list every substituted/deleted/inserted token."""
    dp = [[0] * (len(hyp) + 1) for _ in range(len(ref) + 1)]
    for i in range(len(ref) + 1):
        dp[i][0] = i
    for j in range(len(hyp) + 1):
        dp[0][j] = j
    for i in range(1, len(ref) + 1):
        for j in range(1, len(hyp) + 1):
            dp[i][j] = min(dp[i-1][j] + 1, dp[i][j-1] + 1,
                           dp[i-1][j-1] + (ref[i-1] != hyp[j-1]))
    i, j = len(ref), len(hyp)
    errors = []
    while i or j:
        if i and j and ref[i-1] == hyp[j-1] and dp[i][j] == dp[i-1][j-1]:
            i, j = i-1, j-1
        elif i and j and dp[i][j] == dp[i-1][j-1] + 1:
            errors.append(dict(op="substitution", reference=ref[i-1], hypothesis=hyp[j-1], ref_index=i-1, hyp_index=j-1))
            i, j = i-1, j-1
        elif i and dp[i][j] == dp[i-1][j] + 1:
            errors.append(dict(op="deletion", reference=ref[i-1], ref_index=i-1))
            i -= 1
        else:
            errors.append(dict(op="insertion", hypothesis=hyp[j-1], hyp_index=j-1))
            j -= 1
    return list(reversed(errors))


def metrics(ref, hyp):
    words = align(ref.split(), hyp.split())
    chars = align(list(ref), list(hyp))  # Unicode codepoints; spaces included
    counts = {op: sum(e['op'] == op for e in words) for op in ('substitution', 'deletion', 'insertion')}
    return dict(wer=len(words) / len(ref.split()) if ref.split() else None,
                cer=len(chars) / len(ref) if ref else None,
                reference_words=len(ref.split()), reference_characters=len(ref),
                character_errors=len(chars), errors=words, **counts)


def score(data, root):
    if not data.get('model') or not data.get('conditions'):
        raise ValueError('model revision/checksum and test conditions are required')
    rows = []
    for recording in data['recordings']:
        if recording.get('human_verified') is not True:
            raise ValueError(f"{recording['id']}: human recording/reference verification required")
        audio = root / recording['audio']
        actual = hashlib.sha256(audio.read_bytes()).hexdigest()
        if actual != recording['audio_sha256']:
            raise ValueError(f"{recording['id']}: audio checksum mismatch")
        ref, hyp = recording['reference'], recording['hypothesis']
        nr, nh = normalize(ref), normalize(hyp)
        row = dict(id=recording['id'], audio_sha256=actual, raw_reference=ref, raw_hypothesis=hyp,
                   normalized_reference=nr, normalized_hypothesis=nh,
                   raw=metrics(ref, hyp), normalized=metrics(nr, nh))
        row['language_correct'] = (recording['language'] == recording['predicted_language']
                                   if 'language' in recording and 'predicted_language' in recording else None)
        # Positional comparison is valid only for manually paired, exact-text segments.
        rs, hs = recording.get('reference_segments'), recording.get('hypothesis_segments')
        row['segment_boundary_mae_ms'] = None
        if rs and hs and len(rs) == len(hs) and all(normalize(r['text']) == normalize(h['text']) for r, h in zip(rs, hs)):
            differences = []
            for r, h in zip(rs, hs):
                for seg in (r, h):
                    if not all(math.isfinite(seg[k]) for k in ('start_ms', 'end_ms')) or not 0 <= seg['start_ms'] < seg['end_ms']:
                        raise ValueError('Invalid segment timing')
                differences.extend(abs(r[k] - h[k]) for k in ('start_ms', 'end_ms'))
            row['segment_boundary_mae_ms'] = sum(differences) / len(differences)
        rows.append(row)
    if not rows:
        raise ValueError('No verified human recordings')
    summary = {}
    for policy in ('raw', 'normalized'):
        total_words = sum(r[policy]['reference_words'] for r in rows)
        total_chars = sum(r[policy]['reference_characters'] for r in rows)
        summary[policy] = dict(
            wer=sum(len(r[policy]['errors']) for r in rows) / total_words if total_words else None,
            cer=sum(r[policy]['character_errors'] for r in rows) / total_chars if total_chars else None)
    lid = [r['language_correct'] for r in rows if r['language_correct'] is not None]
    summary['language_accuracy'] = sum(lid) / len(lid) if lid else None
    return dict(model=data['model'], conditions=data['conditions'], normalization='NFC + whitespace only; codepoint CER includes spaces',
                summary=summary, recordings=rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('input', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    result = score(json.loads(args.input.read_text()), args.input.parent)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')


if __name__ == '__main__':
    main()
