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
