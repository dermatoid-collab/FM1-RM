"""Preserve upstream full UI and catalog; bundle stock V15 as an optional local package."""
import json
import pathlib
import sys
root = pathlib.Path(sys.argv[1])
p = root / "firmwares.json"
catalog = json.loads(p.read_text())
v15 = next(f for f in catalog["firmwares"] if f["id"] == "mvave-v15")
v15["package"] = "./FM-1_015.fwsc"
for k in ("hub", "installer", "manifest", "embedded"):
    v15.pop(k, None)
catalog["default"] = "mvave-v15"
p.write_text(json.dumps(catalog))
notices = (root / "M-VAVE-NOTICES.md").read_text()
license_text = notices.split("<summary>Apache License 2.0</summary>",1)[1].split("```text",1)[1].split("```",1)[0].strip()
(root / "Apache-2.0.txt").write_text(license_text + "\n")
