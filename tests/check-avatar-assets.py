"""Check that all five offline models can resolve their model/texture/motion assets."""
import json
from pathlib import Path

root = Path(__file__).resolve().parents[1] / "app/src/main/assets/assistant"
manifests = sorted((root / "live2d").glob("*/*.model*.json"))
assert len(manifests) == 5, f"Expected five models, found {len(manifests)}"
count = 0
for manifest in manifests:
    data = json.loads(manifest.read_text(encoding="utf-8"))
    refs = data.get("FileReferences", data)
    candidates = []
    for key in ("Moc", "Physics", "Pose", "model", "physics", "pose"):
        if isinstance(refs.get(key), str):
            candidates.append(refs[key])
    candidates.extend(refs.get("Textures", refs.get("textures", [])))
    for entries in refs.get("Motions", refs.get("motions", {})).values():
        for item in entries:
            path = item.get("File", item.get("file"))
            if path:
                candidates.append(path)
    for item in refs.get("Expressions", refs.get("expressions", [])):
        path = item.get("File", item.get("file"))
        if path:
            candidates.append(path)
    for relative in candidates:
        asset = (manifest.parent / relative).resolve()
        assert asset.is_relative_to(root.resolve()), f"Asset escapes bundle: {relative}"
        assert asset.is_file(), f"Missing asset for {manifest.parent.name}: {relative}"
        count += 1
print(f"PASS: all five model manifests resolve {count} bundled assets.")
