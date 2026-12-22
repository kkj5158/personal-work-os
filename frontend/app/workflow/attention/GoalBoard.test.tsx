import assert from 'node:assert/strict';
import { test } from 'node:test';
import React, { act } from 'react';
import { createRoot } from 'react-dom/client';
import { JSDOM } from 'jsdom';
import type { AttentionFeed, AttentionItem, Goal } from '@/lib/api/attention';
import GoalBoard from './GoalBoard';

test('selection, new reports and cross-tab memo changes never overwrite other cards', async () => {
  const dom = new JSDOM('<div id="root"></div>', { url: 'http://localhost' });
  Object.assign(globalThis, {
    React,
    window: dom.window,
    document: dom.window.document,
    IS_REACT_ACT_ENVIRONMENT: true,
  });
  const root = createRoot(document.getElementById('root')!);
  const items = ['검색 기획', '필터 구현', '검증'].map(
    (action, n) =>
      ({
        action,
        id: String(n),
        status: n === 1 ? 'COMPLETED' : 'OPEN',
        queueGroup: ['ACTIVE', 'COMPLETED', 'DEFERRED'][n],
        source: { kind: 'CODEX_DESKTOP', intent: 'START' },
        memoRevision: 0,
        createdAt: '2026-12-01',
        updatedAt: '2026-12-01',
        goal: {
          steps: [],
          links: [],
          conflicts: [],
          phase: 'WAIT',
          report: {},
          history: [],
          total: 0,
          done: 0,
          progress: null,
        } as unknown as Goal,
      }) as AttentionItem,
  );
  const render = () =>
    act(async () =>
      root.render(
        <GoalBoard
          mode="GROUP"
          feed={{ items } as AttentionFeed}
          cleanup={null}
          disabled={false}
          onMove={() => {}}
          onSource={() => {}}
          onComplete={() => {}}
          onDragHold={() => {}}
          mutate={async () => null}
        />,
      ),
    );
  const click = async (label: string) =>
    act(async () => {
      const b = Array.from(document.querySelectorAll('button')).find((b) => b.textContent?.includes(label));
      assert.ok(b, label);
      b.click();
    });
  try {
    await render();
    assert.equal(document.querySelectorAll('.wq-lane').length, 3);
    assert.ok(document.body.textContent?.includes('확인 필요 1'));
    for (const i of [1, 2, 0, 1, 0]) {
      await click(items[i].action);
      assert.equal(document.querySelector('article h2')?.textContent, items[i].action);
      assert.equal(document.querySelector('.aq-overlay'), null);
    }
    items[0].goal!.progress = 63;
    items[0].goal!.latest = '검증 중';
    items[0].goal!.phase = 'VERIFY';
    await render();
    assert.ok(document.querySelector('article')?.textContent?.includes('63%'));
    assert.ok(document.body.textContent?.includes('확인 필요 0'));
    await click('메모');
    assert.equal((document.querySelector('textarea') as HTMLTextAreaElement).value, '');
    items[0].memo = '다른 탭';
    items[0].memoRevision = 1;
    await render();
    assert.equal((document.querySelector('textarea') as HTMLTextAreaElement).value, '다른 탭');
    await click('필터 구현');
    await click('메모');
    assert.equal((document.querySelector('textarea') as HTMLTextAreaElement).value, '');
  } finally {
    await act(async () => root.unmount());
    dom.window.close();
  }
});
