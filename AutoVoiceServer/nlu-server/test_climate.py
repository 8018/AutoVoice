import json
from pathlib import Path
import unittest

from climate import parse, infer


class ClimateTest(unittest.TestCase):
    def test_non_command_does_not_queue_behind_model(self):
        import threading
        from http.client import HTTPConnection
        from concurrent.futures import ThreadPoolExecutor
        from serve import Handler, NluServer, SerialModel

        busy, resume = threading.Event(), threading.Event()
        class Model:
            def scores(self,text):
                busy.set()
                if not resume.wait(5):
                    raise TimeoutError()
                return [.9,.05,.01]

        with NluServer(("127.0.0.1",0),Handler) as server:
            server.model = SerialModel(Model())
            worker = threading.Thread(target=server.serve_forever,daemon=True)
            worker.start()

            def call(text):
                conn = HTTPConnection(*server.server_address,timeout=3)
                try:
                    conn.request("POST","/infer",json.dumps({"text":text}))
                    return json.loads(conn.getresponse().read())
                finally:
                    conn.close()

            try:
                with ThreadPoolExecutor(1) as pool:
                    command = pool.submit(call,"打开空调")
                    try:
                        self.assertTrue(busy.wait(2))
                        self.assertEqual(call("讲故事"),{})
                        self.assertFalse(command.done())
                    finally:
                        resume.set()
                    self.assertEqual(command.result()["actions"],[{"op":"power","value":"on"}])
            finally:
                server.shutdown()
                worker.join()

    def test_no_inference_for_non_commands_and_no_action_without_confidence(self):
        class LowConfidence:
            calls = 0
            def scores(self, text):
                self.calls += 1
                return [.2,.3,.5]

        model = LowConfidence()
        for text in ("讲一个关于小猫的故事", "不要打开空调", "空调调到一百度", "导航到机场"):
            self.assertEqual(infer(model,text), {})
        self.assertEqual(model.calls,0)
        self.assertEqual(infer(model,"空调调到二十六度"), {})
        self.assertEqual(model.calls,1)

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
