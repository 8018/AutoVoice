"""Ground Rex climate predictions in explicit spans. Never execute unparsed fragments."""
import re

DIGITS = str.maketrans("零一二三四五六七八九两", "01234567892")
MODE = {"制冷": "cool", "制热": "heat", "送风": "vent", "自动": "auto"}
ZONES = {"主驾": "driver", "副驾": "passenger", "双区": "both"}
QUERY = {"温度": "temperature", "多少度": "temperature", "风量": "fan", "几档": "fan",
         "模式": "mode", "循环": "circulation", "风向": "airflow", "前挡": "front_defrost",
         "后挡": "rear_defrost", "同步": "sync", "开着": "power"}


def normalize(text):
    text = re.sub(r"[\s。！？!?]", "", text).translate(DIGITS)
    return re.sub(r"(\d?)十(\d?)", lambda m: (m[1] or "1") + (m[2] or "0"), text)


def parse(text):
    text = normalize(text)
    if re.search("别|不许|不用|不想|不能|不要|不是|别再|没让|没说|取消|导航|去往|带我|车窗|如果|假如|怎么|为什么|天气|明天|昨天", text):
        return []
    if re.search(r"\d[.点]\d", text):
        return []
    result = []

    def add(op, value, zone=None):
        result.append({"op": op, "value": value, **({"zone": zone} if zone else {})})

    for part in re.split(r"[,，、；;]|然后|并且|同时|再把|(?<=度)(?=风量|主驾|副驾)", text):
        if not part:
            continue
        zone = next((v for k, v in ZONES.items() if k in part), None)
        if re.search("多少|几档|查询|什么模式|状态|了吗|开着吗|是多少|现在.*吗", part):
            add("query", next((v for k, v in QUERY.items() if k in part), "status"), zone)
            continue
        part = re.sub("麻烦|请|帮我|给我|为我|1下|一下|把|将|现在|车内|的|再|驾驶位|座位", "", part)
        part = re.sub("主驾|副驾", "", part)
        if "同步" not in part:
            part = part.replace("双区", "")
        start = len(result)
        while part:
            old = part
            switch = re.match(r"打开|开启|启动|开|关闭|关掉|关", part)
            state = "off" if switch and "关" in switch[0] else "on"
            if switch:
                part = part[switch.end():]
            if part.startswith("空调"):
                part = part[2:]
                if not part or part.startswith(("打开", "关闭", "关掉", "开启", "开", "关")):
                    if not switch and not part:
                        return []
                    add("power", "off" if "关" in part else state)
                    part = re.sub("^(打开|关闭|关掉|开启|开|关)", "", part)
                    continue
                if switch and not part.startswith(("自动", "双区", "前", "后")):
                    add("power", state)
            part = re.sub(r"^(?:切换[到为成]?|(?:换|设置|调节|调|设)?(?:到|至|为|成))", "", part)
            if m := re.match(r"(前|后)(?:挡风玻璃|档风玻璃|挡风|挡|档|窗)?除[雾霜]", part):
                add("front_defrost" if m[1] == "前" else "rear_defrost", state)
            elif m := re.match(r"(?:双区|温度)?同步", part):
                add("sync", state)
            elif m := re.match(r"(制冷|制热|送风|自动)(?:空调|模式)?", part):
                if state == "off":
                    return []
                add("mode", MODE[m[1]])
            elif m := re.match(r"([内外])循环(?:模式)?", part):
                if state == "off":
                    return []
                add("circulation", "inside" if m[1] == "内" else "outside")
            elif m := re.match(r"(?:风向)?(?:吹[脸脚窗])+", part):
                add("airflow", "_".join(v for k, v in zip("脸脚窗", ("face", "feet", "glass")) if k in m[0]))
            elif m := re.match(r"(风量|风速|风力|风|温度)?(?:调|设|设置)?(?:为|到|至|成)?(\d+|最[高低大小])([档挡度])?", part):
                fan = bool((m[1] or "").startswith("风") or m[3] in ("档", "挡"))
                if not (m[1] or m[3]) or (fan and m[3] == "度"):
                    return []
                lo, hi = (1, 7) if fan else (16, 32)
                value = int(m[2]) if m[2].isdigit() else (hi if m[2][-1] in "高大" else lo)
                if not lo <= value <= hi:
                    return []
                add("fan" if fan else "temperature", value, None if fan else zone)
            elif m := re.match(r"(风量|风速|风力|风|温度)?(?:调|升|降)?(高|低|大|小|加|减|升|降)(?:1?点|(\d+)(度|档|挡)?)?", part):
                fan = (m[1] or "").startswith("风") or m[4] in ("档", "挡")
                if not (fan or m[1] or m[4] or "空调" in text):
                    return []
                delta = int(m[3] or 1) * (1 if m[2] in "高大加升" else -1)
                if not 1 <= abs(delta) <= (6 if fan else 16):
                    return []
                add("adjust_fan" if fan else "adjust_temperature", delta, None if fan else zone)
            elif m := re.match(r"(?:我|感觉|觉得|这里|车里)*(?:有点|有1点|太|好|很)(冷|热)了?", part):
                add("adjust_temperature", 1 if m[1] == "冷" else -1, zone)
            else:
                return []
            part = part[m.end():]
            if part == old:
                return []
        if len(result) == start:
            return []
    return result if len(result) <= 8 else []


def infer(model, text):
    # Accept the current wake phrase and prefixes from older clients.
    # Strip only a leading wake phrase, never words inside a negated command.
    text = re.sub(r"^\s*(?:小麦[\s，,、]*小麦|你好[\s，,、]*(?:麦麦|飞飞|菲菲))[\s，,。！？!?、]*", "", text)
    text = text.strip().rstrip("。！？!?").rstrip()
    if not text:
        return {}
    # Both the closed grammar and model confidence are mandatory. Avoid occupying
    # the single inference worker when no supported action can be constructed.
    actions = parse(text)
    if not actions:
        return {}
    scores = model.scores(text)
    confidence = max(scores[:-2])
    if confidence < 0.45 or confidence <= max(scores[-2:]):
        return {}
    return {"confidence": confidence, "actions": actions}
