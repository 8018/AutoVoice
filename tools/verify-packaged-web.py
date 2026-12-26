"""Check Vite entrypoints inside the two deliverable Spring Boot archives."""
from html.parser import HTMLParser
from io import BytesIO
from pathlib import Path
from zipfile import ZipFile


class Entry(HTMLParser):
    def __init__(self):
        super().__init__()
        self.assets = set()

    def handle_starttag(self, tag, attrs):
        attr = dict(attrs)
        if tag == "script" and "src" in attr:
            self.assets.add(attr["src"])
        if tag == "link" and attr.get("rel") in ("stylesheet", "modulepreload"):
            self.assets.add(attr["href"])


def verify(archive, prefix):
    entry = Entry()
    entry.feed(archive.read(prefix + "index.html").decode("utf8"))
    if not any(path.endswith(".js") for path in entry.assets):
        raise ValueError(f"{prefix}index.html has no JavaScript entrypoint")
    for path in entry.assets:
        if not archive.read(prefix + path.removeprefix("./")):
            raise ValueError(f"Empty packaged asset {path}")
    print(f"{prefix} verified {len(entry.assets)} assets")


if __name__ == "__main__":
    server = Path(__file__).resolve().parents[1] / "AutoVoiceServer"
    with ZipFile(server / "skill-manager/build/libs/skill-manager.jar") as manager:
        verify(manager, "BOOT-INF/classes/static/skill-manager/")
    with ZipFile(server / "app/build/libs/app.jar") as app:
        with ZipFile(BytesIO(app.read("BOOT-INF/lib/telemetry-plain.jar"))) as telemetry:
            verify(telemetry, "static/telemetry/")
