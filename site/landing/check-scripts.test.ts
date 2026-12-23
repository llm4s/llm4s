import { test } from 'node:test';
import assert from 'node:assert/strict';
import { missingScripts } from './check-scripts.ts';

const script = '<script>\nconst a = 1;\n\nif (a < 2) {\n  run();\n}\n</script>';

test('a script found byte for byte in the built page passes', () => {
  assert.deepEqual(missingScripts({ '': [script] }, () => `<html><body>${script}</body></html>`), []);
});

test('a script that Markdown touched (the text after a blank line wrapped in a paragraph) fails', () => {
  const touched = '<script>\nconst a = 1;\n<p>if (a &lt; 2) {\nrun();\n}</p>\n</script>';
  assert.deepEqual(missingScripts({ events: [script] }, () => touched), [
    `/events: script 1 of 1 (${script.length} bytes) is not in the built page as written`,
  ]);
});

test('a page with scripts that was not built fails; a page with none is not read', () => {
  assert.deepEqual(missingScripts({ events: [script], learn: [] }, (slug) => (slug === 'learn' ? 'x' : null)), ['/events: no built page']);
});
