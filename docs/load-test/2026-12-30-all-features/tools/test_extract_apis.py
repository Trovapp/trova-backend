"""extract_apis.py 시험(표준 라이브러리만). python -m unittest test_extract_apis"""
import tempfile
import unittest
from pathlib import Path

import extract_apis as ex

HEAD = "package x;\n@RestController\n@RequestMapping(\"/api/things\")\nclass ThingController {\n"


def run(body):
    ex.PROBLEMS.clear()
    with tempfile.TemporaryDirectory() as d:
        Path(d, "ThingController.java").write_text(HEAD + body + "}\n", encoding="utf-8")
        return {a["key"] for a in ex.collect(d)}, list(ex.PROBLEMS)


class ExtractApisTest(unittest.TestCase):
    def test_한_줄_매핑을_읽는다(self):
        keys, problems = run('    @GetMapping("/{id}")\n    Thing one(@PathVariable long id) { return null; }\n')
        self.assertEqual(keys, {"GET /api/things/{id}"})
        self.assertEqual(problems, [])

    def test_여러_줄_매핑의_경로를_읽는다(self):
        keys, problems = run('    @GetMapping(\n            "/hidden")\n    Thing hidden() { return null; }\n')
        self.assertEqual(keys, {"GET /api/things/hidden"})
        self.assertEqual(problems, [])

    def test_완전한_이름의_매핑을_읽는다(self):
        keys, _ = run('    @org.springframework.web.bind.annotation.PostMapping("/x")\n    Thing x() { return null; }\n')
        self.assertEqual(keys, {"POST /api/things/x"})

    def test_여러_줄_params와_produces를_읽는다(self):
        keys, _ = run('    @GetMapping(value = "/s",\n        params = "rev",\n        produces = MediaType.TEXT_EVENT_STREAM_VALUE)\n    Thing s() { return null; }\n')
        self.assertEqual(keys, {"GET /api/things/s [rev] [sse]"})

    def test_같은_키를_두_메서드가_만들면_겹침으로_알린다(self):
        keys, problems = run('    @GetMapping\n    Thing a() { return null; }\n    @GetMapping("")\n    Thing b() { return null; }\n')
        self.assertEqual(keys, {"GET /api/things"})
        self.assertTrue(any(p.startswith("겹침") for p in problems))

    def test_괄호를_닫지_못하면_알린다(self):
        _, problems = run('    @GetMapping(\n        "/broken"\n')
        self.assertTrue(any(p.startswith("괄호를 닫지 못한") for p in problems))


if __name__ == "__main__":
    unittest.main()
