"""Validate guard outputs and actual shared-library users, including inlined constants."""
import json
import os
from pathlib import Path
import re
import subprocess
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
VARIANTS = {"iflytekDebug", "iflytekRelease", "openDebug", "openRelease"}
BUILDS = {"android": "AutoVoice", "server": "AutoVoiceServer"}
TYPES = ("com.autovoice.safety.ContentRules", "com.autovoice.protocol.navigation.NavigationWire")


def code_only(text):
    """Remove literals/comments, retaining code in nested Kotlin templates."""
    tokens = re.compile(r'//|/\*|\*/|"""|"|\x27|\$\{|[{}]|\\\\.|\n')
    stack = ['code']
    start = 0
    result = []
    for token in tokens.finditer(text):
        value, mode = token[0], stack[-1]
        if mode == 'code':
            if value in ('//', '/*', '"""', '"', "'"):
                result.append(text[start:token.start()])
                stack.append(value)
            elif len(stack) > 1 and value == '{':
                stack.append('code')
            elif len(stack) > 1 and value == '}':
                stack.pop()
                if stack[-1] != 'code':
                    result.append(text[start:token.start()])
        elif mode in ('"', '"""') and value == '${':
            stack.append('code')
            start = token.end()
        elif mode == '/*' and value == '/*':
            stack.append('/*')
        elif value == {'//': '\n', '/*': '*/'}.get(mode, mode):
            stack.pop()
            if stack[-1] == 'code':
                start = token.end()
    if stack[-1] == 'code':
        result.append(text[start:])
    return ' '.join(result)


def source_types(source):
    # javac and kotlinc inline public constants. Imports (including aliases and
    # static imports) and qualified names survive only in the source.
    source = code_only(source)
    source = re.sub(r'\s*\.\s*', '.', source.replace('`', ''))
    package = re.search(r'\bpackage\s+([\w.]+)', source)
    found = set()
    for kind in TYPES:
        parent, _, name = kind.rpartition('.')
        star = re.search(r'\bimport\s+' + re.escape(parent) + r'\.\*', source)
        if (re.search(r'\b' + re.escape(kind) + r'\b', source)
                or (star and re.search(r'\b' + name + r'\b', source))):
            found.add((package[1] if package else '<default>', kind))
    return found


def module_root(build, module):
    return ROOT / BUILDS[build] / module[1:].replace(':', '/')


def sources(build, module):
    for path in (module_root(build, module) / 'src').rglob('*'):
        if path.suffix not in {'.java', '.kt'}:
            continue
        source_set = path.relative_to(module_root(build, module) / 'src').parts[0]
        if source_set.startswith(('test', 'androidTest')):
            continue
        for package, kind in source_types(path.read_text(encoding='utf8')):
            yield f'{build}/{module}/{package}/{kind}'


def bytecode(build, module, directory):
    # Both Class constants and JVM descriptors use slash-separated internal names.
    # Include nested classes and signatures even for compiler-generated call sites.
    classes = list(directory.rglob('*.class'))
    if not classes:
        raise ValueError(f'Missing compiled outputs for {build}/{module} in {directory}')
    for path in classes:
        data = path.read_bytes()
        if data[:4] != b'\xca\xfe\xba\xbe':
            raise ValueError(f'Invalid class file {path}')
        for kind in TYPES:
            if kind.replace('.', '/').encode() in data:
                package = '.'.join(path.parent.relative_to(directory).parts)
                yield f'{build}/{module}/{package}/{kind}'


def inventory(modules, inputs):
    usage = set()
    for build, specs in modules.items():
        for module in specs['modules']:
            usage.update(sources(build, module))
            if build == 'server':
                paths = {module_root(build, module) / 'build/classes/java/main'}
            elif module == ':engine:iflytek-sdk-stub':
                # Compile-only on the vendor adapter, outside app's runtime/API closure.
                paths = {module_root(build, module) / 'build/tmp/kotlin-classes' / variant
                         for variant in ('debug', 'release')}
            else:
                paths = {Path(row['directory']) for rows in inputs['variants'].values()
                         for row in rows if row['module'] == module}
            if not paths:
                raise ValueError(f'Module absent from production compilation: {build}/{module}')
            for directory in paths:
                usage.update(bytecode(build, module, directory))
    return usage


def check_usage(usage, allowed):
    errors = []
    for item in sorted(usage.symmetric_difference(allowed)):
        code = 'A26' if item.startswith('android/') else 'S28'
        what = 'new shared use' if item in usage else 'unused grant'
        errors.append(f'[ARCH-GUARD-{code}] {what}: {item}')
    if errors:
        raise ValueError('\n'.join(errors) + '\nRemediation: use an existing adapter or remove obsolete grants.')


def require_case(path, suite, case):
    root = ElementTree.parse(path).getroot()
    cases = root.findall('testcase')
    if (root.tag != 'testsuite' or any(int(root.get(k, 0)) for k in ('errors', 'failures', 'skipped'))
            or root.get('name') != suite or len(cases) != int(root.get('tests', 0))
            or not any(c.get('classname') == suite and c.get('name', '').split('(')[0] == case
                       and not any(c.find(tag) is not None for tag in ('failure', 'error', 'skipped'))
                       for c in cases)):
        raise ValueError(f'Missing successful execution of {suite}.{case}')
    print(f'{suite}.{case} verified ({len(cases)} cases in suite)')


def check_graph(graph, inputs, commit, build_id):
    if (not build_id or inputs.get('buildId') != build_id or graph.get('buildId') != build_id
            or any(data.get('commit') != commit or set(data.get('variants', {})) != VARIANTS
                   or not all(data['variants'].values()) for data in [graph, inputs])):
        raise ValueError('[ARCH-GUARD-A23] Missing or stale variant graph')


def main():
    commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    reports = ROOT / 'AutoVoice/build/reports/architecture'
    inputs = json.loads((reports / 'android-class-inputs.json').read_text())
    graph = json.loads((reports / 'android-package-graph.json').read_text())
    check_graph(graph, inputs, commit, os.environ.get('ARCHITECTURE_BUILD_ID'))
    for name, case in [('DmArchitectureTest', 'rejectsTaskDomainDecision'),
                       ('DmArchitectureTest', 'AC-ARCH-3 DM contains no domain branches or domain state'),
                       ('TransportBoundaryTest', 'rejectsJdkIoAndMethodReferences'),
                       ('TransportBoundaryTest', 'productionUsesPorts')]:
        suite = 'com.autovoice.dm.' + name
        require_case(ROOT / f'AutoVoice/dm/build/test-results/test/TEST-{suite}.xml', suite, case)
    server = 'com.autovoice.server.app.ServerArchitectureGuardTest'
    require_case(ROOT / f'AutoVoiceServer/app/build/test-results/test/TEST-{server}.xml',
                 server, 'productionPackagesAreAcyclic')
    policy = ROOT / 'shared/architecture'
    modules = json.loads((policy / 'module-graph.json').read_text())
    usage = inventory({k: modules[k] for k in BUILDS}, inputs)
    check_usage(usage, json.loads((policy / 'shared-usage.json').read_text()))
    print('A26/S28 verified:', *sorted(usage), sep='\n')
    if os.environ.get('GITHUB_OUTPUT'):
        with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf8') as output:
            for rule in ('A23', 'A24', 'A25', 'A26', 'S28'):
                print(f'{rule}={commit}', file=output)


if __name__ == '__main__':
    main()
