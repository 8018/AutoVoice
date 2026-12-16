// Read-only release check. The release owner supplies support inventory, full-cycle
// /navigation/stats exports and rollback observations independently of the CI replay.
import assert from 'node:assert/strict'
import {readFileSync} from 'node:fs'
import {pathToFileURL} from 'node:url'

const id = value => typeof value === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(value)
const positive = value => Number.isSafeInteger(value) && value > 0

export function verifyRetirement(report,release,now=Date.now()) {
  assert.match(release,/^[0-9a-f]{40}$/, 'a full release commit is required')
  assert.equal(report.release,release,'wrong release')
  assert.ok(positive(report.from) && positive(report.to) && report.from < report.to && report.to<=now,
    'the release cycle must be complete')
  assert.ok(Array.isArray(report.supported) && report.supported.length,'missing support matrix')
  for (const client of report.supported) {
    assert.ok(typeof client.version==='string' && client.version.trim(),'missing client build')
    assert.equal(client.protocol,'navigation_proposal_v1','legacy client still supported')
  }
  let next=report.from
  let observations=0
  assert.ok(Array.isArray(report.windows) && report.windows.length,'missing handshake exports')
  // Stats API boundaries are inclusive. Release bounds are [from,to).
  for (const {from,to,handshakes} of report.windows) {
    assert.equal(from,next,'gap, reordered or duplicated window')
    assert.ok(positive(to) && to>=from && to-from<=7*86400000,'invalid statistics interval')
    assert.ok(handshakes && positive(handshakes.navigation_proposal_v1),'no trustworthy new traffic')
    assert.equal(handshakes.legacy,0,'legacy traffic or missing legacy counter')
    assert.equal(handshakes.declined,0,'unnegotiated traffic or missing decline counter')
    observations+=handshakes.navigation_proposal_v1
    assert.ok(Number.isSafeInteger(observations),'counter overflow')
    next=to+1
  }
  assert.equal(next,report.to,'partial release cycle')
  const r=report.rollback
  assert.ok(r && r.release===release && id(r.activeBefore) && id(r.draftBefore) &&
    r.activeBefore!==r.draftBefore,'missing same-build rollback with independent draft and active map')
  assert.equal(r.activeAfter,r.activeBefore,'changed active map')
  assert.equal(r.beforeSwitch,'navigation_proposal_v1','missing negotiated session before rollback')
  assert.equal(r.afterReconnect,'declined','a client still offering proposals must be declined on reconnect')
  assert.ok(positive(r.staleReceipts),'missing late receipt replay')
  for(const k of ['staleEffects','draftStarts','stopCalls','unprotectedActions'])
    assert.equal(r[k],0,'unsafe or unmeasured rollback effect: '+k)
  return {observations,windows:report.windows.length}
}

if (process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href) {
  const [file,release,start,end]=process.argv.slice(2)
  try {
    assert.ok(file && release && start && end,'expected REPORT RELEASE_SHA CYCLE_START_MS CYCLE_END_MS')
    const report=JSON.parse(readFileSync(file,'utf8'))
    assert.equal(report.from,Number(start),'cycle start differs from the release calendar')
    assert.equal(report.to,Number(end),'cycle end differs from the release calendar')
    console.log('Retirement evidence checks passed',verifyRetirement(report,release))
  } catch(e) {
    console.error('Retirement blocked:',e instanceof assert.AssertionError ? e.message.split('\n')[0] : 'missing or invalid report')
    process.exitCode=1
  }
}
