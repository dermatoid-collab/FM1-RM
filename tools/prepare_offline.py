"""Configure the bundled upstream UI for local firmware imports only."""
import json
import pathlib
import sys

root = pathlib.Path(sys.argv[1])
catalog_path = root / "firmwares.json"
catalog = json.loads(catalog_path.read_text())
stock = next(f for f in catalog["firmwares"] if f["id"] == "mvave" and f.get("byo"))
catalog["firmwares"] = [stock]
catalog["default"] = "mvave"
catalog_path.write_text(json.dumps(catalog))
main = root / "main.js"
code = main.read_text()
old = 'DEVICE === "fm1"\n  ? await Promise.race'
assert old in code, "Unexpected upstream catalog loader"
code = code.replace(old, 'false\n  ? await Promise.race', 1)
main.write_text(code)
page = root / "index.html"
html = page.read_text()
html = html.replace('<title>FM-1 Emulator</title>', '<title>FM1-RM Offline</title>')
html = html.replace('click Start to boot', 'Offline: open a local .fwsc firmware file')
page.write_text(html)
