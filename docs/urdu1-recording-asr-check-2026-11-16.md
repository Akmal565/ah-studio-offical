# User-supplied Urdu recording: actual ASR diagnostic — 2026-11-16

## Source and scope

Source on repository `main`: `audio urdu1/WhatsApp Video 2026-11-16 at 20.41.13.mp4`.
Retrieved Git blob `fdeb38d6d87fa725a776660fc343f201d7fcd08b` through GitHub API without switching branches or merging main. Original media and diagnostic artifacts kept in ignored `evidence/urdu1/`; not added to the app APK/test assets or Git.

- File size: 1,688,303 bytes.
- File SHA-256: `8643c044484ab22ad09a3a43eb172117095671a53030b240306335c9ef22bc6c`.
- User describes the recording as Urdu. Speaker identity, human-versus-synthetic origin, and verbatim reference have not been independently verified.
- These are **actual audio inference results**, not text generated from an expected script. No spelling correction, translation, transliteration or lexical post-processing applied to the outputs below. They are hypotheses, NOT verified captions.

## Audio measurements

| Measurement | Result |
|---|---|
| Container / decoded duration | 30.4 seconds / 30.4 seconds |
| Source audio | AAC, 48,000 Hz, 2 channels (stereo) |
| Audio start | 0 seconds |
| ASR input | 486,400 float32 samples at 16,000 Hz, arithmetic channel mean |
| Decoded source peak | 0.91671 |
| Source samples at absolute amplitude >= 0.999 | 0% |
| Resampled mono peak | 0.95632 |
| Resampled mono RMS | 0.34591 (~ -9.22 dBFS) |
| Stereo correlation | 0.99512 |

The source is not empty or low-level; no sample-peak clipping detected by this threshold and no evidence of stereo phase cancellation. This does not prove absence of pre-existing limiting/distortion, background noise or compression damage. No subjective listening/word verification or SNR measurement is claimed.

## Real inference setup

Existing bundled multilingual `ggml-tiny-q5_1.bin`; runtime is the project's vendored whisper.cpp (build identifies v1.6.2), CPU-only. Model SHA-256 verified: `798b1aa609b93763b7bcffec46b1ecad4fb87a0bcc2a4f0934554476b9207d9e`.

Host x86_64 Intel Xeon, gcc/g++ -O3, AVX2/FMA/F16C, C++17. Native sources compiled directly from `app/src/main/cpp/whisper/`. A diagnostic C++ harness calls `whisper_full` on the entire recording using the existing vendored model/runtime. This is **not** an Android/JNI/UI/end-to-end test and does not exercise Android MediaCodec, EnergyVad slicing, outer epochs, rendering or export.

Decode: beam size 5, one CPU thread, translate=false, no_context=true, temperature=0, temperature_inc=0.2, no_speech_thold=0.6, entropy_thold=2.4, max_tokens=0, token_timestamps=true, audio_ctx=0, no script-logit modifications. PyAV 18.1.0/libswresample and NumPy 2.4.6 used to decode/resample, not the Android resampler. Preprocessed run uses a Python mirror of the corrected existing preprocessor (80Hz high-pass, per-second DC removal, peak normalization capped at gain 2). It is not bit-identical Kotlin execution.

Initial four-thread experiment was manually stopped after more than seven minutes without completed output. Single-thread runs completed. This is evidence of host oversubscription sensitivity, not Android-device timing. No production thread-count changes were made based on this host diagnostic.

| Run | Requested language | Native result language | Model load | Inference | RTF | Peak host process RSS |
|---|---|---|---|---|---|---|
| Original mono/resampled signal | ur | ur | 72 ms | 12.385 s | 0.407 | 286.5 MiB |
| Preprocessed signal | ur | ur | 70 ms | 13.146 s | 0.432 | 288.8 MiB |
| Original mono/resampled signal | auto | **hi** | 64 ms | 9.295 s | 0.306 | 209.0 MiB |

**Auto detected Hindi (`hi`) with model probability 0.897585.** This reproduces an Urdu/Hindi language-identification mismatch on this user-labeled Urdu clip. Probability is the model's language confidence, not word accuracy. Auto output is predominantly Latin-script mixed text. Explicit `ur` returns Urdu-script output, but still has questionable words/spellings and does not establish accurate recognition.

## Unedited outputs

Segment times are native model estimates, not manually verified alignment. They must not be treated as accurate word timestamps. The explicit-Urdu runs ended their last segment at 30.0s; the input was the full 30.4s. Whether there is speech in the remaining 0.4s has not been manually verified.

### Explicit Urdu, original mono/resampled signal

```text
start_ms	end_ms	text
0	10000	 کیا آپ اپنے بزنس کے لئے ایک ایسی بیسائٹ بنوانا چاہتے ہیں جو پر فیشنل اور جدید فیشرس کے ساتھ تیز رفتار پریمیم لکھن اور ایسی اور رنکھن کے لئے بہترین ہو۔
10000	20000	 ہم آپ کے بزنس کے لئے بناتے ہیں جدید اور ادوانس بیسائٹس جو مبائل اور دستوپ دونوں پر بہترین کام کریں، تیز رفتار ہو رکھتی ہو اور ایسیوں کے لئے بہتر تریکے سے تیار۔
20000	26500	 تو پھر دیر کیس بات کی، ویپسٹودی اور لاب سے آج ہی راپتا کریں اور کام کیمت میں اپنہ ہسل کریں۔
26500	30000	 ہم آپ کے بزنس کو اور مزبود شناق دینے میں آپ کی مدد کرتے ہیں۔
```

### Explicit Urdu, preprocessed signal

```text
start_ms	end_ms	text
0	10000	 کیا آپ اپنے بسنے اس کے لئے ایک ایسی ویپسائٹ بنوانا چاہتے ہیں، جو پر فشنل اور جدیت فیچرس کے ساتھ تیز رفتار پریمیم لکھیں اور ایسی ورنکیں کے لئے بہترین ہو۔
10000	20000	 ہم آپ کے بسنے اس کے لئے بناتے ہیں جدید اور ادوانس ویپسائٹس، جو مبائل اور دستوپ دونوں پر بہترین کام کریں، تیز رفتار ہو رکھتی ہو اور ایسی ہو کے لئے بہتر تریکے سے تیار۔
20000	26500	 تو پھر دیر کس بات کی، ویپسٹودی اور لیپ سے آج ہی راپتا کریں اور کام کیمت میں اپنہ حصل کریں۔
26500	30000	 ہم آپ کے بسنے اس کو اور مزبوٹ شناق دینے میں آپ کی مدد کرتے ہیں۔
```

### Automatic language detection, original mono/resampled signal

```text
start_ms	end_ms	text
560	3760	 kya you appna business kalee ek ashi website bhanwana chhahtheh hai
3760	6000	 whicho professional and jadeet features kaisaat
6000	9800	 teiz raftar, premium looking and SEO ranking kalee bahtereen ho
9800	13640	 khama appna business kalee bhanatheh hai jadeed and advanced websites
13640	16440	 whicho mobile and desktop dono par bahtereen karmh kareh
16440	20200	 teiz raftar ho rakthi ho and SEO kalee bahtar tari kaisi thayar
20200	21840	 So, then there kis baad ki
21840	24440	 website studio lab se aaj hi rapta kareh
24440	26560	 and kham khi mat me apna hasil kareh
26560	29940	 khama appna business ko and mus booch shnachdeh ne me apkhi madad kareh hai
```

## What this establishes—and what it does not

1. **Confirmed on this audio:** tiny-q5_1 auto-detection chooses Hindi. Keep explicit Urdu authoritative throughout inference. Do not turn the auto result into Urdu through translation or character replacement.
2. **Confirmed:** real multilingual inference runs and produces Urdu script when `ur` is explicit. That is NOT proof the words match the voice.
3. **Observed output instability:** original-signal run produces `بزنس`; the preprocessed run produces `بسنے اس`. Other outputs differ in technical terms and ordinary spellings. Without a verified reference, no numeric accuracy preference or correct-word replacement is justified. Do not automatically correct either output by guesswork.
4. The hypotheses concern business/websites; this is not an inference result obtained by feeding the earlier AH Studio expected script as text. Do not use that earlier script as this recording's reference.
5. **WER/CER: not measured.** No human-verified transcript supplied. No false 100% claim, fabricated error count, or manually invented “correct transcript”. Existing scorer is ready once a real reference is verified.
6. **Model comparison: incomplete.** All three runs use the same bundled tiny model. No base/small/large-v3 comparison has been run; existing tiny output must not be accepted as Urdu-quality validated. Model source/version/checksum verification remains as documented in the technical audit, including unresolved external conversion provenance.
7. **Android acceptance remains blocked:** these host tests do not verify app build, physical-device speed/RAM/battery, long-video stability, actual selected UI language, timeline synchronization or exported captions.

## Next controlled step

Obtain/verify the exact spoken transcript from this recording (especially brand names and English technical terms). Then score the saved hypotheses against that reference and compare verified multilingual base/small models on the same clip, subject to device constraints and compatible model provenance. Do not ship lexical substitutions to disguise model errors. Review the existing preprocessing separately; this one unscored clip is insufficient to change production filtering policy.

Local diagnostic artifacts: `evidence/urdu1/{audio-quality.json,mono16k.f32,preprocessed16k.f32,transcript-raw-ur.tsv,transcript-preprocessed-ur.tsv,transcript-raw-auto.tsv,inference-*.log}`; helper sources `decode.py` and `native/probe.cpp`. These are ignored diagnostic data, not new production pipelines.
