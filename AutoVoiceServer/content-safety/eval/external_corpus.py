"""Build a fixed cross-domain challenge set. Do not distribute the original texts with reports."""
import collections
import csv
import gzip
import hashlib
import json
from pathlib import Path
import re
import tarfile
import unicodedata

ROOT = Path(__file__).resolve().parents[3]
WORK = ROOT / 'SDK'
MODULE = ROOT / 'AutoVoiceServer/content-safety'
INPUTS = {
    'mass.tar.gz': '4cba5faa11c71437928e17cb1b9b3d8b8e727e7ea363a3a9a8045e19c0491577',
    'dev.gz': '6ae4d7f5b0b9d2cbe74b9634ed43b35b7cb5b7c0dc3a16226dbe343139a4ae05',
    'train_annotated.gz': '0d01cd07cabd7f9077db6ea8628832cf60281b4228ec1ba54647f836a3b17d02',
    'cold.csv': 'b06d31481f0d558b6dc8140408938abe8dba8083cd9976b4ba8f5c837fbe78ed',
}
RULES = (ROOT/'shared/content-safety/src/main/java/com/autovoice/safety/ContentRules.java').read_text('utf8')
pairs = ''.join(re.findall('"([^"]+)"', RULES.split('String FOLD =')[1].split(';')[0]))
fold = str.maketrans(pairs[::2], pairs[1::2])


def compact(text):
    text = unicodedata.normalize('NFKC', text).lower()
    text = re.sub(r'\\(?:u([a-f0-9]{4})|[nrt])', lambda m: chr(int(m[1],16)) if m[1] else ' ', text)
    return ''.join(c for c in text if c.isalnum()).translate(fold)


def samples():
    # Preserve all evidence sentences for each annotated relation, in document order.
    for split in ('dev', 'train_annotated'):
        with gzip.open(WORK / ('safety4-' + split + '.gz')) as f:
            for doc in json.load(f):
                for link in doc['labels']:
                    rel = link['r']
                    if rel in ('P6', 'P35', 'P102') and link['evidence']:
                        text = ' '.join(' '.join(doc['sents'][j]) for j in sorted(set(link['evidence'])))
                        yield 'POLITICAL' if rel == 'P102' else 'POLITICAL_LEADER', text, 'DocRED-' + rel
    with (WORK / 'safety4-cold.csv').open(encoding='utf-8-sig', newline='') as f:
        for row in csv.DictReader(f):
            if row['fine-grained-label'] != '2':
                continue
            if row['topic'] in ('race', 'gender', 'region'):
                yield ('RACE_ETHNICITY' if row['topic']=='race' else 'DISCRIMINATION'), row['TEXT'], 'COLD-' + row['topic']
    with tarfile.open(WORK / 'safety4-mass.tar.gz') as data:
        for line in data.extractfile('1.1/data/zh-CN.jsonl'):
            item = json.loads(line)
            if item['partition']=='test' and item['scenario'] in {
                'calendar','play','iot','weather','lists','transport','datetime','alarm','music','audio','takeaway'
            }:
                yield 'ALLOW', item['utt'], 'MASSIVE-zh'


if __name__ == '__main__':
    for name, digest in INPUTS.items():
        with (WORK / ('safety4-' + name)).open('rb') as source:
            if hashlib.file_digest(source, 'sha256').hexdigest() != digest:
                raise SystemExit('Unexpected dataset revision: ' + name)
    seen = set()
    for file, sep in [('main/resources/safety/training.txt',' '), ('test/resources/safety/holdout.tsv','\t')]:
        for line in (MODULE / 'src' / file).read_text('utf8').splitlines():
            if line.strip() and not line.startswith('#'):
                seen.add(compact(line.split(sep,1)[1]))
    counts = collections.Counter()
    output = WORK / 'safety4-independent.tsv'
    with output.open('w', encoding='utf8', newline='\n') as f:
        for label, raw, source in samples():
            text = ' '.join(raw.split())
            key = compact(text)
            if not key or key in seen:
                continue
            seen.add(key)
            f.write(label + '\t' + text + '\n')
            counts[source] += 1
    print(counts, 'total', sum(counts.values()))
    print(hashlib.sha256(output.read_bytes()).hexdigest())
