import { pathToFileURL } from 'node:url';

// GitHub considers skipped jobs successful for branch protection. Require the
// expected work explicitly, including when an upstream job failed or was cancelled.
export function gateErrors(needs) {
  const changes = needs?.changes;
  if (changes?.result !== 'success') return ['Path detection failed or was skipped'];
  const flags = ['shared_or_ci', 'android', 'server', 'telemetry_web', 'skill_manager_web'];
  const missing = flags.filter(key => !['true', 'false'].includes(changes.outputs?.[key]));
  if (missing.length) return ['Invalid path flags: ' + missing.join(', ')];
  const changed = key => changes.outputs[key] === 'true';
  const android = changed('shared_or_ci') || changed('android');
  const server = android || changed('server');
  const required = {
    'android-test-and-apk': android,
    'android-lint-and-manifest': android,
    'architecture-guard': flags.some(changed),
    'gateway-protocol-conformance': server,
    'android-navigation-replay': server,
  };
  const errors = [];
  if (needs['android-test-and-apk']?.result !== needs['android-lint-and-manifest']?.result) {
    errors.push('Android tests and lint must run together');
  }
  for (const [job, mustRun] of Object.entries(required)) {
    const result = needs[job]?.result;
    if (result === 'success' || (!mustRun && result === 'skipped')) continue;
    errors.push(job + ' failed the merge gate (' + (result ?? 'missing result') + ')');
  }
  return errors;
}

// The job result alone cannot prove Gradle selected a particular test.
export function proofErrors(guard, commit) {
  if (guard?.result === 'skipped') return []; // gateErrors checks path eligibility.
  return ['A23', 'A24', 'A25', 'A26', 'S28']
    .filter(rule => !commit || guard?.outputs?.[rule] !== commit)
    .map(rule => rule + ' did not supply evidence for ' + commit);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const needs = JSON.parse(process.env.CI_JOB_RESULTS);
  const errors = [...gateErrors(needs), ...proofErrors(needs['architecture-guard'], process.env.GITHUB_SHA)];
  for (const error of errors) console.error('::error::' + error);
  if (errors.length) process.exitCode = 1;
}
