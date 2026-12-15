"""Configure upstream v0.6.0 for bundled V15 and local imports."""
import json
import pathlib
import sys
import re

root = pathlib.Path(sys.argv[1])
catalog_path = root / "firmwares.json"
catalog = json.loads(catalog_path.read_text())
stock = next(f for f in catalog["firmwares"] if f["id"] == "mvave" and f.get("byo"))
v15 = next(f for f in catalog["firmwares"] if f["id"] == "mvave-v15")
v15.update(package="./FM-1_015.fwsc", about="Official M-VAVE V15 recovery firmware, bundled locally under Apache-2.0. No Internet required.")
for k in ("hub", "installer", "manifest", "embedded"):
    v15.pop(k, None)
catalog["firmwares"] = [v15, stock]
catalog["default"] = "mvave-v15"
catalog_path.write_text(json.dumps(catalog))
main = root / "main.js"
code = main.read_text()
old = 'DEVICE === "fm1"\n  ? await Promise.race'
assert old in code, "Unexpected upstream catalog loader"
code = code.replace(old, 'false\n  ? await Promise.race', 1)
main.write_text("// FM1-RM: modified to disable remote catalog discovery.\n" + code)
page = root / "index.html"
html = page.read_text()
html = html.replace('<title>FM-1 Emulator</title>', '<title>FM1-RM Offline</title>')
html = html.replace('click Start to boot', 'Offline V15 ready - tap Start')
html = html.replace('Open .fwsc…', 'Load Firmware (.fwsc)')
html = html.replace('</head>', '''<style>
/* FM1-RM: restore controls hidden by upstream embedded mode. */
[data-embed] #fwlabel, [data-embed] .file { display: inline-flex !important; }
[data-embed] #about, [data-embed] #bankname, [data-embed] .side .eyebrow { display: block !important; }
[data-embed] .save-box { display: flex !important; }
[data-embed] .side .box { min-width: 0; }
[data-embed] #update-firmware, [data-embed] .embed-only, [data-embed] header.site { display: none !important; }
.fm1rm-toolbar { display: flex; flex-wrap: wrap; gap: 12px; align-items: center; padding: 8px; }
.fm1rm-toolbar button { padding: 10px 16px; }
</style></head>''')
html = html.replace('<body>', '''<body>
<div class="fm1rm-toolbar"><strong>FM1-RM 0.2.1 · OFFLINE</strong>
<button type="button" onclick="document.getElementById('open').click()">Load Firmware</button>
<button type="button" onclick="document.getElementById('fwlabel').scrollIntoView({block:'center'})">Firmware / Saves</button>
<a href="M-VAVE-NOTICES.md">Firmware licenses</a>
</div>''')
assert 'id="open"' in html and 'id="fwlabel"' in html and 'save-box' in html
page.write_text(html)
notices = (root / "M-VAVE-NOTICES.md").read_text()
license_text = notices.split("<summary>Apache License 2.0</summary>",1)[1].split("```text",1)[1].split("```",1)[0].strip()
(root / "Apache-2.0.txt").write_text(license_text + "\n")
