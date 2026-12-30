import assert from 'node:assert/strict';
import { test } from 'node:test';
import { localPath } from './localPath.ts';

test('a path on this site is kept', () => {
  for (const p of ['/', '/p/web-shop?tab=runs#top', '/runs/1?next=//x', '/a//b']) assert.equal(localPath(p), p);
});

test('anything else becomes /', () => {
  for (const p of [null, '', 'p/x', 'https://example.com/', '//example.com', '/\\example.com', '/\t/example.com', '\n//example.com', 'javascript:alert(1)', '//[']) {
    assert.equal(localPath(p), '/', String(p));
  }
});
