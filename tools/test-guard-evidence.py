import tempfile
import unittest
from pathlib import Path

from guard_evidence import VARIANTS, check_usage, source_types, require_case, check_graph


class EvidenceTest(unittest.TestCase):
    def test_rejectsNewTransitiveUse(self):
        for source, build, module, code in [
            ('fun refusal() = "${com.autovoice.safety.ContentRules.REFUSAL}"', 'android', ':dm', 'A26'),
            ('fun raw() = """${com.autovoice.safety.ContentRules.REFUSAL}"""', 'android', ':dm', 'A26'),
            ('fun nested(b: Boolean) = "${if (b) "ok" else com.autovoice.safety.ContentRules.REFUSAL}"',
             'android', ':dm', 'A26'),
            ('fun invoke() = com.autovoice.safety.ContentRules.classify("test")', 'android', ':dm', 'A26'),
            ('import com.autovoice.protocol.navigation.NavigationWire as Wire\nval v = Wire.CAPABILITY',
             'android', ':business', 'A26'),
            ('import static com.autovoice.protocol.navigation.NavigationWire.CAPABILITY;\nclass A {}',
             'server', ':session', 'S28'),
            ('import com.autovoice.safety.*;\nclass A { String x = ContentRules.REFUSAL; }',
             'server', ':llm', 'S28'),
        ]:
            with self.subTest(source=source):
                found = source_types('package com.autovoice.example;\n' + source)
                self.assertEqual(len(found), 1)
                usage = {f'{build}/{module}/{package}/{kind}' for package, kind in found}
                with self.assertRaisesRegex(ValueError, code):
                    check_usage(usage, [])
                check_usage(usage, sorted(usage))
        self.assertTrue(source_types(r'package demo; val label = "a\"b"; val v = com.autovoice.safety.ContentRules.REFUSAL'))
        self.assertFalse(source_types('package demo\n// com.autovoice.safety.ContentRules.REFUSAL'))

    def test_rawBackslashDoesNotEscapeTemplate(self):
        suffix = r'C:\${com.autovoice.safety.ContentRules.REFUSAL}'
        self.assertTrue(source_types('package demo; val x = """' + suffix + '"""'))
        self.assertFalse(source_types('package demo; val x = "' + suffix + '"'))

    def test_rejectsMissingGuardRun(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp, 'test.xml')
            with self.assertRaises(FileNotFoundError):
                require_case(path, 'Suite', 'probe')
            for case in ['', '<testcase name="other" classname="Suite"/>',
                         '<testcase name="probe()" classname="Suite"><skipped/></testcase>',
                         '<testcase name="probe()" classname="Suite"><failure/></testcase>']:
                path.write_text(f'<testsuite name="Suite" tests="1">{case}</testsuite>')
                with self.assertRaises(ValueError):
                    require_case(path, 'Suite', 'probe')
            path.write_text('<testsuite name="Suite" tests="1"><testcase name="probe()" classname="Suite"/></testsuite>')
            require_case(path, 'Suite', 'probe')
        for graph in [{}, {'commit': 'old'}, {'commit': 'head', 'variants': {}}]:
            with self.assertRaises(ValueError):
                check_graph(graph, {'commit': 'head'}, 'head', 'fresh')

    def test_rejectsOldPairOnSameCommit(self):
        record = {'commit': 'head', 'buildId': 'old', 'variants': {k: [1] for k in VARIANTS}}
        with self.assertRaisesRegex(ValueError, 'A23'):
            check_graph(record, record, 'head', 'fresh')
        check_graph(record, record, 'head', 'old')


if __name__ == '__main__':
    unittest.main()
