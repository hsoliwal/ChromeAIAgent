// SPDX-License-Identifier: Apache-2.0

const receiptLimit = 64 * 1024;
const adviceLimit = 4096;
const deadlineMs = 45_000;
const categories = ['compiler', 'dependency', 'test', 'plugin', 'native', 'other'];
const patterns = ['cannot-find-symbol', 'missing-package', 'incompatible-types', 'compilation-failure',
  'artifact-resolution', 'test-failure', 'plugin-execution', 'native-link', 'other-error'];
const languages = {
  expectedInputs: [{ type: 'text', languages: ['en'] }],
  expectedOutputs: [{ type: 'text', languages: ['en'] }],
};

class AdviceUnavailable extends Error {}

function count(value) {
  if (!Number.isSafeInteger(value) || value < 0) {
    throw new AdviceUnavailable('The Maven receipt contains invalid counts.');
  }
  return value;
}

function allowedCounts(raw, keys) {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    throw new AdviceUnavailable('The Maven receipt is missing diagnostic counts.');
  }
  return Object.fromEntries(keys.map((key) => [key, count(raw[key])]));
}

/** The model sees only fixed-schema outcomes and numeric log summaries. */
export async function readReceipt(file) {
  if (!file || !Number.isSafeInteger(file.size) || file.size <= 0 || file.size > receiptLimit) {
    throw new AdviceUnavailable('Choose a bounded Maven Smart Builder receipt (up to 64 KiB).');
  }
  let raw;
  try {
    const input = await file.text();
    if (input.length > receiptLimit) throw new RangeError();
    raw = JSON.parse(input);
  } catch {
    throw new AdviceUnavailable('The selected file is not a bounded JSON receipt.');
  }
  if (!raw || raw.schema !== 'm3.smart.build-hook.v1' || raw.mode !== 'review-only'
      || raw.phase !== 'post-build' || raw.llmCandidateTrusted !== false
      || !['success', 'failure'].includes(raw.buildOutcome) || raw.logStatus !== 'available') {
    throw new AdviceUnavailable('Choose a Maven review-only post-build receipt with available log facts.');
  }
  return {
    buildOutcome: raw.buildOutcome,
    log: {
      lines: count(raw.logFacts?.lines),
      categories: allowedCounts(raw.logFacts?.categories, categories),
      patterns: allowedCounts(raw.logFacts?.patterns, patterns),
    },
  };
}

async function untilCancelled(promise, signal) {
  let onAbort;
  const aborted = new Promise((_, reject) => {
    onAbort = () => reject(signal.reason);
    if (signal.aborted) {
      onAbort();
    } else {
      signal.addEventListener('abort', onAbort, { once: true });
    }
  });
  try {
    // The provider may abort synchronously. Observe its result even when cancellation wins.
    return await Promise.race([aborted, promise]);
  } finally {
    signal.removeEventListener('abort', onAbort);
  }
}

/** Transfer session ownership only while the caller is still waiting. */
async function waitForSession(api, signal) {
  let openedSession;
  let released = false;
  const opening = Promise.resolve(api.create({ ...languages, signal })).then((session) => {
    // Cancellation may win even when the provider ignores the signal until later.
    if (released) {
      session.destroy();
      return undefined;
    }
    openedSession = session;
    return session;
  });
  try {
    return await untilCancelled(opening, signal);
  } catch (error) {
    released = true;
    openedSession?.destroy();
    throw error;
  }
}

/** Admit a user-selected receipt before calling Chrome, then release its single-use session. */
export async function suggest(api, file, signal) {
  if (typeof api?.availability !== 'function' || typeof api?.create !== 'function') {
    throw new AdviceUnavailable('This Chrome window does not expose the built-in Prompt API.');
  }
  signal.throwIfAborted();
  const facts = await untilCancelled(readReceipt(file), signal);
  const readiness = await untilCancelled(api.availability(languages), signal);
  signal.throwIfAborted();
  if (readiness !== 'available') {
    throw new AdviceUnavailable('Chrome’s built-in model is not ready. This feature does not start a model download.');
  }

  const session = await waitForSession(api, signal);
  try {
    signal.throwIfAborted();
    const observedDiagnosticPatterns = patterns.filter(
      (pattern) => pattern !== 'other-error' && facts.log.patterns[pattern] > 0,
    );
    const prompt = [
      'Summarize this observed Maven build in one short sentence.',
      'The recorded outcome is authoritative. Do not claim to have run or fixed anything.',
      'The listed patterns indicate matching log lines. They do not establish a cause or a number of errors or tests.',
      'For success, acknowledge success. For failure, suggest checking the original log for a listed pattern,'
        + ' or checking the original log if no pattern is listed.',
      'Do not infer other failures, dependencies, source text, or commands.',
      JSON.stringify({ observedMavenOutcome: facts.buildOutcome, observedDiagnosticPatterns }),
    ].join('\n');
    const suggestion = await untilCancelled(session.prompt(prompt, { signal }), signal);
    signal.throwIfAborted();
    if (typeof suggestion !== 'string' || !suggestion.trim() || suggestion.length > adviceLimit) {
      throw new AdviceUnavailable('Chrome did not return a bounded advisory response.');
    }
    return suggestion;
  } finally {
    session.destroy();
  }
}

function connect(doc, browser) {
  const file = doc.getElementById('builtinMavenReceipt');
  const start = doc.getElementById('runBuiltinMavenAdvice');
  const cancel = doc.getElementById('cancelBuiltinMavenAdvice');
  const status = doc.getElementById('builtinMavenStatus');
  const output = doc.getElementById('builtinMavenOutput');
  if (!file || !start || !cancel || !status || !output) return;

  let active;
  file.addEventListener('change', () => {
    start.disabled = !file.files.length;
    status.textContent = file.files.length ? 'Receipt selected.' : '';
    output.textContent = '';
  });
  cancel.addEventListener('click', () => active?.abort());
  browser.addEventListener('pagehide', () => active?.abort(), { once: true });
  start.addEventListener('click', async () => {
    if (active) return;
    const controller = new AbortController();
    active = controller;
    const { signal } = controller;
    const alarm = setTimeout(() => controller.abort(), deadlineMs);
    file.disabled = start.disabled = true;
    cancel.disabled = false;
    status.textContent = 'Reading bounded Maven evidence and asking Chrome…';
    output.textContent = '';
    try {
      const advisory = await suggest(browser.LanguageModel, file.files[0], signal);
      output.textContent = advisory;
      status.textContent = 'Untrusted advice. Maven’s result is unchanged.';
    } catch (error) {
      status.textContent = signal.aborted ? 'Chrome advice cancelled or timed out.'
        : error instanceof AdviceUnavailable ? error.message : 'Chrome built-in advice did not complete.';
    } finally {
      clearTimeout(alarm);
      active = undefined;
      file.disabled = false;
      start.disabled = !file.files.length;
      cancel.disabled = true;
    }
  });
}

if (typeof window !== 'undefined') connect(window.document, window);
