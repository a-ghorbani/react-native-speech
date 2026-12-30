import {readFileSync} from 'fs';
import {join} from 'path';
import {isEngineStartFailure} from '../engineStartFailure';

const START_FAILED = 'Failed to initialize TTS engine';
const error = (message: string, code?: string) =>
  Object.assign(new Error(message), {code});

describe('isEngineStartFailure', () => {
  test('matches the native code and message', () => {
    expect(isEngineStartFailure(error(START_FAILED, 'speech_error'))).toBe(
      true,
    );
  });

  test.each([
    ['another message', error('Text cannot be null', 'speech_error')],
    ['another code', error(START_FAILED, 'other')],
    ['no code', error(START_FAILED)],
    ['a string', START_FAILED],
    ['null', null],
    ['undefined', undefined],
  ])('does not match %s', (_name, err) => {
    expect(isEngineStartFailure(err)).toBe(false);
  });

  test('the message is the one Android sends', () => {
    const kotlin = readFileSync(
      join(
        __dirname,
        '../../../android/src/main/java/com/pocketpalai/speech/SystemTts.kt',
      ),
      'utf8',
    );
    expect(kotlin).toContain(`START_FAILED = "${START_FAILED}"`);
  });
});
