# React Native Speech Usage Guide

- [React Native Speech Usage Guide](#react-native-speech-usage-guide)
  - [Installation](#installation)
    - [Bare React Native](#bare-react-native)
    - [Expo](#expo)
  - [API Overview](#api-overview)
    - [Constants](#constants)
    - [Getting Available Voices](#getting-available-voices)
    - [Engine Management (Android)](#engine-management-android)
      - [Get Available Engines](#get-available-engines)
      - [Set Speech Engine](#set-speech-engine)
      - [Open Voice Data Installer](#open-voice-data-installer)
    - [Initializing Global Speech Options](#initializing-global-speech-options)
    - [Resetting Speech Options](#resetting-speech-options)
    - [Speaking Text](#speaking-text)
    - [Speaking Text with Custom Options](#speaking-text-with-custom-options)
    - [Controlling Speech](#controlling-speech)
      - [**Stop Speech**](#stop-speech)
      - [**Pause Speech**](#pause-speech)
      - [**Resume Speech**](#resume-speech)
      - [**Check if Speaking**](#check-if-speaking)
    - [Event Callbacks](#event-callbacks)
      - [**onError**](#onerror)
      - [**onStart**](#onstart)
      - [**onFinish**](#onfinish)
      - [**onPause**](#onpause)
      - [**onResume**](#onresume)
      - [**onStopped**](#onstopped)
      - [**onProgress**](#onprogress)
  - [HighlightedText](#highlightedtext)
    - [Importing the Component](#importing-the-component)
    - [Properties](#properties)
    - [Example](#example)
  - [Example Application](#example-application)

---

## Installation

### Bare React Native

Install the package using either npm or Yarn:

```sh
npm install @pocketpalai/react-native-speech
```

Or with Yarn:

```sh
yarn add @pocketpalai/react-native-speech
```

### Expo

For Expo projects, follow these steps:

1. Install the package:

   ```sh
   npx expo install @pocketpalai/react-native-speech
   ```

2. Since it is not supported on Expo Go, run:

   ```sh
   npx expo prebuild
   ```

---

## API Overview

For text-to-speech, the library exports the `Speech` class, which provides methods for speech synthesis and event handling:

```tsx
import Speech from '@pocketpalai/react-native-speech';
```

---

### Constants

The `Speech` class static constants.

**Values**

`maxInputLength`

The **maximum number of characters** allowed in a single call to the speak methods.

Android enforces this limit, which is determined by `TextToSpeech.getMaxSpeechInputLength`. If your text exceeds this limit, you must manually split it into smaller utterances on the JavaScript side. A stream (`Speech.createSpeechStream()`) splits for you: a batch over the limit goes out as several utterances, cut at sentence ends, or between words when one sentence is too long. (_iOS has no synthesis system limit, and by default, the speech class returns `Number.MAX_VALUE`_)

### Getting Available Voices

Retrieve a list of all available voices on the device. Optionally, you can filter voices by providing a language code or tag ([IETF BCP 47 language tag](https://www.techonthenet.com/js/language_tags.php)).

**API Definition:**

```ts
Speech.getAvailableVoices(language?: string): Promise<VoiceProps[]>
```

**VoiceProps:**

- `name`: The name of the voice.
- `identifier`: The unique identifier for the voice.
- `language`: The language tag (e.g., `'en-US'`, `'fr-FR'`).
- `quality`: The quality level of the voice (`'Default'` or `'Enhanced'`).
- `networkConnectionRequired` (Android only): `true` when the voice needs a network connection to synthesize.
- `notInstalled` (Android only): `true` when the engine reports that the voice needs data that is not downloaded yet (`KEY_FEATURE_NOT_INSTALLED`). `false` means the engine did not report it as missing. Network voices can carry it too.

On iOS both Android-only fields are `undefined`: `AVSpeechSynthesisVoice` lists only voices installed on the device and has no network flag.

**Example Usage:**

```ts
// Retrieve all voices
Speech.getAvailableVoices().then(voices => {
  console.log('Available voices:', voices);
});

// Retrieve only English voices
Speech.getAvailableVoices('en').then(voices => {
  console.log('English voices:', voices);
});

// Retrieve only English (US) voices
Speech.getAvailableVoices('en-US').then(voices => {
  console.log('English (US) voices:', voices);
});
```

---

### Engine Management (Android)

These methods are available only on the Android platform and allow you to manage the underlying text-to-speech engine.

The engine starts on first use: the first OS `speak()`, `speakWithOptions()` or stream, `getAvailableVoices()`, `getEngines()` or `setEngine()`. If it hangs, all waiting calls reject 27 s after the oldest one was made (`setEngine()` restarts the 27 s), every utterance already queued ends with `onStopped`, and the next call starts it again. A stream does not try again: the first batch that fails because the engine did not start ends it, so `onError` fires once, the remaining text is dropped, later `append()` calls are ignored, and `finalize()` rejects with that error (code `speech_error`, message `Failed to initialize TTS engine`). After any other error a stream skips that batch and goes on.

To make the first `speak()` start sooner, call `getEngines()` early: it loads the engine and its voice. It rejects if the engine hangs, so catch that:

```ts
Speech.getEngines().catch(() => {});
```

#### Get Available Engines

Gets a list of all available text-to-speech engines installed on the device.

**API Definition**

```ts
Speech.getEngines(): Promise<EngineProps[]>
```

**Engine Properties:**

- `name`: The unique system identifier for the engine (e.g., "com.google.android.tts").
- `label`: The human-readable display name (e.g., "Google Text-to-Speech Engine").
- `isDefault`: A boolean flag indicating if this is the default engine.

**Example Usage:**

```ts
Speech.getEngines().then(engines => {
  engines.forEach(engine => {
    console.log(`Engine: ${engine.label} (${engine.name})`);
    if (engine.isDefault) {
      console.log('This is the default engine.');
    }
  });
});
```

#### Set Speech Engine

Sets the text-to-speech engine to use for all subsequent synthesis.

It rejects with `engine_error` when the engine is not one that `getEngines()` lists, and speech goes on with the engine used before. Samsung TTS is an example: Samsung blocks other apps from it.

**API Definition**

```ts
Speech.setEngine(engineName: string): Promise<void>
```

**Example Usage:**

```ts
// First, get available engines
const engines = await Speech.getEngines();

if (engines.length > 0) {
  // Then set a specific engine by its name
  await Speech.setEngine(engines[0].name);
}
```

#### Open Voice Data Installer

Opens the system activity that allows the user to install or manage TTS voice data.

It opens the installer of the engine set with `setEngine()`, or of the default engine, so a phone with several TTS engines (for example Samsung TTS and Google TTS) does not show an engine chooser. Before the [first use](#engine-management-android) of the engine, the default engine is not known yet, and Android may show the chooser. If that engine has no installer, Android picks the activity as before. On Samsung phones with Samsung TTS as the system default, apps speak with Google TTS (Samsung blocks other apps from its engine), so Google's installer opens. The promise rejects with `UNSUPPORTED_OPERATION` when no installer exists.

**API Definition**

```ts
Speech.openVoiceDataInstaller(): Promise<void>
```

**Example Usage:**

```ts
Speech.openVoiceDataInstaller().catch(error => {
  console.error('Failed to open voice data installer.', error);
});
```

---

### Initializing Global Speech Options

Set global speech options that apply to all speech synthesis calls.

**API Definition:**

```ts
Speech.initialize(options: VoiceOptions): void
```

**VoiceOptions Properties:**

| Property     | Type                              | Description                                                                                     | Platform Support |
| ------------ | --------------------------------- | ----------------------------------------------------------------------------------------------- | ---------------- |
| `language`   | `string`                          | Language code or IETF BCP 47 language tag (e.g., `'en-US'`, `'fr-FR'`)                          | Both             |
| `volume`     | `number`                          | Volume level from `0.0` (silent) to `1.0` (maximum)                                             | Both             |
| `voice`      | `string`                          | Specific voice identifier to use (obtained from `getAvailableVoices()`)                         | Both             |
| `pitch`      | `number`                          | Pitch multiplier: Android `0.1`–`2.0`, iOS `0.5`–`2.0`                                          | Both             |
| `rate`       | `number`                          | Speech rate: Android `0.1`–`2.0`, iOS varies based on `AVSpeechUtterance` limits                | Both             |
| `ducking`    | `boolean`                         | If `true`, temporarily lowers audio from other apps while speech is active. Defaults to `false` | Both             |
| `silentMode` | `'obey' \| 'respect' \| 'ignore'` | Controls how speech interacts with the device's silent switch. Ignored if `ducking` is `true`   | iOS only         |

On Android, neural engines (Kokoro, Kitten, Supertonic and add-ons) always ask other apps to duck while they speak, whatever `ducking` says; the option applies to the OS engine. For every engine, `ducking` and `silentMode` can be set in `Speech.initialize({engine, ducking, silentMode})` and in a speak's or stream's options; a call's own value wins. Init values are defaults for the engine they were given with: a later `initialize()` replaces them, so `initialize({engine: 'kitten', ducking: true})` followed by `initialize({engine: 'os-native'})` speaks OS speech without ducking. With `ducking: true`, Android OS speech also gets call and alarm interruptions (see [Audio interruptions](#audio-interruptions)). On both platforms, OS speech with `ducking: true` keeps other apps ducked for its whole queue or stream and lets them back up 5 s after it goes idle, or at once on `Speech.stop()`.

**silentMode Options (iOS only):**

- **`obey`** (default): Does not change the app's audio session. Speech follows the system default behavior.
- **`respect`**: Speech will be silenced by the ringer switch. Use for non-critical audio content.
- **`ignore`**: Speech will play even if the ringer is off. Use for critical audio when ducking is not desired.

**Example Usage:**

```ts
Speech.initialize({
  language: 'en-US',
  volume: 1.0,
  pitch: 1.2,
  rate: 0.8,
  ducking: false,
  silentMode: 'obey', // iOS only; ignored if ducking is true
});
```

---

### Resetting Speech Options

Reset all global speech options to their default values.

**API Definition:**

```ts
Speech.reset(): void
```

**Example Usage:**

```ts
Speech.reset();
```

---

### Speaking Text

Speak a given text using the current global settings.

**API Definition:**

```ts
Speech.speak(text: string): Promise<void>
```

**Example Usage:**

```ts
Speech.speak('Hello, world!');
```

---

### Speaking Text with Custom Options

Override global options for a specific utterance.

**API Definition:**

```ts
Speech.speakWithOptions(text: string, options: VoiceOptions): Promise<void>
```

**Example Usage:**

```ts
Speech.speakWithOptions('Hello!', {
  language: 'en-US',
  pitch: 1.5,
  rate: 0.8,
});
```

---

### Controlling Speech

#### **Stop Speech**

Immediately stops any ongoing or in queue speech synthesis.

```ts
Speech.stop().then(() => console.log('Speech stopped'));
```

#### **Starting a new utterance**

On the neural engines (Kokoro, Supertonic, Kitten, and add-ons that follow [the add-on contract](#writing-an-add-on)), a new `speak()` or `createSpeechStream()` replaces whatever the engine is speaking, as if `Speech.stop()` had been called first: the previous `speak()` promise or stream `finalize()` resolves, `onStopped` fires for the chunk that was playing, and none of its remaining sentences play. This holds in every order (speak or stream, then speak or stream).

On the OS engine, `speak()` after `speak()` queues: the second utterance plays when the first ends. Call `Speech.stop()` first to replace it instead. A stream on the OS engine replaces, and is replaced by, a new `speak()` or stream, as on the neural engines.

#### **Pause Speech**

> **Note:** On Android, API 26+ (Android 8+) required.

```ts
Speech.pause().then(isPaused => {
  console.log(isPaused ? 'Speech paused' : 'Nothing to pause');
});
```

On the neural engines (Kokoro, Supertonic, Kitten), a pause works at any point of a `speak()` or stream, including between two chunks (while the next one is being synthesized, or while a stream waits for more text). There it resolves `true`, `onPause` fires, and the next chunk waits until `Speech.resume()` (`onResume` fires) or is dropped by `Speech.stop()` or a new utterance (`onStopped` fires). A paused stream's `finalize()` resolves only after it is resumed and has played. Between two utterances there is nothing to pause, and `pause()` resolves `false`.

On Android's OS engine, `pause()` resolves before the engine has stopped. Call `Speech.resume()` only after `onPause`, or after the utterance's `onFinish` or `onError` if it ended just then: an earlier `resume()` can drop the paused utterance (`onStopped` fires). If none of them comes, `resume()` or `stop()` still ends the hold.

#### **Resume Speech**

> **Note:** On Android, API 26+ (Android 8+) required.

```ts
Speech.resume().then(isResumed => {
  console.log(isResumed ? 'Speech resumed' : 'Nothing to resume');
});
```

#### **Check if Speaking**

Determine if speech synthesis is currently active.

```ts
Speech.isSpeaking().then(isSpeaking => {
  console.log(isSpeaking ? 'Currently speaking or paused' : 'Not speaking');
});
```

---

### Event Callbacks

Subscribe to event callbacks for speech synthesis lifecycle monitoring.

#### **onError**

Triggers when an error occurs. On Android's OS engine, also for an utterance that the engine refused, or lost (reported once a later one starts); the queued ones still play.

```ts
const errorSubscription = Speech.onError(({id}) => {
  console.error(`Speech error (ID: ${id})`);
});

//Cleanup
errorSubscription.remove();
```

#### **onStart**

Triggers when speech starts. With the OS engine, once per utterance. With the neural engines (Kokoro, Kitten, Supertonic and add-on engines), once per chunk as it starts playing, so a long `speak()` or a stream fires it several times.

```ts
const startSubscription = Speech.onStart(({id}) => {
  console.log(`Speech started (ID: ${id})`);
});

//Cleanup
startSubscription.remove();
```

#### **onFinish**

Triggers when speech completes. With the OS engine, once per utterance. With the neural engines, once per chunk as it finishes playing, so it is not the end of the utterance. To know when a neural `speak()` or stream has finished, await `Speech.speak()` or the stream's `finalize()`; both resolve once the last chunk has played (or after `stop()`).

```ts
const finishSubscription = Speech.onFinish(({id}) => {
  console.log(`Speech finished (ID: ${id})`);
});

//Cleanup
finishSubscription.remove();
```

#### **onPause**

Triggers when speech paused.

> **Note:** On Android, API 26+ (Android 8+) required.

```ts
const pauseSubscription = Speech.onPause(({id}) => {
  console.log(`Speech paused (ID: ${id})`);
});

//Cleanup
pauseSubscription.remove();
```

#### **onResume**

Triggers when speech resumed.

> **Note:** On Android, API 26+ (Android 8+) required.

```ts
const resumeSubscription = Speech.onResume(({id}) => {
  console.log(`Speech resumed (ID: ${id})`);
});

//Cleanup
resumeSubscription.remove();
```

#### **onStopped**

Triggers when speech is stopped. On Android's OS engine, `Speech.stop()` fires it once, for the utterance that plays. When the library drops speech itself, it fires for every queued utterance, in order: when the engine hangs for 27 s while a call waits, on `setEngine()`, and when audio focus is lost for good.

```ts
const stoppedSubscription = Speech.onStopped(({id}) => {
  console.log(`Speech stopped (ID: ${id})`);
});

//Cleanup
stoppedSubscription.remove();
```

#### **onProgress**

> **Note:** On Android, API 26+ (Android 8+) required.

**Callback Parameters:**

- `id`: The utterance identifier
- `length`: The text being spoken length
- `location`: The current position in the spoken text

```ts
const progressSubscription = Speech.onProgress(({id, location, length}) => {
  console.log(
    `Speech ${id} progress, current word length: ${length}, current char position: ${location}`,
  );
});

//Cleanup
progressSubscription.remove();
```

---

## HighlightedText

The `HighlightedText` component allows you to display text with customizable highlighted segments. This is especially useful for emphasizing parts of text (e.g., the currently synthesized text). In addition to the specialized properties listed below, the component accepts all standard React Native `<Text>` props.

### Importing the Component

```tsx
import {HighlightedText} from '@pocketpalai/react-native-speech';
```

### Properties

- **text**  
  _Type:_ `string`  
  The full text content to be displayed.

- **highlightedStyle**  
  _Type:_ `StyleProp<TextStyle>`  
  The base style applied to all highlighted segments. This style can be overridden by segment-specific styles defined in the `highlights` prop.

- **highlights**  
  _Type:_ `Array<{ start: number; end: number; style?: StyleProp<TextStyle> }>`  
  An array of objects that define which parts of the text should be highlighted. Each object must include:

  - **start**: The starting character index of the segment.
  - **end**: The ending character index of the segment.
  - **style** (optional): Custom style for this particular segment.

- **onHighlightedPress**  
  _Type:_ `(segment: { text: string; start: number; end: number }) => void`  
  A callback function that is invoked when a highlighted segment is pressed. The function receives an object containing:
  - **text**: The text content of the pressed segment.
  - **start**: The starting index of the segment.
  - **end**: The ending index of the segment.

### Example

```tsx
import React from 'react';
import {
  HighlightedText,
  type HighlightedSegmentProps,
  type HighlightedSegmentArgs,
} from '@pocketpalai/react-native-speech';
import {Alert, SafeAreaView, StyleSheet} from 'react-native';

const TEXT = 'This is a sample text where some parts are highlighted.';

const ExampleHighlightedText: React.FC = () => {
  const highlights: Array<HighlightedSegmentProps> = [
    {start: 10, end: 21},
    {start: 43, end: 54, style: styles.customHighlightedStyle},
  ];

  const onHighlightedPress = React.useCallback(
    ({text, start, end}: HighlightedSegmentArgs) =>
      Alert.alert(
        'Highlighted Segment',
        `Segment "${text}" starts at ${start} and ends at ${end}`,
      ),
    [],
  );

  return (
    <SafeAreaView style={styles.container}>
      <HighlightedText
        text={TEXT}
        style={styles.text}
        highlights={highlights}
        highlightedStyle={styles.highlighted}
        onHighlightedPress={onHighlightedPress}
      />
    </SafeAreaView>
  );
};

const styles = StyleSheet.create({
  container: {
    padding: 16,
  },
  text: {
    fontSize: 16,
  },
  highlighted: {
    backgroundColor: 'yellow',
    fontWeight: 'bold',
  },
  customHighlightedStyle: {
    color: 'white',
    backgroundColor: 'blue',
  },
});

export default ExampleHighlightedText;
```

To learn more about how to use the component, [check out here](../example/src/views/RootView.tsx).

## Example Application

Check out the [example project](../example/).

---

## Neural Engines

v2.0 adds three on-device neural engines that share the same public API (`Speech.speak`, `Speech.stop`, progress events, etc.). Pick an engine at `initialize()` time; switch engines by calling `initialize()` again with a different `engine` discriminant.

The library ships no model or dictionary data. Consumer apps must download assets and pass local paths. See `example/src/utils/` for reference model managers and [LICENSES.md](./LICENSES.md) for upstream sources.

Install the optional peer:

```sh
npm install onnxruntime-react-native
```

On iOS, pin the native runtime to the same version as `onnxruntime-react-native`. Its podspec depends on `onnxruntime-c` without a version, so CocoaPods resolves whatever it last saw (a fresh `pod update` takes the newest), and the JS and native versions can differ silently. The model-file results below depend on the native version (#71). In your `Podfile` target, read the version from the installed package so the pin follows upgrades:

```ruby
ort_package = Pod::Executable.execute_command('node', ['-p',
  'require.resolve("onnxruntime-react-native/package.json", {paths: [process.argv[1]]})', __dir__]).strip
pod 'onnxruntime-c', JSON.parse(File.read(ort_package))['version']
```

If your `Podfile.lock` already has a different `onnxruntime-c`, run `pod update onnxruntime-c` once; a plain `pod install` stops with a version conflict.

Not every `onnxruntime-react-native` release has an `onnxruntime-c` pod of the same version (there is no 1.23.2, for example). If `pod install` reports that no spec satisfies the version, pin the closest published version with the same major.minor by hand (`pod 'onnxruntime-c', '1.23.0'`).

All neural engines accept a `maxChunkSize` (default 400 chars) and `executionProviders`, an array of EPs in fallback order (`'coreml' | 'xnnpack' | 'cpu'`, or option objects like `{name: 'coreml', coreMlFlags}`). Omit it to use the platform defaults:

| Engine | iOS | Android |
| --- | --- | --- |
| Kokoro, Kitten, Supertonic | cpu | xnnpack, cpu (cpu only on x86/x86_64) |

All neural engines run on the bare CPU on iOS. On an iPhone 13 Pro, CoreML with the default flags was never faster than the CPU and cost up to several times the memory:

| iPhone 13 Pro, median of 3 | CoreML (old default): RTF, peak memory | cpu: RTF, peak memory |
| --- | --- | --- |
| Kokoro `model_quantized.onnx` | 0.84, 1.1 GB | 0.78, 0.27 GB |
| Kokoro `model.onnx` | 0.62, 1.4 GB | 0.58, 0.49 GB |
| Kokoro `model_fp16.onnx`, `model_q8f16.onnx` | fails in the first `speak()` | 0.57 / 0.79, 0.53 / 0.27 GB |
| Kitten nano (fp32) | 0.17, 0.18 GB | 0.17, 0.18 GB |

Supertonic v2 on CoreML ran slower than the CPU at 2.2 GB instead of 0.3 GB, and v3 grew past the app's 3 GB memory limit in the first `speak()`, so iOS killed the app. Phones with less RAM give an app a much lower memory limit than the 13 Pro's 3 GB ([#115](https://github.com/a-ghorbani/react-native-speech/issues/115), [#150](https://github.com/a-ghorbani/react-native-speech/issues/150)). xnnpack was no faster than the bare CPU there either. Passing `executionProviders` yourself still uses exactly what you pass.

ONNX Runtime before 1.31 (iOS ships 1.24.3; Android apps get the latest unless they pin it) can crash natively when the first xnnpack sessions in a process are created at the same time ([#148](https://github.com/a-ghorbani/react-native-speech/issues/148)). With xnnpack, Supertonic creates one of its four models alone before the other three. Don't initialize two engines with xnnpack at once yourself.

Long text is chunked and synthesized incrementally; `chunkProgress` events fire as each chunk starts.

### Kokoro

Kokoro-82M, Apache-2.0. The v1.0 model has voices for American and British English, Spanish, French, Hindi, Italian, Japanese, Brazilian Portuguese and Mandarin, and text input works for English (`a*`/`b*` voices) and, opt-in, Mandarin (`z*` voices, after `import '@pocketpalai/react-native-speech/zh'` with `pinyin-pro` installed). For the other voices, the library has no phonemizer: pass IPA yourself (`Speech.speak({phonemes})`, phonemized with the conventions Kokoro was trained on: espeak-ng for es/fr/hi/it/pt, misaki for ja), or use Supertonic for multilingual text. See [Supported languages](../README.md#supported-languages).

Required config fields:

- `modelPath` — Kokoro ONNX model.
- `voicesPath` — packed voices binary.
- Either `tokenizerPath` (HuggingFace tokenizer JSON), or `vocabPath` + `mergesPath` (legacy BPE pair).

Optional:

- `phonemizerType`: `'js'` (default, MIT hans00), `'js-ipa'` (raw IPA), `'none'` (pass-through).
- `dictPath`: EPD1-format IPA dictionary when using `'js'` / `'js-ipa'`.
- `maxChunkSize`, `executionProviders`.

```ts
import Speech, {TTSEngine} from '@pocketpalai/react-native-speech';

await Speech.initialize({
  engine: TTSEngine.KOKORO,
  modelPath: 'file:///.../kokoro.onnx',
  voicesPath: 'file:///.../voices.bin',
  tokenizerPath: 'file:///.../tokenizer.json',
  dictPath: 'file:///.../en-us.bin',
  maxChunkSize: 200,
});

await Speech.speak('Hello from Kokoro.', 'af_bella', {speed: 1.0, volume: 1.0});
```

Voice blending: pass multiple voice IDs (see `src/engines/kokoro/VoiceLoader.ts`).

> **Which model file:** use `model_quantized.onnx` (int8, 88 MB) or `model.onnx` (fp32, 311 MB) from [onnx-community/Kokoro-82M-v1.0-ONNX](https://huggingface.co/onnx-community/Kokoro-82M-v1.0-ONNX). The fp16 builds can produce NaN audio on the CPU and XNNPACK providers; synthesis then fails with a `produced NaN audio` error:
>
> | onnxruntime | `model_quantized.onnx` | `model.onnx` | `model_q8f16.onnx` | `model_fp16.onnx` |
> | --- | --- | --- | --- | --- |
> | 1.18 – 1.23 | ok | ok | ok | NaN on some inputs |
> | 1.24 – 1.26 | ok | ok | NaN on every input | NaN on some inputs |
>
> With `model_q8f16.onnx` on onnxruntime 1.24+, each chunk is also at least 8× slower to synthesize. Measured on arm64 with onnxruntime-node and on Android with onnxruntime-react-native 1.24.3 (#71). On an iPhone 13 Pro with 1.24.3, both files gave clean audio on the bare CPU for the test text, at about the speed of `model_quantized.onnx` ([#150](https://github.com/a-ghorbani/react-native-speech/issues/150)), so the guard may not trigger there; `model_quantized.onnx` or `model.onnx` remain the safe choice.

### Supertonic

Fast English / multilingual pipeline composed of four ONNX models.

Required config fields (all local ONNX paths plus unicode indexer):

- `durationPredictorPath`
- `textEncoderPath`
- `vectorEstimatorPath`
- `vocoderPath`
- `unicodeIndexerPath`
- `voicesPath` — directory or manifest JSON.

Optional:

- `defaultInferenceSteps` — diffusion steps (default 5).
- `maxChunkSize`, `executionProviders`.

```ts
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
```

Chunking: Supertonic is fast enough that larger chunks (400–800 chars) typically win. Set `maxChunkSize` lower only for a streaming-like first-audio latency.

#### Choosing a model version

The engine runs all three upstream models with the same file layout and API; the version is whichever files you pass.

| Model | Languages | Download |
| --- | --- | --- |
| [v1](https://huggingface.co/Supertone/supertonic) | en | ~265 MB |
| [v2](https://huggingface.co/Supertone/supertonic-2) | en, ko, es, pt, fr | ~265 MB |
| [v3](https://huggingface.co/Supertone/supertonic-3) | 31 languages + `na` | ~400 MB |

On Android, v3 synthesizes 3.5–6× slower than v2 at the same `inferenceSteps`.

v3 is slower because its diffusion model is bigger: it runs classifier-free guidance inside the model (a conditional and an unconditional pass, batched, at every step) and its feed-forward layers are twice as wide. Each diffusion step does about 4× the multiply-adds of a v2 step. Neither the execution provider nor the thread count changes this ([#100](https://github.com/a-ghorbani/react-native-speech/issues/100)).

Measured with the example app (release build, synthesis only, median of 3–5 rounds, voices F1/M1):

| Phone | v2 RTF | v3 RTF | v2 first audio (stream) | v3 first audio (stream) | Peak RAM (v2 → v3) |
| --- | --- | --- | --- | --- | --- |
| Xiaomi, Snapdragon 8 Elite Gen 5 (2025) | 0.07 | 0.34 | 0.42 s | 0.92 s | ~820 → ~1060 MB |
| OnePlus 6, Snapdragon 845 (2018) | 0.29 | 1.03 | 1.0 s | 6.0 s | ~1050–1170 → ~1170–1290 MB |

RTF is synthesis time ÷ audio duration, so above 1 the voice cannot keep up with playback and a stream stalls between chunks. First audio is for `createSpeechStream` with `firstChunk: 'clause'`, text arriving at 20 tokens/s.

Quality: v3 is clearly better than v2 in English; in ko, es, pt and fr the 40-sentence sample shows no significant difference either way (WER measures intelligibility, not naturalness). Whisper large-v3 word error rate at 5 steps, v2 → v3: English 8.1 → 4.9 % (124 sentences × 4 voices), and on 40 [FLORES-200](https://github.com/facebookresearch/flores) sentences × 2 voices en 6.2 → 5.1, ko 15.9 → 14.1, es 11.0 → 6.2, pt 6.2 → 4.8, fr 8.8 → 8.6 %.

So:

- On recent phones, use v3: it covers all 31 languages, is better in English and comparable in ko, es, pt and fr.
- For en, ko, es, pt and fr on phones of the Snapdragon 845 class (2018), use v2: on that phone v3 is slower than real time.
- To trade a little quality for speed on v3, pass `inferenceSteps: 4` (or `defaultInferenceSteps: 4` in the config): about 17 % faster on the 2025 phone above, English WER 5.6 % instead of 4.9 %. It does not make v3 reliably real-time on the 2018 phone (median RTF 0.93, p90 2.0). Do not go below 4 on v3: at 3 steps the speech degrades, for some voices severely (English WER 17 %).

Keep the voice files with their model: the voice style files of v2 and v3 have the same names and shapes but are different embeddings, so load `voice_styles/` from the same repo as the ONNX files.

#### Upgrading from v2 to v3

v3 is a drop-in replacement for files and API (no config change), but it is slower: check the cost above on your slowest supported phone before switching.

- Replace the files the engine loads with those from [Supertone/supertonic-3](https://huggingface.co/Supertone/supertonic-3): the four ONNX models, `unicode_indexer.json` and `voice_styles/`. The file names and layout are the same as v2, and the download is about 135 MB larger.
- The same ten voice IDs (`F1`–`F5`, `M1`–`M5`) exist, but they are re-trained voices and do not sound identical to v2's.
- `language` accepts all 31 v3 codes plus `'na'`. v2's five codes keep working.
- The license is unchanged (Open RAIL-M, see [LICENSES.md](LICENSES.md)).

### Kitten

Compact IPA-driven model. Variants: `micro`, `nano-int8`, `nano-fp32`, `mini`.

Required config fields:

- `modelPath`
- `voicesPath` — voices JSON (pre-converted from NPZ) or manifest.

Optional:

- `tokenizerPath` — overrides built-in IPA symbol table.
- `dictPath` — EPD1 dict for JS phonemizer.
- `maxChunkSize`, `executionProviders`.

```ts
await Speech.initialize({
  engine: TTSEngine.KITTEN,
  modelPath: 'file:///.../kitten_tts_nano_v0_8.onnx',
  voicesPath: 'file:///.../voices.json',
  dictPath: 'file:///.../en-us.bin',
});

await Speech.speak('Hello from Kitten.', 'expr-voice-2-f');
```

### Chunk progress

Neural engines emit `chunkProgress` events as each chunk starts synthesizing:

```ts
Speech.addChunkProgressListener(event => {
  // event.chunkIndex / event.totalChunks / event.chunkText / event.textRange
});
```

`textRange.start` / `textRange.end` map the chunk back into the original input string; this is what the `HighlightedText` component uses to move its highlight.

### Streaming on a slow device

With `firstChunk: 'clause'`, a stream starts with a short first chunk, and the next chunk is synthesized while it plays. On a slow phone, or when an LLM uses the CPU at the same time, a very short first chunk can play for less time than it takes to synthesize anything after it, and the stream pauses after it. `maxFirstChunkHoldMs` (default 0) trades a later start for that pause: when the first chunk took more than 1.1 times as long to synthesize as it plays, it waits up to that many milliseconds to start, until the next chunk is about to be ready. Phones that synthesize faster than real time never wait. See the README section on `firstChunk` for measured numbers.

```ts
const stream = Speech.createSpeechStream(undefined, {
  firstChunk: 'clause',
  maxFirstChunkHoldMs: 2000,
});
```

### Audio interruptions

All engines forward OS-level audio interruptions (iOS `AVAudioSession`, Android `AudioFocus`) as a JS event:

```ts
import {onAudioInterruption} from '@pocketpalai/react-native-speech';

const subscription = onAudioInterruption(event => {
  // event.type: 'began' | 'ended'
  // event.shouldResume: on 'ended', whether the OS suggests resuming
});

// Later:
subscription.remove();
```

**OS engine.** On iOS, OS speech pauses on an interruption (a call, an alarm) and both events fire, whatever `ducking` says. On Android, OS speech gets them only with `ducking: true` (in `Speech.initialize({engine: 'os-native', ducking: true})` or a speak's options): Android tells only an app that holds audio focus, and holding focus ducks other apps, so `ducking: false` takes no focus and gets no events. With `ducking: true`, OS speech holds focus for its whole queue or stream and releases it 5 s after it goes idle. A call or alarm pauses it (`began`, then `onPause`); when it ends, `ended` arrives with `shouldResume: true`, and speech stays paused until you call `Speech.resume()` (it continues from the paused sentence) or `Speech.stop()`. If another app takes focus for good (it starts playing music), OS speech stops (`began`, then `onStopped` for every queued utterance). Before Android 8 (API 26), which cannot pause OS speech, a call or alarm stops it instead.

### Headphones or Bluetooth removed (iOS, neural engines)

When the headphones, Bluetooth device, AirPlay or CarPlay output that speech is playing on goes away, playback pauses and `onPause` fires, as with Music or Podcasts, so the speech never moves to the phone speaker by itself. This can happen mid-sentence, between two chunks of a `speak()` or stream, or up to 30 s after the last chunk ended, while a stream's next chunk may still come; in that case `onPause` arrives with no `onStart` before it, and when the next chunk comes it starts paused (its `onStart` is followed by another `onPause`).

The pause holds, through an interruption that ends with `shouldResume` and for later chunks, until you call `Speech.resume()` (playback continues on the current output) or `Speech.stop()`. Show a paused state with a resume control when you get an `onPause` you did not request. A new `speak()` or stream ends it and plays normally (`onStopped` fires for the held one if it was held between chunks). Connecting a new output does not pause.

### Faster first audio after a stop (onnxruntime-react-native patch)

`onnxruntime-react-native` (1.24.3, the latest release) cannot stop a model inference once it has started. After `Speech.stop()`, or a new `speak()` or stream that replaces the current one, the inference that was running keeps going, and the next utterance's first inference shares the CPU with it until it ends. With Kokoro fp32 on a Pixel 9, the first audio after a stop takes about 7 s, against about 4 s when nothing is running (about 15 s at `maxChunkSize: 200`).

Kokoro, Kitten and Supertonic pass an `AbortSignal` to every inference and abort it on `stop()`, on a replacing call, on `release()`, and on a stream handle's `cancel()`. The binding honors the signal only with a small patch to its C++ (`cpp/InferenceSessionHostObject.cpp`, shared by Android and iOS). Supertonic synthesizes each chunk in several inferences (duration, text encoder, one per diffusion step, vocoder); it starts none of the remaining ones after a stop, with or without the patch, so without the patch it waits only for the one inference that is running. With the patch, the running inference ends within about 10–40 ms (up to ~0.5 s with 200-char chunks), and first audio after a stop is about the same as from idle (Pixel 9, Kokoro fp32: about 3.5–4.2 s). Without the patch, nothing changes: the signal is ignored, and nothing is passed to the older bridge binding (1.23).

The patch ships with this package as `patches/onnxruntime-react-native+1.24.3.patch` (also [on GitHub](../patches/onnxruntime-react-native+1.24.3.patch)), in [patch-package](https://github.com/ds300/patch-package) format:

1. Add patch-package to your app (`yarn add -D patch-package`, with `"postinstall": "patch-package"` in `package.json`).
2. If your app has no `patches/onnxruntime-react-native+1.24.3.patch` yet, copy the file into `patches/`:
   ```sh
   cp node_modules/@pocketpalai/react-native-speech/patches/onnxruntime-react-native+1.24.3.patch patches/
   ```
   If you already patch `onnxruntime-react-native` (for example for 16 KB pages, as `example/patches/` does), add this file's `diff --git` section to your existing patch instead.
3. Reinstall (`yarn`), then rebuild the native app (Android and iOS).

To check that it works: in a debug build (`__DEV__`), a stop that ends an inference logs `Run terminated on stop: Exiting due to terminate flag being set to true.`

The patch is tied to the `onnxruntime-react-native` version. When you upgrade it, check that the patch still applies (patch-package fails the install otherwise) and take the matching file from this package; drop the patch once a release can terminate runs itself.

### Background playback on Android (screen off)

With the screen off, Android moves an app that has no foreground service out of the `top-app` cpuset into `background`, which is cores 0-3 on both phones measured below. Kokoro, Kitten and Supertonic synthesize on the CPU, so they slow down by as much as those cores are slower than the ones they had (Kitten and Supertonic measured; Kokoro not). How much depends on the phone (screen off for 60 s mid-reply, `maxChunkSize: 200`, CPU, Supertonic 5 steps):

| Phone | Cores 0-3 | Kitten, screen off vs on | Supertonic v3 | Gaps mid-reply |
| --- | --- | --- | --- | --- |
| Pixel 9 (Tensor G4) | 4x Cortex-A520 (little) | 8.6x slower | 6x (diffusion), 18x (vocoder) | Supertonic v3: silences of up to 23 s at about half of the chunk boundaries |
| MT6899 | 4x Cortex-A725 (same as the other cores) | 2.2x slower | 2.3x | none |

When synthesizing the next chunk takes longer than playing the current one, a streamed reply goes silent until it catches up.

**Fix: run a foreground service of type `mediaPlayback` while speaking** (or for as long as a hands-free or voice mode is on). The process then stays in the foreground scheduling group with the screen off. On the MT6899 (foreground cpuset: all 8 cores) synthesis runs at screen-on speed. On the Pixel 9 (cores 0-6; its fastest core, 7, stays outside) it runs 1.3x to 2x slower than with the screen on, which was enough to remove the gaps: Supertonic v3 diffusion went from 25.1 to 5.2 ms per frame (4.0 with the screen on), and 0 of 12 chunk boundaries had a gap over 150 ms, against 5 of 9 without the service. This is the app's job, not the library's: the service needs

- the `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_MEDIA_PLAYBACK` permissions and a `<service android:foregroundServiceType="mediaPlayback">` in your app's manifest;
- an ongoing notification (on Android 13+, ask for `POST_NOTIFICATIONS` if you want it shown; the service runs either way);
- a foreground-service declaration for `mediaPlayback` in the Play Console;
- to be started while your app is in the foreground. Android 12+ refuses `startForegroundService()` from the background, so start it when speech or voice mode starts, not when the screen goes off.

Also keep the engine alive while in the background: don't call `Speech.release()` on an `AppState` change to `background` while the service runs.

The example app has a copyable reference: [`BackgroundPlaybackService.kt`](../example/android/app/src/main/java/speech/example/playback/BackgroundPlaybackService.kt), [`BackgroundPlaybackModule.kt`](../example/android/app/src/main/java/speech/example/playback/BackgroundPlaybackModule.kt), the manifest entries in [`AndroidManifest.xml`](../example/android/app/src/main/AndroidManifest.xml), and [`backgroundPlayback.ts`](../example/src/utils/backgroundPlayback.ts), turned on by the "Screen-off playback" toggle.

What does not help (measured on both phones): a partial wake lock (the CPU does not sleep while audio plays), raising thread priority (nothing competes for the cores; the limit is which cores the app may use), and a lower `intraOpNumThreads` (slower; ONNX Runtime's default already matches the four cores).

### Release / cleanup

Neural engines hold ONNX sessions and voice buffers that can run to 200+ MB. Call `Speech.release()` when you're done to free the sessions. Re-initialize before the next call. See [ARCHITECTURE.md](./ARCHITECTURE.md) for memory characteristics per engine.

### Engine add-ons

Engines can also ship as separate packages. Register an add-on once, before initializing it, then use it like any built-in engine:

```ts
import Speech from '@pocketpalai/react-native-speech';
import {MyEngine} from 'my-speech-engine';

Speech.registerEngine(new MyEngine());

const {supported, reason} = await Speech.getEngineSupport('my-engine');
if (supported) {
  await Speech.initialize({engine: 'my-engine', modelPath: '...'});
  await Speech.speak('Hello from an add-on.');
}
```

[`@pocketpalai/react-native-speech-phonon`](../packages/react-native-speech-phonon/README.md) is such an add-on (Gradium's native Phonon engine, `engine: 'phonon'`; no speed or pitch control). Phonon 31m is Apache-2.0, but Phonon 40m is CC BY-NC 4.0 (non-commercial).

The `initialize` call type-checks because the add-on's package declares its config through `CustomEngineConfigs` (see [Writing an add-on](#writing-an-add-on)).

`getEngineSupport` never throws: built-in engines report `{supported: true, reason: 'ok'}`, registered add-ons answer through their own probe, and unregistered ids report `reason: 'unknown-engine'`. `resetEngineSupport(id)` clears a negative result an add-on persisted, so the next probe runs again.

`Speech.getCurrentEngineId()` and `Speech.getAvailableEngineIds()` return `EngineId`s, add-ons included. They replace `getCurrentEngine()` / `getAvailableEngines()`, which are deprecated (typed `TTSEngine` and to be removed or retyped in 3.0; `getAvailableEngines()` lists only engines constructed so far).

#### Writing an add-on

An add-on engine is a class implementing `TTSEngineInterface<TConfig>` whose `name` is its id (built-in ids are reserved). `Speech` calls `initialize(config)` on the first `Speech.initialize`, and `destroy()` + `initialize(config)` on later ones, and the current engine changes only once the latest `initialize` call resolves (a superseded call still resolves but does not switch the engine). The optional members are picked up when present: `synthesizeStream` (used by `createSpeechStream`), `setChunkProgressCallback` (chunk progress events), `getVoicesWithMetadata`, and `getSupport` / `resetSupport` (must not throw or load the model).

- **Imports:** import the engine contract from `@pocketpalai/react-native-speech` and the building blocks from `@pocketpalai/react-native-speech/engine-sdk`, never deep paths; see [Engine add-on API](#engine-add-on-api).
- **Playback:** play only through the shared player so ducking, audio focus, interruptions and `onStart` / `onFinish` behave as for the built-in engines. Audio in JS goes through `neuralAudioPlayer.play(buffer)`. Audio that lives in native memory is played through the core's native PCM sinks (`NeuralPcmSink` / `RNSpeechAudioOutput`), wrapped in `neuralAudioPlayer.playNative(() => myNativeModule.play(...), utterance)` so `Speech.stop()` / `pause()` reach it. Pass one token object for all chunks of a `speak()` or stream (the built-in engines use one per call) and call `neuralAudioPlayer.endUtterance(utterance)` when it ends, so a `Speech.pause()` between two chunks holds the next one. `Speech.pause()` / `resume()` control that shared player only; audio played any other way keeps playing.
- **Audio options:** `Speech` fills `ducking` and `silentMode` in the `options` of `synthesize()` and `synthesizeStream()` from the `Speech.initialize()` defaults when the call leaves them out, so pass `options.ducking` / `options.silentMode` to the player and keep no init-time copy of your own.
- **Replace:** a `synthesize()` or `synthesizeStream()` call must first stop the call still running on the engine (speak or stream), as `stop()` would, so a new utterance replaces the old one (see [Starting a new utterance](#starting-a-new-utterance)). `Speech` does not do this for the engine.
- **`destroy()`:** must tolerate an engine whose `initialize()` never completed or failed: a retry after a failed first `Speech.initialize` calls `destroy()` before initializing again.
- **Typed config:** extend `CustomEngineConfigs` so `Speech.initialize` type-checks the add-on's config:

```ts
declare module '@pocketpalai/react-native-speech' {
  interface CustomEngineConfigs {
    'my-engine': MyEngineConfig;
  }
}
```

- **Native module:** an add-on with native code ships its own TurboModule (its own codegen spec and module name); the core spec stays unchanged.

#### Engine add-on API

The engine contract (the `Speech` methods and root types below) follows semver. The building blocks in the `engine-sdk` subpath and the native PCM sinks are **experimental**: they may change in a minor release until a second add-on exists, so add-ons should pin a tilde range on the core (`"@pocketpalai/react-native-speech": "~2.7.0"`). The engine classes (`KokoroEngine`, `SupertonicEngine`, `KittenEngine`, `OSEngine`) and `engineManager` are not part of the add-on API.

On `Speech`:

| Export | Contract |
| --- | --- |
| `Speech.registerEngine(engine)` | Registers under `engine.name`. Throws for built-in ids, empty names, or replacing an initialized instance; re-registering the same instance is a no-op. |
| `Speech.getEngineSupport(id): Promise<EngineSupport>` | Never throws. |
| `Speech.resetEngineSupport(id): Promise<boolean>` | Never throws; `true` when nothing is persisted. |
| `Speech.getCurrentEngineId(): EngineId` | Changes only once the latest `initialize()` call resolves. |
| `Speech.getAvailableEngineIds(): EngineId[]` | Built-in ids, then registered add-ons in registration order. |

From the package root:

| Export | Contract |
| --- | --- |
| `TTSEngineInterface<TConfig>`, `EngineId`, `EngineSupport`, `EngineStreamHandle`, `AudioBuffer`, `SynthesisOptions`, `SpeechInput`, `PhonemeInput`, `ChunkProgressEvent`, `ReleaseResult`, `ReleaseError`, `CustomEngineConfigs` | Engine contract and config typing. New optional members may be added in minors. |
| `isPhonemeInput` | Input helper. |

From `@pocketpalai/react-native-speech/engine-sdk` (experimental):

```ts
import {
  EngineStreamSession,
  neuralAudioPlayer,
} from '@pocketpalai/react-native-speech/engine-sdk';
```

| Export | Contract |
| --- | --- |
| `EngineStreamSession`, `EngineStreamSessionConfig` | Pipelined synth + play for `synthesizeStream`. `hasAudio` / `discard` / `onCancel` cover audio that stays native; `onCancel` runs synchronously on cancel. |
| `neuralAudioPlayer`, `NeuralAudioPlayer`, `PlaybackOptions` | The single shared player. `play(buffer)` plays JS audio; `playNative(start)` tracks native playback so `Speech.stop()` / `pause()` reach it. Do not construct another `NeuralAudioPlayer` for playback. |
| `TextChunker`, `TextChunk`, `StreamingChunker`, `findFirstClauseEnd`, `assertFirstChunkMaxWords`, `stripMarkdown` | The chunking and markdown stripping the built-in engines use. An engine that supports `firstChunk` passes `firstChunk` and `firstChunkMaxWords` to both `createMarkdownStreamBuffer` and `EngineStreamSession`, so both cut the first chunk at the same place, and `maxFirstChunkHoldMs` to `EngineStreamSession`. |
| `base64ToArrayBuffer`, `loadAssetAsText`, `createComponentLogger` | Asset and logging helpers. |

Native PCM sinks (experimental, as the subpath; both play on the same single neural player as `playAudio`, so a new playback stops and replaces the current one):

- **Android** `com.pocketpalai.speech.NeuralPcmSink`: `NeuralPcmSink.from(reactContext)?.playPcm16(pcm, sampleRate, channels, ducking, promise)`. `ducking` is ignored on Android (neural playback always asks other apps to duck). `from` returns `null` until RNSpeech's module is loaded. Interleaved LE Int16 PCM; `channels` is 1 or 2 (below 1 plays as mono, above 2 rejects with `audio_error` without stopping the current playback). Callable from any thread; playback runs on the module's single audio executor. The promise resolves when playback finishes or is stopped or replaced, and rejects with `audio_error` on failure. Add `implementation project(":pocketpalai_react-native-speech")` to the add-on's Gradle dependencies.
- **iOS** `<RNSpeech/RNSpeechAudioOutput.h>`: `[[RNSpeechAudioOutput shared] playFloatSamples:sampleRate:channels:ducking:silentMode:resolve:reject:]`. `shared` is `nil` until an RNSpeech module is alive. Interleaved float32 samples in [-1, 1]; `channels` as on Android; `silentMode` is `@"obey"` (default), `@"respect"` or `@"ignore"`, as `SynthesisOptions.silentMode`. Callable from any thread; work runs on RNSpeech's serial audio queue. It resolves when playback finishes or is stopped or replaced, and rejects with `audio_error` on failure. Add `s.dependency "RNSpeech"` to the add-on's podspec.

