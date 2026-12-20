"""Read only executed JUnit cases from a UTF-8 report on stdin."""
import json
import re
import sys
import xml.etree.ElementTree as ET


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def cases(suite):
    require(suite.tag in ("testsuites", "testsuite"), "expected JUnit suite")
    names = []
    for child in suite:
        if child.tag == "testsuite":
            names.extend(cases(child))
        elif child.tag == "testcase":
            require(child.get("status", "run") in ("run", "passed", "success"), "not executed")
            require(child.get("result", "completed") in ("completed", "passed"), "bad result")
            require(all(node.tag in ("system-out", "system-err", "properties") for node in child),
                    "failed, skipped or unknown test result")
            name = child.attrib["name"].strip()
            require(name, "missing case name")
            names.append(name)
        else:
            require(child.tag in ("properties", "system-out", "system-err"), "unknown suite result")
    require(names, "no executed tests")
    if suite.tag == "testsuite" or "tests" in suite.attrib:
        require(suite.get("tests") == str(len(names)), "execution count")
    for field in ("errors", "failures", "skipped", "disabled"):
        require(suite.get(field, "0") == "0", field)
    return names


xml = sys.stdin.buffer.read().decode("utf-8-sig")
require("<!DOCTYPE" not in xml, "DTD not allowed")
root = ET.fromstring(xml)
names = cases(root)
require(len(names) == len(list(root.iter("testcase"))), "nested cases")

def identity(name):
    match = re.fullmatch(r"[^\[\]]+\[([^\[\]]+)\]", name)
    return match[1] if match else name


print(json.dumps(list(map(identity, names))))
