/**
 * OS engine (#129): chunk progress and playback state for streams.
 * The native module is faked with a queue that speaks one utterance at a
 * time and emits onStart / onFinish / onStopped like the real modules.
 */
import type {ChunkProgressEvent} from '../types';

jest.mock('@dr.pogodin/react-native-fs', () => ({}), {virtual: true});

type Listener = (e: {id: number}) => void;
const mockListeners: Record<string, Set<Listener>> = {};
const mockQueue: {id: number; text: string}[] = [];
const mockLog: string[] = [];
let mockNextId = 1;
let mockSpeakError: Error | null = null;
// Set to emit the new utterance's onStart before speak() resolves.
let mockStartBeforeResolve = false;
// Set to resolve speak() without an id, like a native module without one.
let mockNoId = false;
// Set to reject a text over 4000 characters, as Android's native module does.
let mockLimit = false;
// Set to leave speak() waiting, like a hung engine, until `mockHung` rejects it.
let mockHang = false;
const mockHung: ((err: Error) => void)[] = [];
let mockSpeakCalls = 0;

jest.mock('../NativeSpeech', () => {
  const emitter = (name: string) => (cb: Listener) => {
    (mockListeners[name] ??= new Set()).add(cb);
    return {remove: () => mockListeners[name]!.delete(cb)};
  };
  const speak = jest.fn(async (text: string) => {
    mockSpeakCalls++;
    if (mockHang) {
      return new Promise<number>((_, reject) => mockHung.push(reject));
    }
    if (mockSpeakError) {
      throw mockSpeakError;
    }
    if (mockLimit && text.length > 4000) {
      throw new Error(
        'Text exceeds the maximum input length of 4000 characters',
      );
    }
    const id = mockNextId++;
    mockQueue.push({id, text});
    mockLog.push(`speak:${text.trim()}`);
    if (mockStartBeforeResolve && mockQueue.length === 1) {
      mockEmit('onStart', id);
    }
    return mockNoId ? undefined : id;
  });
  const store: Record<string, unknown> = {
    speak,
    speakWithOptions: speak,
    stop: jest.fn(async () => {
      mockLog.push('stop');
      const current = mockQueue[0];
      mockQueue.length = 0;
      if (current) {
        mockEmit('onStopped', current.id);
      }
    }),
    onStart: emitter('onStart'),
    onFinish: emitter('onFinish'),
    onStopped: emitter('onStopped'),
    onError: emitter('onError'),
  };
  return {
    __esModule: true,
    default: new Proxy(
      {},
      {
        get: (_t, prop: string) => {
          if (prop === 'getConstants') return () => ({maxInputLength: 4000});
          if (!store[prop]) store[prop] = jest.fn(async () => false);
          return store[prop];
        },
      },
    ),
  };
});

function mockEmit(name: string, id: number) {
  for (const cb of [...(mockListeners[name] ?? [])]) {
    cb({id});
  }
}

import Speech from '../Speech';

const tick = (ms = 5) => new Promise(r => setTimeout(r, ms));

/** The native head utterance starts playing. */
function startHead(): {id: number; text: string} {
  const head = mockQueue[0]!;
  mockEmit('onStart', head.id);
  return head;
}
/** The native head utterance finishes; the next one is now the head. */
function finishHead() {
  const head = mockQueue.shift()!;
  mockEmit('onFinish', head.id);
}

const progress: ChunkProgressEvent[] = [];
let unsub: () => void;

beforeAll(async () => {
  await Speech.initialize({engine: 'os-native' as any});
});

beforeEach(async () => {
  await Speech.stop();
  mockQueue.length = 0;
  mockLog.length = 0;
  mockSpeakError = null;
  mockStartBeforeResolve = false;
  mockNoId = false;
  mockLimit = false;
  mockHang = false;
  mockHung.length = 0;
  mockSpeakCalls = 0;
  progress.length = 0;
  unsub = Speech.onChunkProgress(e => progress.push(e));
  jest.spyOn(console, 'log').mockImplementation(() => {});
  jest.spyOn(console, 'info').mockImplementation(() => {});
  jest.spyOn(console, 'warn').mockImplementation(() => {});
});

afterEach(() => {
  unsub();
});

describe('OS engine stream: progress and playback state', () => {
  test('chunk progress fires when each utterance starts, not when it is queued', async () => {
    const stream = Speech.createSpeechStream();
    const streamEvents: string[] = [];
    stream.onProgress(e =>
      streamEvents.push(
        `${e.batchIndex}:${e.streamRange.start}-${e.streamRange.end}`,
      ),
    );
    stream.append('Alpha one. Bravo two. ');
    await tick();
    // Dispatch is unchanged: both sentences are queued natively at once.
    expect(mockQueue.length).toBe(2);
    expect(progress).toHaveLength(0);

    const first = startHead();
    expect(progress.map(e => e.chunkText.trim())).toEqual(['Alpha one.']);
    expect(progress[0]!.id).toBe(first.id);
    finishHead();
    await tick();
    startHead();
    expect(progress.map(e => e.chunkText.trim())).toEqual([
      'Alpha one.',
      'Bravo two.',
    ]);
    expect(streamEvents).toEqual(['0:0-11', '1:11-22']);
    finishHead();
    await stream.finalize();
  });

  test('finalize() resolves only after the last utterance finishes', async () => {
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. Bravo two. Charlie three.');
    let done = false;
    const fin = stream.finalize().then(() => {
      done = true;
    });
    let played = 0;
    for (let i = 0; i < 10 && !done; i++) {
      await tick();
      if (mockQueue.length) {
        startHead();
        await tick();
        expect(done).toBe(false);
        finishHead();
        played++;
      }
    }
    await fin;
    expect(played).toBeGreaterThanOrEqual(2);
    expect(done).toBe(true);
    expect(mockLog.filter(l => l.startsWith('speak:')).join(' ')).toContain(
      'Charlie three.',
    );
  });

  test('cancel() while an utterance plays: native stop, no progress afterwards, finalize settles', async () => {
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. Bravo two. ');
    await tick();
    startHead();
    const fin = stream.finalize();
    const before = progress.length;
    const spoken = mockLog.filter(l => l.startsWith('speak:')).length;
    await stream.cancel();
    await fin;
    expect(mockLog).toContain('stop');
    // A late start of a stopped utterance must not surface.
    mockEmit('onStart', 999);
    await tick(20);
    expect(progress.length).toBe(before);
    expect(mockLog.filter(l => l.startsWith('speak:')).length).toBe(spoken);
  });

  test('Speech.stop() mid-stream ends the stream: buffered text is not spoken later', async () => {
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. Bravo');
    await tick();
    startHead();
    await Speech.stop();
    stream.append(' two. Charlie three.');
    await stream.finalize();
    await tick(20);
    expect(mockLog.filter(l => l.startsWith('speak:'))).toEqual([
      'speak:Alpha one.',
    ]);
  });

  test('a stale onStopped after stop does not settle the next utterance', async () => {
    const a = Speech.createSpeechStream();
    a.append('Alpha one. ');
    await tick();
    const stale = startHead();
    const b = Speech.createSpeechStream();
    b.append('Bravo two. ');
    await tick();
    let bDone = false;
    const bFin = b.finalize().then(() => {
      bDone = true;
    });
    mockEmit('onStopped', stale.id);
    await tick(20);
    expect(bDone).toBe(false);
    startHead();
    finishHead();
    await bFin;
    expect(progress.map(e => e.chunkText.trim())).toEqual([
      'Alpha one.',
      'Bravo two.',
    ]);
  });

  test('a native speak error rejects finalize() instead of hanging', async () => {
    mockSpeakError = new Error('boom');
    const onError = jest.fn();
    const stream = Speech.createSpeechStream(undefined, {onError});
    stream.append('Alpha one. ');
    await expect(stream.finalize()).rejects.toThrow('boom');
    expect(onError).toHaveBeenCalled();
  });

  test('a native onError ends that utterance and the stream goes on', async () => {
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. Bravo two. ');
    const fin = stream.finalize();
    await tick();
    const head = startHead();
    mockQueue.shift();
    mockEmit('onError', head.id);
    await tick();
    startHead();
    finishHead();
    await fin;
    expect(mockLog.filter(l => l.startsWith('speak:'))).toEqual([
      'speak:Alpha one.',
      'speak:Bravo two.',
    ]);
  });
});

describe('OS engine stream: the system engine did not start', () => {
  const nativeError = (message: string) =>
    Object.assign(new Error(message), {code: 'speech_error'});
  const startFailure = nativeError('Failed to initialize TTS engine');
  const spoken = () => mockLog.filter(l => l.startsWith('speak:'));

  /** Rejects the native speak() in progress, as after its 27 s. */
  const failSpeak = async (error: Error) => {
    mockHung.shift()?.(error);
    await tick();
  };

  /** `text` in flight on a hung engine, then failed. */
  const deadStream = async (text: string) => {
    mockHang = true;
    const stream = Speech.createSpeechStream();
    stream.append(text);
    await tick();
    await failSpeak(startFailure);
    return stream;
  };

  test('2 batches, finalized at once: finalize() rejects after the first failure', async () => {
    mockHang = true;
    const onError = jest.fn();
    const stream = Speech.createSpeechStream(undefined, {onError});
    stream.append('Alpha one. Bravo two.');
    const settled = jest.fn();
    stream.finalize().then(
      () => settled('resolved'),
      e => settled(e),
    );
    await tick();
    await failSpeak(startFailure);
    expect(settled.mock.calls).toEqual([[startFailure]]);
    expect(onError.mock.calls).toEqual([[startFailure]]);
    expect(mockSpeakCalls).toBe(1);
    await expect(stream.finalize()).resolves.toBeUndefined();
  });

  test('5 batches as text arrives: one native speak(), one onError, later append() ignored', async () => {
    mockHang = true;
    const onError = jest.fn();
    const stream = Speech.createSpeechStream(undefined, {
      onError,
      targetChars: 1,
    });
    // One batch in flight, one queued, one buffered; two more come later.
    stream.append('Alpha one. ');
    stream.append('Bravo two. ');
    stream.append('Charlie three. ');
    await tick();
    for (const late of ['Delta four. ', 'Echo five. ', '', '', '']) {
      await failSpeak(startFailure);
      stream.append(late);
      await tick();
    }
    await expect(stream.finalize()).rejects.toBe(startFailure);
    expect(onError.mock.calls).toEqual([[startFailure]]);
    expect(mockSpeakCalls).toBe(1);
  });

  test('append() and finalize() called from onError', async () => {
    mockHang = true;
    let fin: Promise<unknown> | undefined;
    const stream = Speech.createSpeechStream(undefined, {
      onError: () => {
        stream.append('Bravo two. ');
        fin ??= stream.finalize().catch(e => e);
      },
    });
    stream.append('Alpha one. ');
    await tick();
    await failSpeak(startFailure);
    expect(mockSpeakCalls).toBe(1);
    await expect(fin).resolves.toBe(startFailure);
  });

  test('another speech_error skips its batch; the next one plays', async () => {
    mockHang = true;
    const onError = jest.fn();
    const stream = Speech.createSpeechStream(undefined, {onError});
    stream.append('Alpha one. Bravo two. ');
    const fin = stream.finalize().catch(e => e);
    await tick();
    mockHang = false;
    const tooLong = nativeError(
      'Text exceeds the maximum input length of 4000 characters',
    );
    await failSpeak(tooLong);
    expect(spoken()).toEqual(['speak:Bravo two.']);
    startHead();
    finishHead();
    expect(await fin).toBe(tooLong);
    expect(onError.mock.calls).toEqual([[tooLong]]);
  });

  test('finalize() rejects with the start failure, not an earlier error', async () => {
    mockHang = true;
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. Bravo two. ');
    const fin = stream.finalize().catch(e => e);
    await tick();
    await failSpeak(nativeError('boom'));
    await failSpeak(startFailure);
    expect(await fin).toBe(startFailure);
  });

  test('a batch already queued ends with onStopped, then finalize() rejects', async () => {
    const stream = Speech.createSpeechStream(undefined, {targetChars: 1});
    stream.append('Alpha one. ');
    await tick();
    mockHang = true;
    stream.append('Bravo two. ');
    const fin = stream.finalize().catch(e => e);
    await tick();
    // Android ends every queued utterance before it rejects the waiting calls.
    mockEmit('onStopped', mockQueue.shift()!.id);
    await failSpeak(startFailure);
    expect(await fin).toBe(startFailure);
  });

  test('cancel() from onError: finalize() still rejects, once', async () => {
    mockHang = true;
    const onError = jest.fn(() => {
      stream.cancel();
    });
    const stream = Speech.createSpeechStream(undefined, {onError});
    stream.append('Alpha one. Bravo two. ');
    const fin = stream.finalize().catch(e => e);
    await tick();
    await failSpeak(startFailure);
    expect(await fin).toBe(startFailure);
    expect(onError).toHaveBeenCalledTimes(1);
    expect(mockSpeakCalls).toBe(1);
  });

  test('cancel() of the ended stream does not stop a later speak()', async () => {
    const stream = await deadStream('Alpha one. ');
    mockHang = false;
    await Speech.speak('Bravo two.');
    mockLog.length = 0;
    await stream.cancel();
    expect(mockLog).toEqual([]);
    startHead();
    finishHead();
  });

  test('Speech.stop() after the failure is harmless and a new stream plays', async () => {
    const dead = await deadStream('Alpha one. ');
    mockHang = false;
    await Speech.stop();
    const stream = Speech.createSpeechStream();
    stream.append('Bravo two. ');
    dead.append('Charlie three. ');
    const fin = stream.finalize();
    await tick();
    expect(spoken()).toEqual(['speak:Bravo two.']);
    startHead();
    finishHead();
    await fin;
  });
});

describe('OS engine stream: batches and the native input limit', () => {
  // The service of Android 8 and 9 refuses a text of 4000 characters too.
  const MAX = 3999;
  const sentences = (count: number) =>
    Array.from(
      {length: count},
      (_, i) => `Sentence number ${i} talks about the harbour and the trams. `,
    ).join('');

  /** Feeds `parts`, finalizes and plays everything; the texts in play order. */
  const play = async (parts: string[]) => {
    const stream = Speech.createSpeechStream();
    const events: [number, number, number, string][] = [];
    stream.onProgress(e =>
      events.push([
        e.batchIndex,
        e.streamRange.start,
        e.streamRange.end,
        e.chunkText,
      ]),
    );
    for (const part of parts) {
      stream.append(part);
      await tick(1);
    }
    let settled: unknown;
    const fin = stream.finalize().then(
      () => (settled = 'resolved'),
      e => (settled = e),
    );
    const texts: string[] = [];
    while (settled === undefined) {
      if (mockQueue.length > 0) {
        texts.push(startHead().text);
        finishHead();
      }
      await tick(1);
    }
    await fin;
    return {texts, events, settled};
  };

  /** Every character is spoken once, in order, and each range points at its text. */
  const expectAllSpoken = (
    {texts, events, settled}: Awaited<ReturnType<typeof play>>,
    input: string,
  ) => {
    expect(settled).toBe('resolved');
    expect(texts.join('')).toBe(input);
    expect(Math.max(...texts.map(t => t.length))).toBeLessThanOrEqual(MAX);
    expect(events.map(e => e[0])).toEqual(texts.map((_, i) => i));
    for (const [, start, end, text] of events) {
      expect(input.slice(start, end)).toBe(text);
    }
  };

  beforeEach(() => {
    mockLimit = true;
  });

  test('6,000+ characters appended at once: cut at sentence ends', async () => {
    const input = sentences(120) + 'And this tail has no end';
    expect(input.length).toBeGreaterThan(6000);
    const played = await play([input]);
    expectAllSpoken(played, input);
    for (const text of played.texts.slice(0, -1)) {
      expect(text).toMatch(/trams\. $/);
    }
  });

  test('a single 5,000-character sentence: cut between words', async () => {
    const input = 'harbour '.repeat(625).trim() + '.';
    const played = await play([input]);
    expectAllSpoken(played, input);
    expect(played.texts).toHaveLength(2);
    expect(played.texts[0]).toMatch(/harbour $/);
  });

  test('a long first sentence is cut too, and the stream goes on', async () => {
    const input = 'harbour '.repeat(625).trim() + '. Bravo two. Charlie.';
    expectAllSpoken(await play([input]), input);
  });

  test('no space at all: hard cut that keeps surrogate pairs whole', async () => {
    const input = 'x' + '😀'.repeat(4500);
    const played = await play([input]);
    expectAllSpoken(played, input);
    for (const text of played.texts) {
      expect(text).not.toMatch(/^[\uDC00-\uDFFF]|[\uD800-\uDBFF]$/);
    }
  });

  test('Chinese text without spaces is cut after its full stops', async () => {
    const input = '今天天气很好我们去海边散步。'.repeat(600);
    const played = await play([input]);
    expectAllSpoken(played, input);
    for (const text of played.texts) {
      expect(text).toMatch(/。$/);
    }
  });

  test('a batch of exactly the limit stays whole; one more is cut', async () => {
    const words = 'ab '.repeat(1332);
    const at = words + 'abc';
    expect(at).toHaveLength(MAX);
    expect((await play([at])).texts).toEqual([at]);
    expect((await play([at + 'd'])).texts).toEqual([words, 'abcd']);
  });

  test('a run of 4,000+ spaces is not sent on its own', async () => {
    const input = 'Alpha' + ' '.repeat(9000) + 'bravo.';
    const {texts, settled} = await play([input]);
    expect(settled).toBe('resolved');
    expect(texts.map(t => t.trim())).toEqual(['Alpha', 'bravo.']);
  });

  test('without a native limit (iOS) nothing is cut', async () => {
    mockLimit = false;
    const limit = Speech.maxInputLength;
    (Speech as any).maxInputLength = Number.MAX_VALUE;
    try {
      const input = 'harbour '.repeat(2000);
      expect((await play([input])).texts).toEqual([input]);
    } finally {
      (Speech as any).maxInputLength = limit;
    }
  });

  test('typical LLM replies: the same batches as before the limit', async () => {
    const tokens = (reply: string) => reply.match(/\s*\S+|\s+$/g)!;
    const paragraph =
      'Sure! Here is a short plan. First, boil 3.5 litres of water; then add the pasta. Dr. Smith says it takes 9 min.\n\nEnjoy';
    const list =
      'Three ideas:\n\n- Walk by the sea\n- Read a book. Slowly.\n- Call a friend\n\nWhich one do you like?';
    const cjk = '你好！今天天气很好。我们去散步吧，好吗？好的';
    expect((await play(tokens(paragraph))).texts).toEqual([
      'Sure! ',
      'Here is a short plan. ',
      'First, boil 3.5 litres of water; then add the pasta. ',
      'Dr. ',
      'Smith says it takes 9 min.\n\n',
      'Enjoy',
    ]);
    expect((await play(tokens(list))).texts).toEqual([
      'Three ideas:\n\n- Walk by the sea\n- Read a book. ',
      'Slowly.\n',
      '- Call a friend\n\nWhich one do you like?',
    ]);
    expect((await play([...cjk])).texts).toEqual([
      '你好！',
      '今天天气很好。',
      '我们去散步吧，好吗？',
      '好的',
    ]);
    expect((await play([paragraph])).texts).toEqual([
      'Sure! ',
      'Here is a short plan. First, boil 3.5 litres of water; then add the pasta. Dr. Smith says it takes 9 min.\n\n',
      'Enjoy',
    ]);
  });
});

describe('OS engine: event edge cases', () => {
  test('a repeated onStart (Android resume) is not taken as the next utterance', async () => {
    await Speech.speak('Alpha one.');
    await Speech.speak('Bravo two.');
    const a = startHead();
    mockEmit('onStart', a.id);
    expect(progress.map(e => e.chunkText)).toEqual(['Alpha one.']);
    finishHead();
    startHead();
    expect(progress.map(e => e.chunkText)).toEqual([
      'Alpha one.',
      'Bravo two.',
    ]);
    finishHead();
  });

  test('speak() during a stream replaces it; the new utterance keeps its progress', async () => {
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. ');
    await tick();
    startHead();
    const fin = stream.finalize();
    await Speech.speak('Bravo two.');
    await fin;
    expect(mockLog.slice(mockLog.indexOf('speak:Alpha one.') + 1)).toEqual([
      'stop',
      'speak:Bravo two.',
    ]);
    startHead();
    expect(progress.map(e => e.chunkText.trim())).toEqual([
      'Alpha one.',
      'Bravo two.',
    ]);
    finishHead();
  });
});

describe('OS engine: events matched by the id speak() resolves with', () => {
  test('an utterance that errors before it starts does not shift the next one', async () => {
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. Bravo two. ');
    const fin = stream.finalize();
    await tick();
    const a = mockQueue.shift()!;
    mockEmit('onError', a.id);
    startHead();
    expect(progress.map(e => e.chunkText.trim())).toEqual(['Bravo two.']);
    finishHead();
    await fin;
  });

  test('a late onStart from before stop() is not taken for the next utterance', async () => {
    await Speech.speak('Alpha one.');
    await Speech.speak('Bravo two.');
    startHead();
    finishHead();
    const b = mockQueue[0]!;
    const stream = Speech.createSpeechStream(); // stops natively
    stream.append('Charlie three. ');
    await tick();
    let done = false;
    const fin = stream.finalize().then(() => {
      done = true;
    });
    mockEmit('onStart', b.id);
    mockEmit('onStopped', b.id);
    await tick(20);
    expect(done).toBe(false);
    expect(progress.map(e => e.chunkText.trim())).toEqual(['Alpha one.']);
    startHead();
    finishHead();
    await fin;
    expect(progress.map(e => e.chunkText.trim())).toEqual([
      'Alpha one.',
      'Charlie three.',
    ]);
  });

  test('an onStart that arrives before speak() resolves still counts', async () => {
    mockStartBeforeResolve = true;
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. ');
    const fin = stream.finalize();
    await tick();
    expect(progress.map(e => e.chunkText.trim())).toEqual(['Alpha one.']);
    finishHead();
    await fin;
  });

  test('a native module without ids: finalize() does not wait for audio', async () => {
    mockNoId = true;
    const stream = Speech.createSpeechStream();
    stream.append('Alpha one. ');
    await stream.finalize();
    expect(progress).toHaveLength(0);
  });
});

describe('Add-on engine without synthesizeStream: stream unchanged', () => {
  test('Speech.stop() does not end its stream; batches resolve as the engine does', async () => {
    const said: string[] = [];
    Speech.registerEngine({
      name: 'tier1-addon',
      initialize: async () => {},
      isReady: async () => true,
      synthesize: async (text: any) => {
        said.push(String(text).trim());
      },
      getAvailableVoices: async () => [],
      stop: async () => {},
      destroy: async () => {},
      release: async () => ({success: true, partialRelease: false, errors: []}),
    } as any);
    await Speech.initialize({engine: 'tier1-addon'} as any);
    try {
      const stream = Speech.createSpeechStream();
      stream.append('Alpha one. ');
      await tick();
      await Speech.stop();
      stream.append('Bravo two. ');
      await stream.finalize();
      expect(said).toEqual(['Alpha one.', 'Bravo two.']);
    } finally {
      await Speech.initialize({engine: 'os-native' as any});
    }
  });
});

describe('OS engine speak(): unchanged, plus progress', () => {
  test('speak() resolves on dispatch and queues; progress fires at each start', async () => {
    await Speech.speak('Alpha one.');
    await Speech.speak('Bravo two.');
    expect(mockLog.filter(l => l.startsWith('speak:'))).toEqual([
      'speak:Alpha one.',
      'speak:Bravo two.',
    ]);
    expect(mockQueue).toHaveLength(2);
    expect(progress).toHaveLength(0);
    startHead();
    finishHead();
    startHead();
    expect(
      progress.map(e => [e.chunkText, e.chunkIndex, e.totalChunks]),
    ).toEqual([
      ['Alpha one.', 0, 1],
      ['Bravo two.', 0, 1],
    ]);
    finishHead();
  });
});
