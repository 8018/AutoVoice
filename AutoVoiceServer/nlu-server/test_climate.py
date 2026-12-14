import json
from pathlib import Path
import unittest

from climate import parse, infer


class ClimateTest(unittest.TestCase):
    def test_wake_prefix_only_at_start(self):
        class Model:
            def scores(self, text):
                self.seen = text
                return [.9, .05, .01]

        model = Model()
        for text in ("你好麦麦打开空调", "你好，麦麦，打开空调", "小麦小麦，打开空调。", "小麦小麦打开空调", " 小麦，小麦！ 打开空调", "你好菲菲，打开空调"):
            self.assertEqual(infer(model, text)["actions"], [{"op": "power", "value": "on"}])
            self.assertEqual(model.seen, "打开空调")
        for text in ("你好麦麦。", "你好麦麦，别打开空调", "小麦小麦。", "不要小麦小麦打开空调", "小麦小麦，别打开空调", "小麦小麦，导航到空调城"):
            self.assertFalse(infer(model, text))

    def test_ordered_contract(self):
        fixture = json.loads(Path("../../shared/fixtures/climate-apply.json").read_text(encoding="utf8"))
        self.assertEqual(parse("打开空调，调到二十三度，风量三档"), json.loads(fixture["slots"]["actions"]["value"]))

    def test_slots(self):
        for text, op, value in [
            ("关闭空调", "power", "off"), ("空调调高两度", "adjust_temperature", 2),
            ("我有点热", "adjust_temperature", -1), ("空调温度调到最低", "temperature", 16),
            ("风小一点", "adjust_fan", -1), ("风量调到最大", "fan", 7),
            ("切换到制热模式", "mode", "heat"), ("打开自动空调", "mode", "auto"),
            ("打开前挡除雾", "front_defrost", "on"), ("关闭后挡除雾", "rear_defrost", "off"),
            ("切换到内循环", "circulation", "inside"), ("吹脸吹脚", "airflow", "face_feet"),
            ("打开双区同步", "sync", "on"), ("空调现在多少度", "query", "temperature")
        ]:
            with self.subTest(text=text):
                self.assertEqual(parse(text), [{"op": op, "value": value}])
        self.assertEqual(parse("副驾温度调到二十四度")[0]["zone"], "passenger")

    def test_rejections(self):
        for text in ["不要打开空调", "导航到空调城", "空调调到40度", "打开空调，风量九档",
                     "打开空调，打开车窗", "风量0档", "空调23.5度", "打开空调，未知"]:
            self.assertFalse(parse(text), text)
        for scores in [[.2, .1, .1], [.75, .85, .1]]:
            model = type("Stub", (), {"scores": lambda self, text: scores})()
            self.assertFalse(infer(model, "打开空调"))

    @unittest.skipUnless(Path("rex.ort").exists(), "offline model not built")
    def test_real_cpu_model(self):
        from classifier import Classifier
        model = Classifier()
        for text in ["打开空调。", "你好麦麦，打开空调", "小麦小麦，打开空调。", "小麦小麦打开空调"]:
            self.assertEqual(infer(model, text).get("actions"), [{"op": "power", "value": "on"}], text)
        for text in ["打开空调", "打开空调，23度，风量三档", "副驾调到24度", "风小一点", "我有点冷", "吹脸吹脚", "吹窗"]:
            self.assertTrue(infer(model, text), text)
        for text in ["导航到北京", "打开车窗", "讲个笑话", "不要打开空调"]:
            self.assertFalse(infer(model, text), text)
