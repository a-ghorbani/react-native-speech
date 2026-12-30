# @pocketpalai/react-native-speech

On-device, multi-engine text-to-speech for React Native. Wraps the OS-native TTS (iOS `AVSpeechSynthesizer` / Android `TextToSpeech`) and three ONNX neural engines — Kokoro, Supertonic, Kitten — behind a single API, with native audio playback, progress events, and audio-focus handling. Gradium's Phonon engine is available as a separate add-on package.

<div align="center">
  <a href="./docs/USAGE.md">Usage</a> · <a href="./docs/ARCHITECTURE.md">Architecture</a> · <a href="./docs/LICENSES.md">Licenses</a> · <a href="./docs/PHONEMIZATION.md">Phonemization</a> · <a href="./packages/react-native-speech-phonon/README.md">Phonon</a> · <a href="./MIGRATION.md">Migration</a> · <a href="./example/">Example</a>
</div>
<br/>

> **New Architecture only.** Requires React Native's New Architecture. RN 0.76+ enables it by default. For 0.68–0.75 see the [enable-apps guide](https://github.com/reactwg/react-native-new-architecture/blob/main/docs/enable-apps.md).

## Preview

### Streaming (LLM token stream → TTS)

|                                                           <center>iOS</center>                                                           |                                                         <center>Android</center>                                                         |
| :--------------------------------------------------------------------------------------------------------------------------------------: | :--------------------------------------------------------------------------------------------------------------------------------------: |
| <video src="https://github.com/user-attachments/assets/c3f6b6e5-a778-4d19-bed5-d2c79843eba1" controls width="100%" height="500"></video> | <video src="https://github.com/user-attachments/assets/218196c8-6a2c-49c4-a918-a37f71b5fcb3" controls width="100%" height="500"></video> |

### One-shot speak

|                                                           <center>iOS</center>                                                           |                                                         <center>Android</center>                                                         |
| :--------------------------------------------------------------------------------------------------------------------------------------: | :--------------------------------------------------------------------------------------------------------------------------------------: |
| <video src="https://github.com/user-attachments/assets/648120eb-0e96-4b59-94f8-64012824942d" controls width="100%" height="500"></video> | <video src="https://github.com/user-attachments/assets/da0ccc52-042d-4444-b355-e478f3c8af33" controls width="100%" height="500"></video> |

## Features

- **Four engines behind one API**: `OS_NATIVE` (platform TTS), `KOKORO` (high quality; English text, other languages via phoneme input), `SUPERTONIC` (fast, lightweight), `KITTEN` (compact IPA-driven).
- **Engine add-ons**: engines from other packages plug into the same API with `Speech.registerEngine`. [`@pocketpalai/react-native-speech-phonon`](./packages/react-native-speech-phonon/README.md) adds Gradium's native Phonon engine (CPU on Android, Core ML on iOS 18+); apps that do not install it carry no Phonon code.
- **License-neutral runner**: the library is MIT and ships no model or dictionary data. Consumer apps supply both at runtime. See [LICENSES.md](./docs/LICENSES.md).
- **On-device synthesis**: neural TTS runs entirely on-device. The library performs no network I/O during synthesis. Any initial model or dictionary download is performed by the consumer app using its own network stack.
- **Interruption-aware audio**: iOS `AVAudioSession` and Android `AudioFocus` are wired through a JS `onAudioInterruption` event so apps can react to phone calls and other interruptions.
- **Turbo-module native layer**: native audio playback, progress events, and chunk progress for every engine.
- **Permissive phonemization**: default is [`phonemize`](https://github.com/hans00/phonemize) (MIT). Optionally supply a mmap'd EPD1 dict via the `NativeDict` API for higher accuracy — see [PHONEMIZATION.md](./docs/PHONEMIZATION.md).
- **[`HighlightedText`](./docs/USAGE.md#highlightedtext) component**: highlight spoken text as it synthesizes.
- **TypeScript**: full type definitions; per-engine config is a discriminated union on the `engine` field.

## Installation

```sh
npm install @pocketpalai/react-native-speech
# or
yarn add @pocketpalai/react-native-speech
```

iOS:

```sh
cd ios && pod install
```

Expo (bare only — not supported in Expo Go):

```sh
npx expo install @pocketpalai/react-native-speech
npx expo prebuild
```

### Neural engines (optional)

Kokoro, Supertonic and Kitten need `onnxruntime-react-native` (optional peer):

```sh
npm install onnxruntime-react-native
```

OS-native TTS and the Phonon add-on work without it.

## Quickstart

```ts
import Speech, {TTSEngine} from '@pocketpalai/react-native-speech';

await Speech.initialize({engine: TTSEngine.OS_NATIVE});
// voiceId is optional for OS_NATIVE — omitted uses the platform default voice.
await Speech.speak('Hello world');
```

## Neural engine quickstarts

The consumer app is responsible for downloading models and passing file paths. See [`example/src/utils/`](./example/src/utils/) for reference model managers.

```ts
// Kokoro
await Speech.initialize({
  engine: TTSEngine.KOKORO,
  modelPath: 'file:///.../kokoro.onnx',
  voicesPath: 'file:///.../voices.bin',
  tokenizerPath: 'file:///.../tokenizer.json',
});
await Speech.speak('Hello from Kokoro.', 'af_bella');

// Supertonic (4 ONNX files)
await Speech.initialize({
  engine: TTSEngine.SUPERTONIC,
  durationPredictorPath: 'file:///.../duration_predictor.onnx',
  textEncoderPath: 'file:///.../text_encoder.onnx',
  vectorEstimatorPath: 'file:///.../vector_estimator.onnx',
  vocoderPath: 'file:///.../vocoder.onnx',
  unicodeIndexerPath: 'file:///.../unicode_indexer.json',
  voicesPath: 'file:///.../voices/',
});
await Speech.speak('Hello from Supertonic.', 'F1');

// Supertonic is multilingual on the v3 model (Supertone/supertonic-3):
// 31 languages plus 'na' for language-agnostic synthesis. Pass a code via
// `language` (v1 = en only; v2 = en/ko/es/pt/fr; v3 = all 31 + na). Voices
// are language-agnostic — any voice works with any language.
await Speech.speak('Bonjour le monde.', 'F1', {language: 'fr'});
await Speech.speak('Mixed-language text, just works.', 'M2', {language: 'na'});

// Kitten
await Speech.initialize({
  engine: TTSEngine.KITTEN,
  modelPath: 'file:///.../kitten.onnx',
  voicesPath: 'file:///.../voices.json',
  dictPath: 'file:///.../en-us.bin', // optional EPD1 dict
});
await Speech.speak('Hello from Kitten.', 'expr-voice-2-f');
```

Supertonic v3 is 3.5–6× slower than v2 on Android. On Snapdragon 845-class phones (2018) it is slower than real time, so use v2 there for en/ko/es/pt/fr. See [Choosing a model version](docs/USAGE.md#choosing-a-model-version).

Full options (execution providers, chunking, phonemizer selection) are documented in [USAGE.md](./docs/USAGE.md).

## Supported languages

| Engine                                              | Languages                                                                                                                                                                                           | How to select                                                                                          |
| --------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------ |
| OS (`AVSpeechSynthesizer` / Android `TextToSpeech`) | Whatever voices the device has installed                                                                                                                                                            | `language: 'zh-CN'` (BCP 47) in the speak options, or a `voice` from `Speech.getAvailableVoices('zh')` |
| Kokoro                                              | English (`a*` American, `b*` British voices). Mandarin Chinese (`zf_*`, `zm_*` voices), opt-in, see below                                                                                           | Pick a voice of that language                                                                          |
| Kitten                                              | English                                                                                                                                                                                             | —                                                                                                      |
| Supertonic                                          | v3: ar, bg, cs, da, de, el, en, es, et, fi, fr, hi, hr, hu, id, it, ja, ko, lt, lv, nl, pl, pt, ro, ru, sk, sl, sv, tr, uk, vi, plus `na` for unknown or mixed text. v2: en, es, fr, ko, pt. v1: en | `language: 'hi'` in the speak options; any voice works with any language                               |
| Phonon (add-on)                                     | English (31m). The 40m models add fr, de, es and pt, but they are non-commercial (CC BY-NC)                                                                                                         | `language` in the Phonon config                                                                        |

**Mandarin on Kokoro.** It works with the Kokoro v1.0 model you already have (no extra model download), but it is opt-in so apps that don't need it don't bundle it. Install `pinyin-pro` and import the entry once:

```ts
import '@pocketpalai/react-native-speech/zh';

await Speech.speak('今天天气很好。', 'zf_xiaoxiao');
```

Without the import, Chinese text on a `zf_*` or `zm_*` voice fails with an error that names it (IPA input via `{phonemes}` works either way). Numbers are read in Chinese, and Latin words inside Chinese text are read in English. The separate Kokoro v1.1-zh model (voices `zf_001` …) uses a different phoneme set and is not supported.

**Not supported on Kokoro**, though the model has voices for them:

- Japanese (`j*`): the library has no Japanese reading of kanji. Use Supertonic v3 (`language: 'ja'`).
- Spanish (`e*`), French (`f*`), Hindi (`h*`), Italian (`i*`), Brazilian Portuguese (`p*`): the library has no grapheme-to-phoneme rules for them. Use Supertonic v3, or pass IPA yourself (`Speech.speak({phonemes})`).

Text splitting follows each script's punctuation (`。！？` for Chinese and Japanese, `।` for Hindi, `؟ ،` for Arabic). Text without spaces (Chinese, Japanese) is cut between characters when a long run has no punctuation.

How well each Supertonic v3 language comes out is measured in [#107](https://github.com/a-ghorbani/react-native-speech/pull/107): 29 of 31 languages are read back by Whisper at under 10 % character error rate. Vietnamese is weaker (17.5 %, the model's own accuracy), and Hindi with numbers written as digits is less reliable (13.4 %, 6.2 % without digits).

## Phonon add-on

[`@pocketpalai/react-native-speech-phonon`](./packages/react-native-speech-phonon/README.md) runs Gradium's Phonon natively: a Rust library on the CPU on Android, Core ML on iOS. Each add-on release pins the core minors it was tested against (currently `>=2.9.0 <2.12.0`). Register the engine once, before the first `initialize` that uses it:

```sh
yarn add @pocketpalai/react-native-speech-phonon
```

```ts
import Speech from '@pocketpalai/react-native-speech';
import {PhononEngine, PHONON} from '@pocketpalai/react-native-speech-phonon';

Speech.registerEngine(new PhononEngine());

if ((await Speech.getEngineSupport(PHONON)).supported) {
  await Speech.initialize({
    engine: PHONON,
    modelPath: '/.../phonon/31m-en', // Android: checkpoint folder; iOS: Core ML bundle folder
  });
  await Speech.speak('Hello from Phonon.'); // no voice id: the model's default voice
}
```

Phonon needs 3 GiB+ of RAM and, on Android, a 64-bit CPU with dotprod and fp16 (roughly Snapdragon 855, Tensor, Dimensity 1000 and newer); on iOS it needs iOS 18. Elsewhere `getEngineSupport` reports the reason and `initialize` rejects. Phonon 31m speaks English only, and Phonon has no speed or pitch control and no phoneme input. Measured on a Pixel 9, Galaxy S23, Snapdragon 8 Elite Gen 5 and Dimensity MT6899: RTF 0.08–0.17 and first audio in ~240–540 ms; on an iPhone 13 Pro, RTF 0.08 and first audio in ~285 ms.

Model download, voices, supported devices and the native binaries are covered in the [add-on README](./packages/react-native-speech-phonon/README.md).

## Streaming input (LLM token streams)

If your app plays a token-by-token LLM response through TTS, use `createSpeechStream()` instead of calling `speak()` per sentence. It buffers incoming text and adaptively flushes batches through the underlying engine so playback sounds continuous — the first sentence flushes as soon as it completes (low latency) and subsequent batches are packed up to `targetChars` characters.

```ts
const stream = Speech.createSpeechStream('af_bella', {
  targetChars: 300, // default
  onError: err => console.warn(err),
});

for await (const token of llmTokenStream) {
  stream.append(token); // non-blocking
}

await stream.finalize(); // flushes the tail and resolves when playback ends
// or: await stream.cancel(); // stops and discards
```

Per-sentence `speak()` chains produce audible gaps: each call resets the engine's internal synth pipeline, starting a fresh F0 contour and a cold first-chunk inference. The stream avoids this by keeping one continuous synth+play loop alive for the stream's entire lifetime — the next chunk is synthesized while the current one plays, so the only gap is genuine token-rate underrun (LLM slower than playback).

You can also track playback position with stream-absolute offsets:

```ts
stream.onProgress(event => {
  // event.streamRange is relative to the total text appended so far
  highlightText(event.streamRange.start, event.streamRange.end);
});
```

On the OS engine each batch is one OS utterance: `onProgress` fires when a batch's audio starts (one event per batch), and `finalize()` resolves when the last batch's audio has ended. `Speech.stop()` and `stream.cancel()` silence it at once, and nothing is emitted afterwards. On Android, a system engine that does not start ends the stream: see [Engine Management](./docs/USAGE.md#engine-management-android).

For even lower time-to-first-audio on neural engines, pass `firstChunk: 'clause'`: the first chunk may then end at a clause boundary (`, ; : — –` after at least 3 words, or `，；：、` after at least 4 CJK characters), or after `firstChunkMaxWords` words (default 12), instead of waiting for the end of the sentence. So that the next chunk is synthesized while a short first chunk plays, the chunks after it grow step by step: each is limited to about 4 times the previous one, and on Kokoro, Kitten and Supertonic also to what the measured synthesis speed can finish while the audio already synthesized plays (at least twice the previous chunk; only the same size after a cut between two words, and, while synthesis keeps up with playback, for the chunk right after the first one and after a clause cut that follows it). A limited chunk is cut at a sentence end or, failing that, at a clause mark; a longer sentence with no clause mark stays whole. The exceptions are on Kokoro, Kitten and Supertonic. After a chunk that already ended between two words (a first chunk cut at `firstChunkMaxWords`, or a chunk cut this way), the next chunk is cut at a word so that its synthesis fits in the audio before it, instead of leaving seconds of silence. After a first chunk that ends at a comma or a sentence end, the next chunk is cut the same way when at least 60 characters fit and the first chunk took no more than 1.1 times as long to synthesize as it plays; otherwise it ends at the next clause mark, even past the limit. Without a limit below `maxChunkSize`, chunks break at sentence boundaries. The default is `'sentence'`. The OS engine ignores this option.

A first sentence longer than the word limit, with no early comma, is split mid-sentence, which can be heard as a pause; on a slower device the rest of that sentence may be split again at a word. Raise `firstChunkMaxWords` to keep long first sentences whole, at the cost of later first audio. It must be an integer of at least 1; other values throw.

```ts
const stream = Speech.createSpeechStream('af_bella', {
  firstChunk: 'clause',
  firstChunkMaxWords: 25,
});
```

When synthesis shares the CPU with other work, such as an on-device LLM still writing the reply, each chunk also costs a fixed overhead on top of its per-character time. On a Galaxy S23 with Kokoro int8 under such load, one fit gave about 950 ms per chunk plus 43 ms per character, for 59 ms of audio per character. So a chunk shorter than about 60 characters (950 / (59 − 43)), or more for other fits, takes longer to synthesize than to play. After a short word-capped first chunk, the following pieces of that sentence then cannot grow, and each comes out about a word shorter than the one before. The time lost becomes a wait of up to about two seconds before the next sentence. Sizing the later chunks differently can only shorten this wait by moving it earlier, into the middle of the sentence. What helps is faster synthesis (a faster engine, model or quantization, or less other work on the CPU at the same time), or a longer first chunk: on that phone, `firstChunkMaxWords: 20` removed most of these waits, while 16 did not. A longer first chunk delays first audio.

A short first chunk, such as a first sentence like "Sure thing.", has the same problem: its audio can be shorter than the fixed cost of synthesizing anything after it. Under that S23 load (Kokoro int8, about 60 ms of synthesis per character), "Sure thing." plays for about 1 s, while the shortest sensible next chunk, the 41-character clause after it, takes about 3.3 s. So a pause after the first chunk can't be avoided by sizing the next chunk, only shortened: there it is now about 2.6 s (median of 6 runs; it was 4.8 s when the next chunk was the whole sentence). If your app would rather start a little later than pause after the first chunk, set `maxFirstChunkHoldMs`. When the first chunk took more than 1.1 times as long to synthesize as it plays, it then waits up to that many milliseconds to start, until the next chunk is about to be ready. With `maxFirstChunkHoldMs: 2000` on that phone, the pause after "Sure thing." dropped to about 0.4 s, first audio came 2 s later, and a pause of up to about 1 s remained at the next comma. A phone that synthesizes the first chunk faster than it plays never waits (on a recent mid-range phone with Kokoro int8 under moderate load, it never did). The default is 0, never wait. A short first sentence followed by a long sentence with no comma still pauses on a slow phone: the next chunk is that whole sentence, and waiting for it would take several seconds of first audio.

```ts
const stream = Speech.createSpeechStream('af_bella', {
  firstChunk: 'clause',
  maxFirstChunkHoldMs: 2000,
});
```

If you need `streamRange` to index into your own text exactly, strip markdown yourself with the exported `createMarkdownStreamBuffer()` and pass `stripMarkdown: false`:

```ts
import {createMarkdownStreamBuffer} from '@pocketpalai/react-native-speech';

// Pass the same word limit to both so they cut at the same place.
const md = createMarkdownStreamBuffer({
  firstChunk: 'clause',
  firstChunkMaxWords: 25,
});
const stream = Speech.createSpeechStream('af_bella', {
  stripMarkdown: false,
  firstChunk: 'clause',
  firstChunkMaxWords: 25,
});
let spoken = ''; // what streamRange offsets index into
for await (const token of llmTokenStream) {
  const clean = md.push(token);
  spoken += clean;
  stream.append(clean);
}
const tail = md.flush();
spoken += tail;
stream.append(tail);
await stream.finalize();
```

A new stream or `speak()` replaces the stream or `speak()` playing on the same engine, as `Speech.stop()` would; on the OS engine only, `speak()` after `speak()` queues instead. See [Starting a new utterance](./docs/USAGE.md#starting-a-new-utterance).

Streaming playback works with every neural engine (Kokoro, Supertonic, Kitten, Phonon) as well as the OS engine; progress events and `firstChunk` are neural-only. See the `Streaming` tab in [`example/`](./example/) for a live demo that simulates variable token rates.

## Architecture (short)

1. `Speech` is the public facade. `Speech.initialize(config)` dispatches on `config.engine` to a built-in engine or one registered with `Speech.registerEngine`.
2. Each engine implements `TTSEngineInterface<TConfig>`. Kokoro, Supertonic and Kitten run ONNX sessions under `onnxruntime-react-native`; add-on engines such as Phonon bring their own native module. All neural engines stream PCM to the same native audio player.
3. Native code handles playback, progress events, and OS-level audio focus / session interruptions.

See [ARCHITECTURE.md](./docs/ARCHITECTURE.md) for the full picture, including memory and device requirements.

## Model & dictionary downloads

The library ships no model or dictionary assets. Consumer apps fetch them from their own origin (typically Hugging Face) and pass local paths into `initialize()`. Model licenses differ: Phonon 31m is Apache-2.0, but the Phonon 40m models are CC BY-NC 4.0 and must not ship in a commercial app. See [LICENSES.md](./docs/LICENSES.md) for upstream sources and license notes per engine.

## Known limitations

- First run per engine has a 200–2000 ms cold-start (model load + compilation).
- **Android, screen off:** without a foreground service, Android moves the app to its background cores, and neural synthesis can slow by 2x to 18x depending on the phone; a streamed reply can then go silent between chunks. Run a `mediaPlayback` foreground service while speaking. See [Background playback on Android](./docs/USAGE.md#background-playback-on-android-screen-off).
- Neural engines recommend a 3 GB+ RAM device (Phonon refuses to initialize below 3 GiB). Low-memory devices should prefer the Kitten nano/micro variants or fall back to `OS_NATIVE`.
- OS TTS interruption handling is limited to what the platform provides — no library-level custom ducking beyond what iOS/Android expose.
- Hermes is supported, but has no `TextDecoder` or WASM — relevant only if you extend the library's text pipeline.
- **Android 16 KB page sizes (Android 15+):** the library's own `native_dict.so` is 16 KB-aligned, but `onnxruntime-react-native` (≤ 1.24.3 at time of writing) is not — apps that load an ONNX engine on a 16 KB-page device will fail with `dlopen` errors. Workaround: a one-line linker flag added to its `CMakeLists.txt` via `patch-package`. See [`example/patches/onnxruntime-react-native+1.24.3.patch`](./example/patches/onnxruntime-react-native+1.24.3.patch) and the `postinstall` wiring in [`example/package.json`](./example/package.json) for the full setup. Drop the patch once upstream ships the fix. The Phonon add-on's libraries are 16 KB-aligned, given AGP ≥ 8.5.1.

## Testing

Mock the module in tests by creating `__mocks__/@pocketpalai/react-native-speech.ts`:

```js
module.exports = require('@pocketpalai/react-native-speech/jest');
```

## Contributing

See [CONTRIBUTING.md](./docs/CONTRIBUTING.md).

## Credits

Forked from [`@mhpdev/react-native-speech`](https://github.com/mhpdev-com/react-native-speech) by [Mhpdev](https://github.com/mhpdev-com). The 1.x line provided the OS-native TTS foundation and the `HighlightedText` component; 2.0 extended the library into a multi-engine neural platform under a new package name.

Built on top of:

- [`phonemize`](https://github.com/hans00/phonemize) by [hans00](https://github.com/hans00) — the MIT G2P library that powers the default phonemizer.
- [misaki](https://github.com/hexgrad/misaki) by hexgrad (Apache-2.0) — the source of the heteronym pronunciations ("we use it" vs "the use of").
- [`onnxruntime-react-native`](https://github.com/microsoft/onnxruntime) — Microsoft's ONNX Runtime bindings for RN, which the Kokoro, Supertonic and Kitten engines use for inference.
- [`@dr.pogodin/react-native-fs`](https://github.com/birdofpreyru/react-native-fs) — file I/O for model and dict loading.

Neural model credits (weights are not bundled):

- [Kokoro-82M](https://huggingface.co/hexgrad/Kokoro-82M) by hexgrad (Apache-2.0).
- [Supertonic](https://github.com/supertone-inc/supertonic) by [Supertone](https://supertone.ai) (code MIT, weights OpenRAIL).
- [KittenML kitten-tts](https://huggingface.co/KittenML) (Apache-2.0).
- [Phonon](https://github.com/gradium-ai/xn-ptts) by [Gradium](https://huggingface.co/gradium), used by the Phonon add-on: runtime MIT OR Apache-2.0; Phonon 31m weights Apache-2.0, Phonon 40m weights CC BY-NC 4.0 (non-commercial).

Full license details in [LICENSES.md](./docs/LICENSES.md).

## License

MIT. See [LICENSE](./LICENSE). For model and third-party data licenses, see [LICENSES.md](./docs/LICENSES.md).
