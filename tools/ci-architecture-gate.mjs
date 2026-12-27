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
  const server = changed('shared_or_ci') || changed('server');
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

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const errors = gateErrors(JSON.parse(process.env.CI_JOB_RESULTS));
  for (const error of errors) console.error('::error::' + error);
  if (errors.length) process.exitCode = 1;
}
