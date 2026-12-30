/**
 * SpeechStream state-machine tests.
 *
 * The stream is engine-agnostic by design: it takes an injected
 * `synthesize(text)` function and an injected `stop()`. We mock those
 * as controllable promises so every test can assert exactly when a
 * batch is dispatched and how batches are composed.
 *
 * Covers all load-bearing cases from the streaming-API spec:
 *   1. Single append with one sentence flushes immediately.
 *   2. Appends totalling < TARGET_CHARS don't flush until finalize.
 *   3. Appends crossing TARGET_CHARS during playback pre-queue a batch.
 *   4. Underrun with half a sentence — don't flush.
 *   5. Underrun with complete sentence + incomplete tail — flush the
 *      complete part, keep the tail.
 *   6. finalize() flushes the tail and resolves only after playback.
 */

import {SpeechStreamImpl} from '../SpeechStream';

/**
 * A mock synthesize function that exposes per-call promise handles so
 * tests can resolve them at the right moment.
 */
function makeControllableSynth() {
  type Call = {
    text: string;
    resolve: () => void;
    reject: (err: Error) => void;
    promise: Promise<void>;
  };
  const calls: Call[] = [];
  const synthesize = jest.fn((text: string) => {
    let resolve!: () => void;
    let reject!: (err: Error) => void;
    const promise = new Promise<void>((res, rej) => {
      resolve = res;
      reject = rej;
    });
    const call: Call = {text, resolve, reject, promise};
    calls.push(call);
    return promise;
  });
  return {synthesize, calls};
}

/** Advance enough microtasks for inflight-finalize callbacks to run. */
async function flushMicrotasks() {
  // A handful of awaits — more than enough to unblock chained `.then`s.
  for (let i = 0; i < 5; i++) {
    await Promise.resolve();
  }
}

describe('SpeechStream', () => {
  test('1. single append with one sentence flushes immediately', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({synthesize, stop});

    stream.append('Hello world. ');
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(calls[0]!.text).toBe('Hello world. ');
  });

  test('2. appends below target with no sentence boundary do not flush until finalize', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({
      synthesize,
      stop,
      options: {targetChars: 300},
    });

    stream.append('Hello');
    stream.append(' there');
    stream.append(' friend');
    await flushMicrotasks();

    expect(synthesize).not.toHaveBeenCalled();

    const finalizePromise = stream.finalize();
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(calls[0]!.text).toBe('Hello there friend');

    calls[0]!.resolve();
    await expect(finalizePromise).resolves.toBeUndefined();
  });

  test('2b. first sentence flushes; additional sub-target text waits for playback to finish', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({
      synthesize,
      stop,
      options: {targetChars: 300},
    });

    stream.append('First sentence. ');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(calls[0]!.text).toBe('First sentence. ');

    // More short text arrives while batch 1 is playing, under target, no
    // complete sentence yet. No second flush should happen.
    stream.append('still typing');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);
  });

  test('3. crossing target during playback pre-queues a batched next call', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({
      synthesize,
      stop,
      options: {targetChars: 40},
    });

    stream.append('One. ');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);

    // Build buffer above target while batch 1 is still playing.
    stream.append('Two is here. Three is longer now. Four!');
    // "Two is here. Three is longer now. Four!" > 40 chars.
    await flushMicrotasks();

    // Second batch should already be queued. The stream pumps it only
    // after the first resolves.
    expect(synthesize).toHaveBeenCalledTimes(1);

    calls[0]!.resolve();
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(2);
    // Batch 2 should contain the complete sentences only — the trailing
    // "Four!" has no post-punctuation whitespace so it stays buffered.
    expect(calls[1]!.text).toBe('Two is here. Three is longer now. ');

    calls[1]!.resolve();
  });

  test('4. underrun with half a sentence does not flush', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({
      synthesize,
      stop,
      options: {targetChars: 300},
    });

    stream.append('First. ');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);

    stream.append('half a sent');
    await flushMicrotasks();

    // Resolve batch 1 → underrun moment. Buffer has no complete sentence.
    calls[0]!.resolve();
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
  });

  test('5. underrun with complete sentence + incomplete tail flushes only the complete part', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({
      synthesize,
      stop,
      options: {targetChars: 300},
    });

    stream.append('First. ');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);

    // Below target, no sentence end → no pre-queue during playback.
    stream.append('Second done. tail');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);

    // Resolve batch 1 to trigger the underrun guard.
    calls[0]!.resolve();
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(2);
    expect(calls[1]!.text).toBe('Second done. ');

    // The tail should still be buffered; finalize flushes it.
    calls[1]!.resolve();
    const finalizePromise = stream.finalize();
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(3);
    expect(calls[2]!.text).toBe('tail');

    calls[2]!.resolve();
    await expect(finalizePromise).resolves.toBeUndefined();
  });

  test('6. finalize flushes the tail and resolves only after playback completes', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({synthesize, stop});

    stream.append('Only sentence, no trailing space');
    await flushMicrotasks();
    expect(synthesize).not.toHaveBeenCalled();

    const finalizePromise = stream.finalize();
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(calls[0]!.text).toBe('Only sentence, no trailing space');

    // Finalize should still be pending since synth hasn't resolved.
    let settled = false;
    finalizePromise.then(() => (settled = true));
    await flushMicrotasks();
    expect(settled).toBe(false);

    calls[0]!.resolve();
    await expect(finalizePromise).resolves.toBeUndefined();
  });

  test('cancel clears the queue, stops in-flight, and ignores subsequent appends', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({synthesize, stop});

    stream.append('First. Second. ');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);

    await stream.cancel();
    expect(stop).toHaveBeenCalledTimes(1);

    // Resolve the in-flight as if the engine stopped — no follow-up.
    calls[0]!.resolve();
    stream.append('More text');
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
  });

  test('cancel during finalize resolves finalize without throwing', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({synthesize, stop});

    stream.append('Hello. ');
    await flushMicrotasks();
    const finalizePromise = stream.finalize();

    await stream.cancel();
    calls[0]!.resolve();

    await expect(finalizePromise).resolves.toBeUndefined();
  });

  test('CJK: chinese sentence flushes on 。 without trailing whitespace', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({synthesize, stop});

    // CJK punctuation is unambiguous — no trailing space needed. Without
    // this branch in the regex, nothing would flush until finalize and
    // CJK streaming would regress vs. the per-sentence fallback.
    stream.append('你好。');
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(calls[0]!.text).toBe('你好。');

    calls[0]!.resolve();
  });

  test('CJK: multiple consecutive CJK punct collapses into one boundary', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({synthesize, stop});

    stream.append('你好？！');
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(calls[0]!.text).toBe('你好？！');

    calls[0]!.resolve();
  });

  test('CJK: mixed ASCII + CJK handles both boundary styles', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({
      synthesize,
      stop,
      options: {targetChars: 300},
    });

    stream.append('Hello! ');
    await flushMicrotasks();
    expect(calls[0]!.text).toBe('Hello! ');

    // CJK follow-up arrives while batch 1 is playing — below target, so
    // no pre-queue during playback.
    stream.append('你好。再見。');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);

    // Resolve batch 1 → underrun fires, picks up all complete CJK sentences.
    calls[0]!.resolve();
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(2);
    expect(calls[1]!.text).toBe('你好。再見。');

    calls[1]!.resolve();
  });

  test('CJK: ASCII decimal still not mistaken for sentence end', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const stream = new SpeechStreamImpl({synthesize, stop});

    // "3.14" should not match — the ASCII branch still requires
    // trailing whitespace. Only flushes on finalize.
    stream.append('3.14');
    await flushMicrotasks();
    expect(synthesize).not.toHaveBeenCalled();

    const finalizePromise = stream.finalize();
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(calls[0]!.text).toBe('3.14');

    calls[0]!.resolve();
    await expect(finalizePromise).resolves.toBeUndefined();
  });

  test('onProgress: translates batch-local offsets to stream-absolute', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});

    // Simulates the engine emitting chunk progress while a batch is being
    // synthesized. The test wiring runs synchronously inside synthesize
    // so we can assert precisely when events fire.
    let engineEmit: ((event: any) => void) | null = null;
    const subscribeProgress = jest.fn(
      (cb: (event: any) => void): (() => void) => {
        engineEmit = cb;
        return () => {
          if (engineEmit === cb) engineEmit = null;
        };
      },
    );

    const stream = new SpeechStreamImpl({
      synthesize,
      stop,
      subscribeProgress,
      options: {targetChars: 300},
    });

    const events: any[] = [];
    stream.onProgress(e => events.push(e));

    // Batch 1: "First. " (starts at offset 0).
    stream.append('First. ');
    await flushMicrotasks();

    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(subscribeProgress).toHaveBeenCalledTimes(1);
    expect(engineEmit).not.toBeNull();

    // Simulate engine emitting a chunk event with batch-local offsets.
    engineEmit!({
      id: 1,
      chunkIndex: 0,
      totalChunks: 1,
      chunkText: 'First.',
      textRange: {start: 0, end: 6},
      progress: 0,
    });

    expect(events).toHaveLength(1);
    expect(events[0]).toEqual({
      chunkText: 'First.',
      streamRange: {start: 0, end: 6},
      chunkIndex: 0,
      batchIndex: 0,
    });

    // Resolve batch 1 and append below-target text. Nothing flushes until
    // underrun; batch 1 unsub runs when synth resolves.
    calls[0]!.resolve();
    await flushMicrotasks();
    expect(engineEmit).toBeNull();

    // Batch 2 comes from underrun. startOffset = total appended so far = 7.
    stream.append('Second done. ');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(2);
    expect(engineEmit).not.toBeNull();

    engineEmit!({
      id: 2,
      chunkIndex: 0,
      totalChunks: 1,
      chunkText: 'Second done.',
      textRange: {start: 0, end: 12},
      progress: 0,
    });

    expect(events).toHaveLength(2);
    expect(events[1]).toEqual({
      chunkText: 'Second done.',
      streamRange: {start: 7, end: 19},
      chunkIndex: 0,
      batchIndex: 1,
    });

    calls[1]!.resolve();
  });

  test('onProgress: returns unsubscribe; no events after unsubscribe', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});

    let engineEmit: ((event: any) => void) | null = null;
    const subscribeProgress = jest.fn(
      (cb: (event: any) => void): (() => void) => {
        engineEmit = cb;
        return () => {
          if (engineEmit === cb) engineEmit = null;
        };
      },
    );

    const stream = new SpeechStreamImpl({synthesize, stop, subscribeProgress});
    const events: any[] = [];
    const unsubscribe = stream.onProgress(e => events.push(e));

    stream.append('Hello. ');
    await flushMicrotasks();

    engineEmit!({
      id: 1,
      chunkIndex: 0,
      totalChunks: 1,
      chunkText: 'Hello.',
      textRange: {start: 0, end: 6},
      progress: 0,
    });
    expect(events).toHaveLength(1);

    unsubscribe();
    engineEmit!({
      id: 1,
      chunkIndex: 1,
      totalChunks: 2,
      chunkText: 'World.',
      textRange: {start: 0, end: 6},
      progress: 50,
    });
    expect(events).toHaveLength(1);

    calls[0]!.resolve();
  });

  test('onProgress: hot path skips subscribe when no listeners registered', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const subscribeProgress = jest.fn();

    const stream = new SpeechStreamImpl({synthesize, stop, subscribeProgress});

    stream.append('No listeners. ');
    await flushMicrotasks();
    expect(synthesize).toHaveBeenCalledTimes(1);
    expect(subscribeProgress).not.toHaveBeenCalled();

    calls[0]!.resolve();
  });

  test('onProgress: no events after finalize resolves', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    let engineEmit: ((event: any) => void) | null = null;
    const subscribeProgress = jest.fn(
      (cb: (event: any) => void): (() => void) => {
        engineEmit = cb;
        return () => {
          if (engineEmit === cb) engineEmit = null;
        };
      },
    );

    const stream = new SpeechStreamImpl({synthesize, stop, subscribeProgress});
    const events: any[] = [];
    stream.onProgress(e => events.push(e));

    stream.append('Hello. ');
    await flushMicrotasks();
    engineEmit!({
      id: 1,
      chunkIndex: 0,
      totalChunks: 1,
      chunkText: 'Hello.',
      textRange: {start: 0, end: 6},
      progress: 0,
    });
    expect(events).toHaveLength(1);

    calls[0]!.resolve();
    await expect(stream.finalize()).resolves.toBeUndefined();

    // After finalize, unsub has fired — the engineEmit reference is
    // stale (forwarder detached via the unsubscribe the stream returned).
    expect(engineEmit).toBeNull();
    expect(events).toHaveLength(1);
  });

  test('finalize rejects with synth error; onError callback receives it', async () => {
    const {synthesize, calls} = makeControllableSynth();
    const stop = jest.fn(async () => {});
    const onError = jest.fn();
    const stream = new SpeechStreamImpl({synthesize, stop, options: {onError}});

    stream.append('Boom. ');
    await flushMicrotasks();

    calls[0]!.reject(new Error('synth-failed'));
    await expect(stream.finalize()).rejects.toThrow('synth-failed');
    expect(onError).toHaveBeenCalledWith(
      expect.objectContaining({message: 'synth-failed'}),
    );
  });

  describe('maxBatchChars', () => {
    const sentence = 'The old tram climbs the hill. ';
    const start = (maxBatchChars?: number) => {
      const {synthesize, calls} = makeControllableSynth();
      const stream = new SpeechStreamImpl({
        synthesize,
        stop: jest.fn(async () => {}),
        maxBatchChars,
      });
      const texts = () => calls.map(c => c.text);
      const finishAll = async () => {
        for (let i = 0; i < calls.length; i++) {
          calls[i]!.resolve();
          await flushMicrotasks();
        }
      };
      return {stream, calls, texts, finishAll};
    };

    test('text that builds up behind a slow batch goes out in several', async () => {
      const {stream, calls, texts, finishAll} = start(3999);
      stream.append(sentence);
      // Queued behind the first batch; the rest stays in the buffer.
      stream.append(sentence.repeat(11));
      for (let i = 0; i < 200; i++) {
        stream.append(sentence);
      }
      await flushMicrotasks();
      expect(calls).toHaveLength(1);

      calls[0]!.resolve();
      await flushMicrotasks();
      // 133 sentences fit; the other 67 follow, then what comes later.
      stream.append('Later text. ');
      const fin = stream.finalize();
      await finishAll();
      await fin;
      expect(texts()).toEqual([
        sentence,
        sentence.repeat(11),
        sentence.repeat(133),
        sentence.repeat(67),
        'Later text. ',
      ]);
    });

    test('cancel() drops the pieces not started yet', async () => {
      const {stream, texts, finishAll} = start(50);
      stream.append(sentence.repeat(1) + 'word '.repeat(30));
      const fin = stream.finalize();
      await stream.cancel();
      await finishAll();
      await fin;
      expect(texts()).toEqual([sentence]);
    });

    test.each([undefined, 3999])(
      'normal batches do not depend on it (%s)',
      async maxBatchChars => {
        const {stream, texts, finishAll} = start(maxBatchChars);
        for (let i = 0; i < 25; i++) {
          stream.append(sentence);
        }
        stream.append('The end');
        const fin = stream.finalize();
        await finishAll();
        await fin;
        expect(texts()).toEqual([
          sentence,
          sentence.repeat(10),
          sentence.repeat(14) + 'The end',
        ]);
      },
    );
  });
});
