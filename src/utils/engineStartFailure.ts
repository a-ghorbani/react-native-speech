/**
 * Whether `err` is the native "the system speech engine did not start"
 * rejection (Android; iOS has no such error). Every other failure shares its
 * code, so the message has to match too: keep it equal to `START_FAILED` in
 * android/src/main/java/com/pocketpalai/speech/SystemTts.kt.
 */
export function isEngineStartFailure(err: unknown): boolean {
  const {code, message} = (err ?? {}) as {code?: unknown; message?: unknown};
  return (
    code === 'speech_error' && message === 'Failed to initialize TTS engine'
  );
}
