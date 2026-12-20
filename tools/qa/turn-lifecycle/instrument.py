"""Compile observation-only overlays from the archived candidate. Fail on source drift."""
from pathlib import Path
import sys


def overlay(name, edits):
    source, = Path('cloud/AutoVoiceServer').glob(f'*/src/main/java/**/{name}.java')
    text = source.read_text(encoding='utf8')
    for needle, replacement in edits:
        if text.count(needle) != 1:
            raise ValueError(f'{name}: expected a single {needle}')
        text = text.replace(needle, replacement)
    Path(name + '.java').write_text(text, encoding='utf8')


if sys.argv[1] in ('load', 'ledger'):
    overlay('RaceArbiter', [
        ('long generation = ++turn.graceGeneration;', '''long generation = ++turn.graceGeneration;
        long due = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(nluGraceMs);'''),
        ('() -> onGraceExpired(turn, generation)', '''() -> {
                    review.Probe.timers.put(turn.utteranceId, new long[]{due, System.nanoTime()});
                    onGraceExpired(turn, generation);
                }''')])
if sys.argv[1] == 'ledger':
    overlay('TurnAdmission', [
        ('ref = new TurnRef(epoch, id.utteranceId, id.segmentId, id.requestId, order);',
         '''ref = new TurnRef(epoch, id.utteranceId, id.segmentId, id.requestId, order);
            if (id.segmentId != null) review.Probe.orders.put(id.segmentId, ref.order());''')])
    edits = []
    for needle, phase in [('transport.send(entry.frame);', 'commit'),
                          ('entry.frame.receipt().accept(result);', 'release')]:
        log = f'review.Probe.frame(entry, "{phase}", entry.frame.epoch(), entry.bytes, entry.frame.kind().name());'
        if phase == 'release':
            log = log.replace('entry.frame.kind().name()', 'result.name()')
            edits.append((needle, needle + '\n            ' + log))
        else:
            edits.append((needle, log + '\n                    ' + needle))
    # Observe accepted entries before publication under the writer lock.
    edits.append(('bytes = retained + entry.bytes;', '''bytes = retained + entry.bytes;
            review.Probe.frame(entry, "acquire", entry.frame.epoch(), entry.bytes, entry.frame.kind().name());'''))
    overlay('ConnectionWriter', edits)
