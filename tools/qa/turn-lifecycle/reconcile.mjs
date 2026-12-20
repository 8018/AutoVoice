const kinds = new Set(['openText', 'openVoice', 'deliver', 'terminal', 'acquire', 'release']);
const outcomes = new Set(['REPLY', 'ERROR', 'SUPERSEDED', 'CANCELLED', 'TIMED_OUT',
  'DISCARDED', 'DISCONNECTED']);
const resources = new Set(['reservation', 'slot', 'sink', 'upload', 'timer', 'job', 'stream',
  'candidate', 'processing', 'permit', 'registration', 'frame', 'pcm', 'model']);
const positive = n => Number.isSafeInteger(n) && n > 0;
const alias = (value, prefix) => typeof value === 'string' && value.startsWith(prefix)
  && /^[1-9][0-9]{0,8}$/.test(value.slice(1));

// Only include checked aliases and event names in diagnostics.
function fail(code, index, row) {
  const epoch = positive(row?.epoch) ? row.epoch : null;
  const turnHash = alias(row?.turnHash, 'u') ? row.turnHash : null;
  const event = kinds.has(row?.event) ? row.event : null;
  throw Object.assign(new Error(`${code} [${index}] epoch=${epoch} ${turnHash} ${event}`),
    { code, index, epoch, turnHash, event });
}

// One complete, ordered trace from one local monotonic clock.
export function reconcile(events) {
  if (!Array.isArray(events) || !events.length) fail('INVALID_TRACE', -1);
  const orders = new Map();
  const lastOrder = new Map();
  const requests = new Map();
  const held = new Map();
  let lastNs = -1;
  let terminals = 0;
  let bytes = 0;

  for (const [index, row] of events.entries()) {
    const reject = code => fail(code, index, row);
    const { event, epoch, turnHash, segmentHash, requestHash, order, monoNs,
      sourceEpoch, reason, resource, object, bytes: size = 0 } = row ?? {};
    if (!kinds.has(event) || !positive(epoch) || !positive(order)
        || !alias(turnHash, 'u') || !alias(segmentHash, 's')
        || (requestHash !== undefined && !alias(requestHash, 'r'))
        || !Number.isSafeInteger(monoNs) || monoNs < 0) reject('INVALID_TRACE');
    if (monoNs < lastNs) reject('CLOCK_REVERSED');
    lastNs = monoNs;

    const turn = [epoch, turnHash].join('/');
    const key = [turn, segmentHash, requestHash].join('/');
    const request = requests.get(key);
    if (event === 'openText' || event === 'openVoice') {
      if (event === 'openText' && !requestHash) reject('INVALID_TRACE');
      if (request) reject('DUPLICATE_OPEN');
      if (!orders.has(turn)) {
        if (order <= (lastOrder.get(epoch) ?? 0)) reject('ORDER_MISMATCH');
        lastOrder.set(epoch, order);
        orders.set(turn, order);
      }
      if (order !== orders.get(turn)) reject('ORDER_MISMATCH');
      requests.set(key, { index, settled: false });
      continue;
    }
    if (!request) reject('UNKNOWN_REQUEST');
    if (order !== orders.get(turn)) reject('ORDER_MISMATCH');

    if (event === 'deliver') {
      if (!positive(sourceEpoch)) reject('INVALID_TRACE');
      if (sourceEpoch !== epoch) reject('CROSS_EPOCH');
      if (request.settled) reject('LATE_DELIVERY');
    } else if (event === 'terminal') {
      if (!outcomes.has(reason)) reject('INVALID_TRACE');
      if (request.settled) reject('DOUBLE_TERMINAL');
      request.settled = true;
      terminals++;
    } else {
      if (!resources.has(resource) || !positive(object)
          || !Number.isSafeInteger(size) || size < 0
          || (['frame', 'pcm'].includes(resource) && row.bytes === undefined)) reject('INVALID_TRACE');
      const id = [epoch, resource, object].join('/');
      const owner = held.get(id);
      if (event === 'acquire') {
        if (owner) reject('DOUBLE_ACQUIRE');
        held.set(id, { key, size, index });
        bytes += size;
      } else {
        if (owner?.key !== key) reject('NEGATIVE_BALANCE');
        if (owner.size !== size) reject('BYTE_MISMATCH');
        held.delete(id);
        bytes -= size;
      }
    }
  }
  for (const { settled, index } of requests.values()) {
    if (!settled) fail('NO_TERMINAL', index, events[index]);
  }
  for (const { index } of held.values()) fail('UNRELEASED', index, events[index]);
  return { terminals, objects: held.size, bytes };
}
