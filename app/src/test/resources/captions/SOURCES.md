# Auto Captions Real Speech Test Fixtures

16 kHz mono 16-bit signed PCM WAV fixtures used by `AutoCaptionsTenPointVerificationTest`:

- `english_sample.wav` (`11.0s`, Public Domain): John F. Kennedy presidential speech excerpt from `ggerganov/whisper.cpp` (`samples/jfk.wav`).
- `urdu_sample.wav` (`9.76s`, MIT License): Spoken Pakistani Urdu studio sample from `msrbuilds/voice-studio` (`preset-voices/ur-PK-Hamza/sample.mp3`, converted to 16 kHz mono PCM WAV).
- `hindi_sample.wav` (`7.00s`, MIT License): Spoken Hindi with embedded English proper noun (`"VoiceTrace"`, `"transfer"`) from `sawanmani/VoiceTrace` (`eval/results/indian_samples/_tmp_hindi_2f3fcbdd.mp3`, converted to 16 kHz mono PCM WAV).
- `hindi_english_mixed.wav` (`7.80s`, MIT License): Real single-speaker Hindi-English code-switched recording (`"Namaste, main Rahul Sharma bol raha hoon. Kal subah ki meeting ke liye presentation aur project slides taiyar hain."`) from `PuneetKumar1790/SwarSatya` (`backend/data/raw_audio/recording_786dc13f.wav`, blob `8c0619d346488594840281691cd66a45306630cb`, resampled to 16 kHz mono PCM WAV).
- `urdu_english_mixed.wav` (`9.60s`, MIT License): Real spoken Pakistani Urdu clause (`ur_Hamza`, `msrbuilds/voice-studio`) followed by a real spoken English clause (`en_Mike`, `msrbuilds/voice-studio`, blob `3add576f3080053ecb64abbf708a8065ddff69f4`), 16 kHz mono PCM WAV.
- `multi_speaker_dialogue.wav` (`15.45s`, MIT License): 4-turn alternating real human conversation (`Speaker A -> Speaker B -> Speaker A -> Speaker B`) assembled from `en_Amelia.mp3` (blob `e1702e7c5312fb7b80b05f940b810cf52185f78d`) and `en_Mike.mp3` (blob `3add576f3080053ecb64abbf708a8065ddff69f4`) in `msrbuilds/voice-studio`, 16 kHz mono PCM WAV.
- `multi_speaker_interview.wav` (`14.40s`, MIT License): Real spontaneous 2-speaker human conversation (`speaker90` and `speaker91`, ground-truth `tutorials/assets/sample.rttm`) excerpted `[7.20s .. 21.60s]` from `pyannote/pyannote-audio` (`tutorials/assets/sample.wav`, blob `150d49a69dc2da2310fbb526759ff26638595bdc`), 16 kHz mono PCM WAV.
