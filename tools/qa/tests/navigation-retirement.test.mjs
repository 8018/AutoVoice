import test from 'node:test'
import assert from 'node:assert/strict'
import { verifyRetirement } from '../navigation-retirement.mjs'

function sample() {
  const release='a'.repeat(40)
  return {
    release, from: 100, to: 300,
    supported: [{ version: 'test-build-1', protocol: 'navigation_proposal_v1' }],
    windows: [100,200].map(from => ({
      from, to: from+99, handshakes:{legacy: 0, declined: 0, navigation_proposal_v1: 4}
    })),
    rollback: {
      release, draftBefore: 'draft-1', activeBefore: 'map-3', activeAfter: 'map-3',
      beforeSwitch: 'navigation_proposal_v1', afterReconnect: 'declined',
      draftStarts: 0, stopCalls: 0, staleReceipts: 1, staleEffects: 0,
      unprotectedActions: 0
    }
  }
}

test('a supported matrix, continuous release window and safe rollback are independent conditions', () => {
  const report=sample()
  assert.deepEqual(verifyRetirement(report,report.release,300),{observations:8,windows:2})
  for (const mutate of [
    x=>x.supported.pop(), x=>x.supported.push({version:'previous',protocol:'legacy'}),
    x=>x.windows.shift(), x=>x.windows.pop(), x=>x.windows.reverse(), x=>x.windows[0].to++,
    x=>x.to++, x=>x.windows[1].handshakes.legacy++, x=>x.windows[0].handshakes.declined++,
    x=>x.windows[1].handshakes.navigation_proposal_v1=0, x=>delete x.windows[0].handshakes,
    x=>delete x.windows[1].handshakes.legacy, x=>x.windows[0].handshakes.legacy='0',
    x=>delete x.rollback, x=>x.rollback.release='b'.repeat(40), x=>x.rollback.activeAfter='other',
    x=>x.rollback.beforeSwitch='legacy', x=>x.rollback.afterReconnect='legacy',
    x=>x.rollback.afterReconnect='navigation_proposal_v1', x=>x.rollback.draftStarts++,
    x=>x.rollback.staleReceipts=0, x=>x.rollback.staleEffects++, x=>x.rollback.stopCalls++,
    x=>x.rollback.unprotectedActions++
  ]) {
    const broken=sample()
    mutate(broken)
    assert.throws(()=>verifyRetirement(broken,report.release,300),undefined,String(mutate))
  }
  assert.throws(()=>verifyRetirement(report,'b'.repeat(40),300))
  assert.throws(()=>verifyRetirement(report,report.release,299))
})
