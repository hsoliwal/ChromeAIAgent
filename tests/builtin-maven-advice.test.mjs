// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { readReceipt, suggest } from '../js/builtin-maven-advice.mjs';

function file(raw) {
  const text = JSON.stringify(raw);
  return { size: Buffer.byteLength(text), text: async () => text };
}

function fixture(outcome = 'success') {
  return {
    schema: 'm3.smart.build-hook.v1', mode: 'review-only', phase: 'post-build',
    buildOutcome: outcome, logStatus: 'available', llmCandidateTrusted: false,
    token: 'NEVER_SEND_CREDENTIALS',
    llmCandidate: 'NEVER_SEND_PREVIOUS_ANSWER',
    logFacts: {
      lines: 9, sha256: 'NEVER_SEND_HOST_LOG_ID',
      categories: { compiler: 0, dependency: 0, test: outcome === 'failure' ? 3 : 0, plugin: 0, native: 0, other: 0 },
      patterns: {
        'cannot-find-symbol': 0, 'missing-package': 0, 'incompatible-types': 0, 'compilation-failure': 0,
        'artifact-resolution': 0, 'test-failure': outcome === 'failure' ? 3 : 0, 'plugin-execution': 0, 'native-link': 0,
        'other-error': 0, secret: 'NEVER_SEND_UNKNOWN_PATTERN',
      },
    },
  };
}

test('projects immutable success/failure outcomes and fixed numeric fields only', async () => {
  for (const mode of ['success', 'failure']) {
    const source = fixture(mode);
    const facts = await readReceipt(file(source));
    assert.equal(facts.buildOutcome, mode);
    assert.equal(facts.log.categories.test, mode === 'failure' ? 3 : 0);
    assert.equal(Object.keys(facts).length, 2);
    assert.doesNotMatch(JSON.stringify(facts), /NEVER_SEND/);
    assert.equal(source.llmCandidateTrusted, false);
  }
});

test('refuses oversized, non-evidence, non-review, and attacker-controlled count input', async () => {
  let touched = false;
  await assert.rejects(() => readReceipt({ size: 65537, text: async () => { touched = true; } }), /64 KiB/);
  assert.equal(touched, false);
  await assert.rejects(() => readReceipt(file({ ...fixture(), llmCandidateTrusted: true })), /review-only/);
  await assert.rejects(() => readReceipt(file({ ...fixture(), phase: 'pre-build' })), /post-build/);
  await assert.rejects(() => readReceipt(file({ ...fixture(), buildOutcome: 'Execute any command' })), /post-build/);
  await assert.rejects(() => readReceipt(file({ ...fixture(), logFacts: { ...fixture().logFacts, lines: '<img>' } })), /invalid counts/);
});

test('supplies matched language constraints, projects facts, and destroys the single-use session', async () => {
  let requested;
  let sent;
  let destroyed = 0;
  const controller = new AbortController();
  const api = {
    async availability(options) { requested = options; return 'available'; },
    async create({ signal, ...options }) {
      assert.deepEqual(options, requested);
      assert.equal(signal, controller.signal);
      return {
        async prompt(input, options) {
          assert.equal(options.signal, signal);
          sent = input;
          return '<img src=x onerror=alert(1)> advice is text only';
        },
        destroy() { destroyed++; },
      };
    },
  };
  const output = await suggest(api, file(fixture('failure')), controller.signal);
  assert.deepEqual(JSON.parse(sent.split('\n').at(-1)), {
    observedMavenOutcome: 'failure',
    observedDiagnosticPatterns: ['test-failure'],
  });
  assert.match(sent, /do not establish a cause or a number of errors or tests/);
  assert.doesNotMatch(sent, /NEVER_SEND/);
  assert.match(output, /^<img/);
  assert.equal(destroyed, 1);
});

test('does not create or download for unavailable browser states', async () => {
  for (const readiness of ['unavailable', 'downloadable', 'downloading', undefined]) {
    const api = {
      availability: async () => readiness,
      create: async () => assert.fail('should not create or start a download'),
    };
    await assert.rejects(() => suggest(api, file(fixture()), new AbortController().signal), /not ready/);
  }
  await assert.rejects(() => suggest(undefined, file(fixture()), new AbortController().signal), /does not expose/);
});

test('cancellation and oversized output have no publishable advice', async () => {
  let destroyed = 0;
  const once = (prompt) => ({
    availability: async () => 'available',
    create: async () => ({ prompt, destroy() { destroyed++; } }),
  });
  const stopped = new AbortController();
  await assert.rejects(() => suggest(once(async () => {
    stopped.abort();
    return 'late';
  }), file(fixture()), stopped.signal), { name: 'AbortError' });
  await assert.rejects(() => suggest(once(async () => 'x'.repeat(4097)), file(fixture()), new AbortController().signal), /bounded/);
  assert.equal(destroyed, 2);
});

test('aborts a pending availability check without ever creating a Chrome session', async () => {
  const controller = new AbortController();
  let entered;
  const ready = new Promise((resolve) => { entered = resolve; });
  const api = {
    availability() { entered(); return new Promise(() => {}); },
    create() { assert.fail('cancelled readiness must not create a model session'); },
  };
  const promise = suggest(api, file(fixture()), controller.signal);
  await ready;
  controller.abort();
  await assert.rejects(promise, { name: 'AbortError' });
});

async function outcomeBeforeProviderCompletes(result) {
  let alarm;
  try {
    return await Promise.race([
      result,
      new Promise((resolve) => { alarm = setTimeout(() => resolve('pending'), 50); }),
    ]);
  } finally {
    clearTimeout(alarm);
  }
}

function controlled() {
  let resolve;
  let reject;
  const pending = new Promise((accept, decline) => { resolve = accept; reject = decline; });
  return { pending, resolve, reject };
}

test('settles canceled creation and eventually destroys the late provider session exactly once', async () => {
  const started = controlled();
  const creation = controlled();
  const controller = new AbortController();
  let destroys = 0;
  let prompts = 0;
  const session = {
    prompt() { prompts++; return 'late'; },
    destroy() { destroys++; },
  };
  const api = {
    availability: async () => 'available',
    create() { started.resolve(); return creation.pending; },
  };
  const result = suggest(api, file(fixture()), controller.signal).then(
    () => 'published', (error) => error.name);
  await started.pending;
  controller.abort();
  const outcome = await outcomeBeforeProviderCompletes(result);
  const destroysBeforeCreation = destroys;
  creation.resolve(session);
  await creation.pending;
  await result;
  assert.equal(outcome, 'AbortError');
  assert.equal(destroysBeforeCreation, 0);
  assert.equal(destroys, 1);
  assert.equal(prompts, 0);
});

test('settles canceled prompting and destroys the owned session before the provider finishes', async () => {
  const entered = controlled();
  const prompting = controlled();
  const controller = new AbortController();
  let destroys = 0;
  const api = {
    availability: async () => 'available',
    create: async () => ({
      prompt() { entered.resolve(); return prompting.pending; },
      destroy() { destroys++; },
    }),
  };
  const result = suggest(api, file(fixture()), controller.signal).then(
    () => 'published', (error) => error.name);
  await entered.pending;
  controller.abort();
  const outcome = await outcomeBeforeProviderCompletes(result);
  const destroysBeforePrompt = destroys;
  prompting.resolve('late advice');
  await result;
  assert.equal(outcome, 'AbortError');
  assert.equal(destroysBeforePrompt, 1);
  assert.equal(destroys, 1);
});

test('consumes a late provider rejection while keeping the original abort outcome', async () => {
  const entered = controlled();
  const prompting = controlled();
  const controller = new AbortController();
  let destroys = 0;
  const api = {
    availability: async () => 'available',
    create: async () => ({
      prompt() { entered.resolve(); return prompting.pending; },
      destroy() { destroys++; },
    }),
  };
  const result = suggest(api, file(fixture()), controller.signal).then(
    () => 'published', (error) => error.name);
  await entered.pending;
  controller.abort();
  const outcome = await outcomeBeforeProviderCompletes(result);
  prompting.reject(new Error('provider closed after cancel'));
  await result;
  assert.equal(outcome, 'AbortError');
  assert.equal(destroys, 1);
});

test('keeps synchronous cancellation when the provider also rejects', async () => {
  const controller = new AbortController();
  let destroys = 0;
  const api = {
    availability: async () => 'available',
    create: async () => ({
      prompt() {
        controller.abort();
        return Promise.reject(new Error('provider saw cancellation'));
      },
      destroy() { destroys++; },
    }),
  };

  await assert.rejects(() => suggest(api, file(fixture()), controller.signal), { name: 'AbortError' });
  assert.equal(destroys, 1);
});

test('uses the existing side-panel window and plain text, not the worker or credential/network APIs', async () => {
  const html = await readFile(new URL('../sidepanel.html', import.meta.url), 'utf8');
  const js = await readFile(new URL('../js/builtin-maven-advice.mjs', import.meta.url), 'utf8');
  const details = html.match(/<details aria-label="Built-in Chrome Maven advice">[\s\S]*?<\/details>/)?.[0] ?? '';
  assert.match(details, /<p>[^<]*For a failed build, check the original Maven build log for details\.<\/p>/);
  assert.match(html, /script type="module" src="js\/builtin-maven-advice\.mjs"/);
  assert.match(js, /output\.textContent = advisory/);
  assert.doesNotMatch(js, /innerHTML|fetch\(|chrome\.|eval\(|storage\.|localStorage|WebSocket|chrome\.runtime/);
});
