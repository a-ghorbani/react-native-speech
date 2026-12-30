/**
 * SpeechStream — incremental text input for TTS.
 *
 * Consumers (e.g. apps playing LLM token streams through TTS) call
 * `append()` as tokens arrive and `finalize()` when the source closes.
 * The stream decides when to flush batches to the underlying synth so
 * that the audio sounds like one continuous utterance instead of a
 * series of per-sentence speaks.
 *
 * ## Batching policy
 *
 * The state machine is engine-agnostic — it sits above `Speech.speak()`
 * and simply controls how much text each `speak()` sees. Each flushed
 * batch still goes through the per-engine chunker + pipelined synth
 * internally, so sentences share prosody within a batch natively.
 *
 * - **First batch**: flushed as soon as the buffer contains a single
 *   complete sentence. Minimises time-to-first-audio.
 * - **Subsequent batches**: held back until one of:
 *     (a) buffer size crosses `targetChars`, OR
 *     (b) the prior batch finishes with text still buffered (underrun),
 *     (c) `finalize()` is called.
 *
 * A flush longer than `maxBatchChars` goes out as several batches.
 *
 * Batches are serialised — at most one batch is in flight and at most
 * one flush is pre-queued. The `synthesize` and `stop` hooks are injected so
 * the class has no compile-time dependency on Speech / engines (which
 * keeps it trivially unit-testable).
 */

import type {
  ChunkProgressCallback,
  ChunkProgressEvent,
  EngineStreamHandle,
  SpeechStream as ISpeechStream,
  SpeechStreamOptions,
  StreamProgressEvent,
} from '../types';
import {isEngineStartFailure} from '../utils/engineStartFailure';
import {
  SENTENCE_END_RE,
  lastSentenceEnd,
  lastWordEnd,
} from '../utils/firstClause';
import {createComponentLogger} from '../utils/logger';

const log = createComponentLogger('SpeechStream', 'Api');

const DEFAULT_TARGET_CHARS = 300;

export interface SpeechStreamConfig {
  /** Maps a text batch to a promise that resolves when its audio has finished playing. */
  synthesize: (text: string) => Promise<void>;
  /** Aborts any in-flight synth/playback. Called from `cancel()`. */
  stop: () => Promise<void>;
  /**
   * Optional hook for the stream to subscribe to the underlying
   * engine's per-chunk progress events for the duration of a single
   * `synthesize()` call. The returned function unsubscribes.
   *
   * When present, the stream wires each batch's chunk events to its
   * own `onProgress` listeners with translated (stream-absolute)
   * offsets. Omit for engines/environments without chunk progress.
   */
  subscribeProgress?: (cb: ChunkProgressCallback) => () => void;
  /**
   * When provided, the stream uses Tier 3 pass-through mode: text is
   * forwarded directly to the engine's streaming session instead of
   * going through the adaptive batcher. This eliminates cross-batch
   * gaps because the engine's synth+play loop never resets.
   *
   * Falls back to the adaptive batcher (Tier 1) when absent — used
   * by the OS engine and any engine that doesn't support streaming.
   */
  engineStreamFactory?: (options?: SpeechStreamOptions) => EngineStreamHandle;
  /**
   * Used instead of `synthesize` by engines that queue a batch natively and
   * play it later (the OS engine). Resolves once the batch is queued, with
   * `ended` for when its audio ends; `onStart` is called when its audio
   * starts. `finalize()` then also waits for every batch's audio to end.
   */
  queueBatch?: (
    text: string,
    onStart: ChunkProgressCallback,
  ) => Promise<{ended: Promise<void>}>;
  /** Longest text one batch may hold; no limit when absent. */
  maxBatchChars?: number;
  /** User-supplied options — only `targetChars` and `onError` are read here. */
  options?: SpeechStreamOptions;
}

type FlushReason = 'first-sentence' | 'target-chars' | 'underrun' | 'finalize';

/**
 * A batch queued for synthesis. `startOffset` is the absolute position
 * (in the consumer's accumulated `append()` input) where `text` begins
 * — used to translate chunk progress events into stream-relative
 * offsets for `onProgress` listeners.
 */
interface QueuedBatch {
  text: string;
  startOffset: number;
  batchIndex: number;
}

export class SpeechStreamImpl implements ISpeechStream {
  // ── Tier 3 pass-through state (when engine supports streaming) ───
  private readonly engineStream: EngineStreamHandle | null = null;

  // ── Tier 1 adaptive-batcher state (fallback for OS engine) ───────
  private buffer = '';
  private queue: QueuedBatch[] = [];
  private inflight: Promise<void> | null = null;
  // `ended` of every batch handed to `queueBatch`.
  private playing: Promise<void>[] = [];

  private firstFlushDone = false;
  private finalized = false;
  private cancelled = false;
  // The system engine did not start: the stream has ended.
  private engineFailed = false;
  private firstError: Error | null = null;

  private drainResolvers: Array<() => void> = [];

  // Diagnostic state — used only for logging, not for control flow.
  private readonly streamStartTs: number = Date.now();
  private batchCount = 0;
  private lastBatchEndTs: number | null = null;
  private totalAppendedChars = 0;

  private progressListeners: Array<(event: StreamProgressEvent) => void> = [];
  private progressUnsub: (() => void) | null = null;

  private readonly targetChars: number;
  private readonly maxBatchChars: number;
  private readonly synthesize: (text: string) => Promise<void>;
  private readonly queueBatch?: SpeechStreamConfig['queueBatch'];
  private readonly stopFn: () => Promise<void>;
  private readonly subscribeProgress?: (
    cb: ChunkProgressCallback,
  ) => () => void;
  private readonly onError?: (err: Error) => void;

  constructor(config: SpeechStreamConfig) {
    this.synthesize = config.synthesize;
    this.queueBatch = config.queueBatch;
    this.stopFn = config.stop;
    this.subscribeProgress = config.subscribeProgress;
    this.targetChars = Math.max(
      1,
      config.options?.targetChars ?? DEFAULT_TARGET_CHARS,
    );
    this.maxBatchChars = config.maxBatchChars ?? Infinity;
    this.onError = config.options?.onError;

    if (config.engineStreamFactory) {
      log.info('stream created: Tier 3 pass-through, t+0ms');
      this.engineStream = config.engineStreamFactory(config.options);
    } else {
      log.info(
        `stream created: Tier 1 batcher, targetChars=${this.targetChars}, t+0ms`,
      );
    }
  }

  onProgress(cb: (event: StreamProgressEvent) => void): () => void {
    this.progressListeners.push(cb);

    // In Tier 3 mode, subscribe once to engine's chunk progress events
    // and translate to StreamProgressEvent. The engine stream emits
    // absolute offsets from StreamingChunker, so batchStartOffset = 0.
    if (this.engineStream && !this.progressUnsub && this.subscribeProgress) {
      this.progressUnsub = this.subscribeProgress(event => {
        const streamEvent: StreamProgressEvent = {
          chunkText: event.chunkText,
          streamRange: {
            start: event.textRange.start,
            end: event.textRange.end,
          },
          chunkIndex: event.chunkIndex,
          batchIndex: 0,
        };
        for (const listener of this.progressListeners) {
          try {
            listener(streamEvent);
          } catch (listenerErr) {
            log.warn('stream onProgress listener threw:', listenerErr);
          }
        }
      });
    }

    return () => {
      const idx = this.progressListeners.indexOf(cb);
      if (idx >= 0) {
        this.progressListeners.splice(idx, 1);
      }
      if (this.progressListeners.length === 0 && this.progressUnsub) {
        this.progressUnsub();
        this.progressUnsub = null;
      }
    };
  }

  append(text: string): void {
    if (this.finalized || this.cancelled) {
      return;
    }
    if (!text) {
      return;
    }
    if (this.engineFailed) {
      log.debug(`append ignored: engine did not start, +${text.length}`);
      return;
    }

    if (this.engineStream) {
      this.engineStream.append(text);
      return;
    }

    this.buffer += text;
    this.totalAppendedChars += text.length;
    log.debug(
      `append: +${text.length}, buffer=${this.buffer.length}, t+${this.rel()}ms`,
    );
    this.tryFlush();
  }

  /** Milliseconds since stream was created — compact origin for log lines. */
  private rel(): number {
    return Date.now() - this.streamStartTs;
  }

  async finalize(): Promise<void> {
    if (this.cancelled || this.finalized) {
      if (!this.engineStream) {
        return this.waitForDrain();
      }
      return;
    }
    this.finalized = true;

    if (this.engineStream) {
      try {
        await this.engineStream.finalize();
      } catch (err) {
        if (this.onError) {
          const error = err instanceof Error ? err : new Error(String(err));
          this.onError(error);
        }
        throw err;
      } finally {
        this.cleanupProgressSub();
      }
      return;
    }

    log.info(
      `finalize: tailBuffer=${this.buffer.length}, totalAppended=${this.totalAppendedChars}, t+${this.rel()}ms`,
    );
    this.tryFlush();
    await this.waitForDrain();
    await Promise.all(this.playing);
    log.info(`drained: batches=${this.batchCount}, elapsed=${this.rel()}ms`);
    if (this.firstError) {
      throw this.firstError;
    }
  }

  async cancel(): Promise<void> {
    if (this.cancelled) {
      return;
    }
    this.cancelled = true;

    if (this.engineStream) {
      this.cleanupProgressSub();
      try {
        await this.engineStream.cancel();
      } catch (err) {
        log.warn('Engine stream cancel failed:', err);
      }
      return;
    }

    this.buffer = '';
    this.queue = [];

    const resolvers = this.drainResolvers;
    this.drainResolvers = [];
    resolvers.forEach(r => r());

    try {
      await this.stopFn();
    } catch (err) {
      log.warn('Stop failed during cancel:', err);
    }
  }

  private cleanupProgressSub(): void {
    if (this.progressUnsub) {
      this.progressUnsub();
      this.progressUnsub = null;
    }
  }

  /**
   * Decide whether to move text from the buffer to the batch queue.
   * Safe to call at any time; it's idempotent when nothing can flush.
   */
  private tryFlush(): void {
    if (this.cancelled) {
      return;
    }
    // Never queue more than one flush ahead — keeps memory bounded and
    // preserves the underrun signal (inflight === null && queue empty).
    if (this.queue.length > 0) {
      return;
    }

    if (this.finalized) {
      if (this.buffer.length === 0) {
        return;
      }
      const startOffset = this.totalAppendedChars - this.buffer.length;
      const tail = this.buffer;
      this.buffer = '';
      this.enqueueBatch(tail, startOffset, 'finalize');
      return;
    }

    if (!this.firstFlushDone) {
      const split = extractFirstSentence(this.buffer);
      if (split) {
        const startOffset = this.totalAppendedChars - this.buffer.length;
        this.firstFlushDone = true;
        this.buffer = split.tail;
        this.enqueueBatch(split.head, startOffset, 'first-sentence');
      }
      return;
    }

    // Subsequent-flush policy: wait for size threshold OR underrun.
    const sizeThresholdHit = this.buffer.length >= this.targetChars;
    const underrun = this.inflight === null;
    if (!sizeThresholdHit && !underrun) {
      return;
    }

    const split = extractAllCompleteSentences(this.buffer);
    if (split) {
      const startOffset = this.totalAppendedChars - this.buffer.length;
      this.buffer = split.tail;
      this.enqueueBatch(
        split.head,
        startOffset,
        sizeThresholdHit ? 'target-chars' : 'underrun',
      );
    }
  }

  private enqueueBatch(
    text: string,
    startOffset: number,
    reason: FlushReason,
  ): void {
    const trimmed = text.trim();
    if (trimmed.length === 0) {
      return;
    }
    log.info(
      `flush[${reason}]: ${text.length} chars, buffer_after=${this.buffer.length}, t+${this.rel()}ms`,
    );
    for (const piece of splitToFit(text, this.maxBatchChars)) {
      if (piece.trim().length > 0) {
        this.queue.push({
          text: piece,
          startOffset,
          batchIndex: this.batchCount + this.queue.length,
        });
      }
      startOffset += piece.length;
    }
    this.pump();
  }

  /**
   * Advance the batch queue. At most one batch runs at a time. When a
   * batch finishes we re-check `tryFlush()` so the underrun guard (b)
   * can pick up buffered text that was waiting for the prior batch.
   */
  private pump(): void {
    if (this.cancelled) {
      this.maybeResolveDrain();
      return;
    }
    if (this.inflight) {
      return;
    }
    if (this.queue.length === 0) {
      this.maybeResolveDrain();
      return;
    }
    const batch = this.queue.shift() as QueuedBatch;
    this.batchCount += 1;
    const batchId = this.batchCount;
    const batchStartTs = Date.now();
    // Gap since the previous batch's audio finished playing. This is the
    // unhidden dead-air between batches — if it's large, it's the
    // first-chunk synth time of this batch (confirm with engine's
    // "Chunk done: inference=Xms" log below).
    const gapFromPrev =
      this.lastBatchEndTs !== null ? batchStartTs - this.lastBatchEndTs : null;
    log.info(
      `batch#${batchId} START: ${batch.text.length} chars` +
        (gapFromPrev !== null ? `, gap_since_prev_end=${gapFromPrev}ms` : '') +
        `, preview="${previewText(batch.text)}", t+${this.rel()}ms`,
    );

    const queueBatch = this.queueBatch;
    const unsubscribeProgress = queueBatch
      ? null
      : this.installProgressForwarder(batch);
    const run = queueBatch
      ? queueBatch(batch.text, event =>
          this.forwardProgress(batch, event),
        ).then(({ended}) => {
          this.playing.push(ended);
        })
      : this.synthesize(batch.text);

    this.inflight = run
      .catch(err => {
        const error = err instanceof Error ? err : new Error(String(err));
        if (isEngineStartFailure(error)) {
          // Each further batch would wait for the engine's timeout again.
          this.engineFailed = true;
          this.firstError = error;
          this.buffer = '';
          this.queue = [];
        } else if (!this.firstError) {
          this.firstError = error;
        }
        if (this.onError) {
          try {
            this.onError(error);
          } catch (cbErr) {
            log.warn('onError callback threw:', cbErr);
          }
        }
      })
      .then(() => {
        if (unsubscribeProgress) {
          try {
            unsubscribeProgress();
          } catch (e) {
            log.warn('unsubscribeProgress threw:', e);
          }
        }
        const endTs = Date.now();
        this.lastBatchEndTs = endTs;
        log.info(
          `batch#${batchId} DONE: synth+play=${endTs - batchStartTs}ms, t+${this.rel()}ms`,
        );
        this.inflight = null;
        this.pump();
        this.tryFlush();
      });
  }

  /**
   * Subscribe to the underlying engine's per-chunk progress events for
   * the duration of a single batch, translating each event's batch-local
   * textRange into a stream-absolute range before fanning it out to
   * `onProgress` listeners.
   *
   * Returns null (no-op) if the stream has no listeners, no injected
   * subscribe hook, or subscription fails — so the hot path pays nothing
   * when progress isn't being observed.
   */
  private installProgressForwarder(batch: QueuedBatch): (() => void) | null {
    if (!this.subscribeProgress || this.progressListeners.length === 0) {
      return null;
    }
    try {
      return this.subscribeProgress(event =>
        this.forwardProgress(batch, event),
      );
    } catch (err) {
      log.warn('subscribeProgress threw, progress events disabled:', err);
      return null;
    }
  }

  /** Fan a batch's chunk event out to `onProgress` listeners, with stream-absolute offsets. */
  private forwardProgress(batch: QueuedBatch, event: ChunkProgressEvent): void {
    const streamEvent: StreamProgressEvent = {
      chunkText: event.chunkText,
      streamRange: {
        start: batch.startOffset + event.textRange.start,
        end: batch.startOffset + event.textRange.end,
      },
      chunkIndex: event.chunkIndex,
      batchIndex: batch.batchIndex,
    };
    for (const listener of this.progressListeners) {
      try {
        listener(streamEvent);
      } catch (listenerErr) {
        log.warn('stream onProgress listener threw:', listenerErr);
      }
    }
  }

  private async waitForDrain(): Promise<void> {
    if (this.isIdle()) {
      return;
    }
    return new Promise<void>(resolve => {
      this.drainResolvers.push(resolve);
    });
  }

  private isIdle(): boolean {
    return (
      this.inflight === null &&
      this.queue.length === 0 &&
      this.buffer.length === 0
    );
  }

  private maybeResolveDrain(): void {
    if (!this.isIdle() && !this.cancelled) {
      return;
    }
    if (this.drainResolvers.length === 0) {
      return;
    }
    const resolvers = this.drainResolvers;
    this.drainResolvers = [];
    resolvers.forEach(r => r());
  }
}

/**
 * Compact single-line preview of a batch for log lines. Strips newlines
 * and ellipsises past 40 chars so a batch log entry stays readable.
 */
function previewText(text: string): string {
  const flat = text.replace(/\s+/g, ' ').trim();
  return flat.length > 40 ? `${flat.slice(0, 40)}…` : flat;
}

/**
 * Find the first sentence boundary (ASCII with trailing whitespace, or
 * CJK punct optionally followed by whitespace) and split the buffer
 * there. Returns null if no complete sentence boundary exists yet.
 */
function extractFirstSentence(
  text: string,
): {head: string; tail: string} | null {
  const m = new RegExp(SENTENCE_END_RE.source).exec(text);
  if (!m) {
    return null;
  }
  const end = m.index + m[0].length;
  const head = text.slice(0, end);
  if (head.trim().length === 0) {
    return null;
  }
  return {head, tail: text.slice(end)};
}

/**
 * Split the buffer at the last sentence end (`SENTENCE_END_RE`), so the
 * head contains as many complete sentences as possible and the tail
 * holds any still-streaming incomplete sentence.
 */
function extractAllCompleteSentences(
  text: string,
): {head: string; tail: string} | null {
  const re = new RegExp(SENTENCE_END_RE.source, 'g');
  let lastEnd = -1;
  let m: RegExpExecArray | null;
  while ((m = re.exec(text)) !== null) {
    lastEnd = m.index + m[0].length;
  }
  if (lastEnd === -1) {
    return null;
  }
  const head = text.slice(0, lastEnd);
  if (head.trim().length === 0) {
    return null;
  }
  return {head, tail: text.slice(lastEnd)};
}

/**
 * Cut `text` into pieces of at most `max` characters: after the last
 * sentence end that fits, else after the last word, else at `max`.
 */
function splitToFit(text: string, max: number): string[] {
  const pieces: string[] = [];
  let rest = text;
  while (rest.length > max) {
    let end = lastSentenceEnd(rest, max);
    if (end === -1) {
      end = lastWordEnd(rest, max);
    }
    if (end === -1) {
      // Half a surrogate pair would be lost on both sides of the cut.
      end = /[\uD800-\uDBFF]/.test(rest[max - 1]!) ? max - 1 : max;
    }
    pieces.push(rest.slice(0, end));
    rest = rest.slice(end);
  }
  pieces.push(rest);
  return pieces;
}
