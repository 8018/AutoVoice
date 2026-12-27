"""Check explicit Android reports or one complete server build against the module graph."""

import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
from decimal import Decimal, InvalidOperation


def server_reports(root):
    graph = Path(__file__).with_name("architecture") / "module-graph.json"
    modules = json.loads(graph.read_text(encoding="utf8"))["server"]["modules"]
    suffix = "build/reports/jacoco/test/jacocoTestReport.xml"
    expected = {root.joinpath(*key.split(":")[1:], suffix) for key in modules}
    found = set(root.rglob("jacocoTestReport.xml"))
    if not expected or found != expected:
        raise ValueError(f"JaCoCo module mismatch. Missing {expected-found}, unexpected {found-expected}")
    return sorted(expected)


def lines(path):
    root = ET.parse(path).getroot()
    counters = root.findall("./counter[@type='LINE']")
    if root.tag != "report" or len(counters) != 1:
        raise ValueError(f"Expected one root LINE counter in {path}")
    values = [counters[0].get(key, "") for key in ("covered", "missed")]
    if not all(re.fullmatch("[0-9]+", value) for value in values):
        raise ValueError(f"Invalid LINE counter in {path}")
    covered, missed = map(int, values)
    if covered + missed == 0:
        raise ValueError(f"Empty LINE counter in {path}")
    return covered, missed


def verify(minimum, inputs):
    if not minimum.is_finite() or not 0 <= minimum <= 100 or not inputs:
        raise ValueError("Expected a percentage in [0, 100] and at least one report")
    files = [Path(arg) for arg in inputs]
    if len(files) == 1 and files[0].is_dir():
        files = server_reports(files[0])
    seen = set()
    covered = missed = 0
    for path in files:
        if path.suffix != ".xml" or not path.is_file():
            raise ValueError(f"Missing JaCoCo XML report {path}")
        stat = path.stat()
        identity = stat.st_dev, stat.st_ino
        if identity in seen:
            raise ValueError(f"Duplicate JaCoCo report {path}")
        seen.add(identity)
        hit, deficit = lines(path)
        covered += hit
        missed += deficit
    total = covered + missed
    print(f"JaCoCo line coverage: {covered}/{total} ({covered*100/total:.2f}%), "
          f"minimum {minimum:.2f}% across {len(files)} report(s)")
    return int(covered * 100 < minimum * total)


if __name__ == "__main__":
    try:
        sys.exit(verify(Decimal(sys.argv[1]), sys.argv[2:]))
    except (IndexError, KeyError, InvalidOperation, OSError, ET.ParseError, ValueError) as error:
        print(f"Invalid coverage input: {error}", file=sys.stderr)
        sys.exit(2)
