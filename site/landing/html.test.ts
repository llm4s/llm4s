import { test } from 'node:test';
import assert from 'node:assert/strict';
import { htmlSafeForMarkdown } from './html.ts';

test('HTML loses its blank lines and indentation, so CommonMark reads it as one HTML block', () => {
  const html = ['<section class="a">', '  <div>', '', '      <p>x</p>', '  </div>', '</section>'].join('\n');
  assert.equal(htmlSafeForMarkdown(html), ['<section class="a">', '<div>', '<p>x</p>', '</div>', '</section>'].join('\n'));
});

test('<pre> and <script> keep their lines as written, each opening a block of its own', () => {
  const html = ['<div>', '<pre><code>a', '', '    b</code></pre>', '  <script>', '  let x = 1;', '', '  </script>', '</div>'].join('\n');
  assert.equal(
    htmlSafeForMarkdown(html),
    ['<div>', '', '<pre><code>a', '', '    b</code></pre>', '', '<script>', '  let x = 1;', '', '  </script>', '</div>'].join('\n'),
  );
});

test('markdown="1" becomes CommonMark: the Markdown between blank lines, dedented, fences intact', () => {
  const html = [
    '<div class="outer">',
    '    <div class="code" markdown="1">',
    '    <div class="bar"><b>x</b></div>',
    '',
    '    ```scala',
    '    val a = 1',
    '',
    '      val b = 2',
    '    ```',
    '    </div>',
    '</div>',
  ].join('\n');
  assert.equal(
    htmlSafeForMarkdown(html),
    [
      '<div class="outer">',
      '<div class="code">',
      '',
      '<div class="bar"><b>x</b></div>',
      '',
      '```scala',
      'val a = 1',
      '',
      '  val b = 2',
      '```',
      '',
      '</div>',
      '</div>',
    ].join('\n'),
  );
});
