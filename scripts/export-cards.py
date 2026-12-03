"""Export the original PNG artwork as lossless, versioned static PNG cards.

Run from the repository root: python3 scripts/export-cards.py
The source sheets are local-only. For V3 and V4 pass --version, --source and --preview.
"""
import argparse
import hashlib
import json
import shutil
from pathlib import Path
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "design-source/cards"
OUTPUT = ROOT / "static-assets/avalon/cards/v2"
EXPORT_SCALE = 2

# Coordinates include the protruding faction emblem and bottom star ornament.
CARDS = [
    ("03-roles.png", "roles/merlin.png", (62, 14, 414, 515)),
    ("03-roles.png", "roles/percival.png", (420, 14, 738, 515)),
    ("03-roles.png", "roles/loyal-servant.png", (743, 14, 1065, 515)),
    ("03-roles.png", "roles/assassin.png", (1070, 14, 1406, 515)),
    ("03-roles.png", "roles/morgana.png", (22, 519, 299, 1032)),
    ("03-roles.png", "roles/mordred.png", (302, 519, 581, 1032)),
    ("03-roles.png", "roles/oberon.png", (583, 519, 855, 1032)),
    ("03-roles.png", "roles/minion.png", (856, 519, 1132, 1032)),
    ("03-roles.png", "back/role-back.png", (1136, 526, 1435, 1032)),
    ("01-actions.png", "actions/mission-success.png", (128, 7, 505, 531)),
    ("01-actions.png", "actions/mission-fail.png", (535, 7, 913, 531)),
    ("01-actions.png", "actions/approve.png", (943, 7, 1320, 531)),
    ("01-actions.png", "actions/reject.png", (128, 528, 505, 1041)),
    ("01-actions.png", "back/action-back.png", (535, 533, 913, 1041)),
    ("02-special.png", "special/lady-of-the-lake.png", (120, 6, 508, 532)),
    ("02-special.png", "special/assassinate.png", (531, 6, 915, 532)),
    ("02-special.png", "special/good-victory.png", (939, 6, 1324, 532)),
    ("02-special.png", "special/evil-victory.png", (120, 528, 508, 1043)),
    ("02-special.png", "special/generic-emblem.png", (939, 528, 1324, 1043)),
]


V3_SOURCE_SIZE = (4344, 3258)
V3_SOURCE_HASH = "c9ae7bdcd44eed9a92d301ca59a9bdfadbb38f829dba30b0d94f863c6bdec7a5"
# Pillow boxes are left/top inclusive and right/bottom exclusive. Each box keeps
# the complete anti-aliased gold outline, including the original rounded corners.
V3_CARDS = [
    ("roles/merlin.png", (156, 478, 959, 1719)),
    ("roles/percival.png", (994, 479, 1761, 1719)),
    ("roles/loyal-servant.png", (1790, 480, 2557, 1719)),
    ("special/lady-of-the-lake.png", (2590, 478, 3354, 1719)),
    ("roles/assassin.png", (3388, 478, 4187, 1720)),
    ("roles/morgana.png", (156, 1773, 959, 3015)),
    ("roles/mordred.png", (993, 1773, 1761, 3015)),
    ("roles/oberon.png", (1790, 1773, 2556, 3015)),
    ("roles/minion.png", (2588, 1772, 3354, 3015)),
    ("back/role-back.png", (3396, 1773, 4188, 3022)),
]


def save_card(card, destination):
    if destination.suffix.lower() != ".png" or card.mode not in ("RGB", "RGBA"):
        raise ValueError(f"Card must remain RGB/RGBA PNG: {destination} {card.mode}")
    card.save(destination, "PNG", optimize=True, compress_level=9)
    with Image.open(destination) as decoded:
        if decoded.mode != card.mode or decoded.size != card.size or decoded.tobytes() != card.tobytes():
            raise ValueError(f"Lossless round-trip check failed: {destination}")


def comparison(native, enlarged, name):
    """A native crop and B 2x PNG, displayed at their actual pixel dimensions.

    These review-only images are never used as production export sources.
    """
    directory = SOURCE / "export-ab-v2"
    destination = directory / "native" / name
    destination.parent.mkdir(parents=True, exist_ok=True)
    save_card(native, destination)
    sheet = Image.new("RGB", (native.width + enlarged.width + 60, enlarged.height + 70), "#101713")
    draw = ImageDraw.Draw(sheet)
    draw.text((12, 12), "A: native crop PNG (1 image px = 1 sheet px)", fill="#f5f1e8")
    draw.text((native.width + 36, 12), "B: 2x LANCZOS PNG (no sharpening)", fill="#f5f1e8")
    sheet.paste(native, (12, 44))
    sheet.paste(enlarged, (native.width + 36, 44))
    sheet.save(directory / (Path(name).stem + "-ab.png"), "PNG", optimize=True, compress_level=9)


def main():
    previews = []
    rows = []
    sources = []
    for filename in sorted({source for source, _, _ in CARDS}):
        with Image.open(SOURCE / filename) as original:
            info = {"source": filename, "width": original.width, "height": original.height,
                    "mode": original.mode, "format": original.format, "bytes": (SOURCE / filename).stat().st_size,
                    "sha256": hashlib.sha256((SOURCE / filename).read_bytes()).hexdigest()}
            if original.format != "PNG" or original.mode not in ("RGB", "RGBA") or original.size != (1448, 1086):
                raise ValueError(f"Source changed; inspect coordinates before exporting: {info}")
            sources.append(info)
            print("SOURCE " + json.dumps(info))
    for source, name, box in CARDS:
        with Image.open(SOURCE / source) as original:
            if not (0 <= box[0] < box[2] <= original.width and 0 <= box[1] < box[3] <= original.height):
                raise ValueError(f"Crop outside original sheet: {name} {box}")
            native = original.crop(box)
        card = native if EXPORT_SCALE == 1 else native.resize(
            (native.width * EXPORT_SCALE, native.height * EXPORT_SCALE), Image.Resampling.LANCZOS)
        # Original boundaries and proportions stay identical; interpolation invents no detail.
        destination = OUTPUT / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        save_card(card, destination)
        size = destination.stat().st_size
        rows.append({"asset": name, "source": source, "crop": list(box),
                     "source_crop_width": native.width, "source_crop_height": native.height,
                     "export_width": card.width, "export_height": card.height, "bytes": size,
                     "format": "PNG", "mode": card.mode,
                     "sha256": hashlib.sha256(destination.read_bytes()).hexdigest()})
        if name in ("roles/merlin.png", "actions/mission-success.png", "back/role-back.png"):
            comparison(native, card, name)
        preview = card.copy()
        preview.thumbnail((220, 340), Image.Resampling.LANCZOS)
        previews.append((name, preview))
    sheet = Image.new("RGB", (5 * 244, 4 * 388), "#101713")
    draw = ImageDraw.Draw(sheet)
    for index, (name, preview) in enumerate(previews):
        x, y = (index % 5) * 244, (index // 5) * 388
        sheet.paste(preview, (x + (244 - preview.width) // 2, y + 8))
        draw.text((x + 8, y + 354), name, fill="#f5f1e8")
    sheet.save(SOURCE / "export-contact-sheet-v2.png", "PNG", optimize=True, compress_level=9)
    report = {"version": "v2", "scale": EXPORT_SCALE, "resampling": "LANCZOS", "sources": sources,
              "assets": rows, "total_bytes": sum(row["bytes"] for row in rows)}
    (OUTPUT.parents[1] / "card-export-v2.json").write_text(json.dumps(report, indent=2) + "\n")
    fields = ["asset", "source_crop_width", "source_crop_height", "export_width", "export_height", "bytes", "format"]
    print(",".join(fields))
    for row in rows:
        print(",".join(str(row[field]) for field in fields))
    print(f"TOTAL: {report['total_bytes']} bytes")


def export_v3(source, preview_path):
    original_hash = hashlib.sha256(source.read_bytes()).hexdigest()
    output = OUTPUT.with_name("v3")
    manifest_path = output.parents[1] / "card-export-v3.json"
    v2 = json.loads(manifest_path.with_name("card-export-v2.json").read_text())
    if output.exists():
        expected = {output / item["asset"] for item in v2["assets"]}
        unexpected = {file for file in output.rglob("*") if file.is_file()} - expected
        if unexpected:
            raise ValueError(f"Unexpected files in V3 output: {sorted(unexpected)}")
    assets = []
    with Image.open(source) as original:
        if (original.format != "PNG" or original.mode != "RGB" or original.size != V3_SOURCE_SIZE
                or original_hash != V3_SOURCE_HASH or original.getexif().get(274, 1) != 1):
            raise ValueError("V3 requires the approved 4344×3258 RGB source PNG")
        origin = {"source": source.name, "width": original.width, "height": original.height,
                  "format": original.format, "mode": original.mode, "bytes": source.stat().st_size,
                  "sha256": original_hash}
        previews = []
        for name, box in V3_CARDS:
            card = original.crop(box)
            destination = output / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            save_card(card, destination)
            assets.append({"asset": name, "source": source.name, "crop": list(box),
                           "source_crop_width": card.width, "source_crop_height": card.height,
                           "export_width": card.width, "export_height": card.height,
                           "format": "PNG", "mode": card.mode, "bytes": destination.stat().st_size,
                           "sha256": hashlib.sha256(destination.read_bytes()).hexdigest()})
            card.thumbnail((290, 440), Image.Resampling.LANCZOS)
            previews.append(card)

    replaced = {name for name, _ in V3_CARDS}
    for item in v2["assets"]:
        name = item["asset"]
        if name in replaced:
            continue
        previous = OUTPUT / name
        if hashlib.sha256(previous.read_bytes()).hexdigest() != item["sha256"]:
            raise ValueError(f"V2 asset does not match its manifest: {name}")
        destination = output / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(previous, destination)
        assets.append({**item, "copied_from": f"cards/v2/{name}"})
    if len(assets) != 19 or len({item["asset"] for item in assets}) != 19:
        raise ValueError("Expected 19 unique V3 assets")

    preview = Image.new("RGB", (1560, 920), "#e1d7c4")
    for index, card in enumerate(previews):
        x, y = index % 5 * 312 + (312 - card.width) // 2, index // 5 * 460 + 10
        preview.paste(card, (x, y))
    preview_path.parent.mkdir(parents=True, exist_ok=True)
    save_card(preview, preview_path)
    report = {"version": "v3", "scale": 1, "resampling": None,
              "sources": [origin, *v2["sources"]], "assets": assets,
              "total_bytes": sum(item["bytes"] for item in assets)}
    manifest_path.write_text(json.dumps(report, indent=2) + "\n")
    for item in assets[:len(V3_CARDS)]:
        print(f'{item["asset"]}: {item["export_width"]}×{item["export_height"]}, {item["bytes"]} bytes')
    print(f'19 assets, {report["total_bytes"]} bytes')


def export_v4(source, preview_path):
    output = OUTPUT.with_name("v4")
    manifest_path = output.parents[1] / "card-export-v4.json"
    v3 = json.loads(manifest_path.with_name("card-export-v3.json").read_text())
    changed = [name for name, _ in V3_CARDS if name != "roles/loyal-servant.png"]
    changed[2:2] = ["roles/loyal-servant-male.png", "roles/loyal-servant-female.png"]
    fallback = "roles/loyal-servant.png"
    male = "roles/loyal-servant-male.png"
    inherited = [item for item in v3["assets"] if item["asset"] not in {*changed, fallback}]
    copies = {}
    assets = []
    previews = []
    for name in [*changed, fallback]:
        original = source / (male if name == fallback else name)
        with Image.open(original) as card:
            card.load()
            if card.format != "PNG" or card.mode != "RGB" or card.getexif().get(274, 1) != 1:
                raise ValueError(f"Expected an upright RGB PNG: {original}")
            assets.append({"asset": name, "source": original.relative_to(source).as_posix(),
                           "export_width": card.width, "export_height": card.height,
                           "format": "PNG", "mode": "RGB", "bytes": original.stat().st_size,
                           "sha256": hashlib.sha256(original.read_bytes()).hexdigest()})
            if name != fallback:
                card.thumbnail((240, 384), Image.Resampling.LANCZOS)
                previews.append(card.copy())
        copies[name] = original
    for item in inherited:
        name = item["asset"]
        previous = OUTPUT.with_name("v3") / name
        if hashlib.sha256(previous.read_bytes()).hexdigest() != item["sha256"]:
            raise ValueError(f"V3 asset does not match its manifest: {name}")
        assets.append({**item, "copied_from": f"cards/v3/{name}"})
        copies[name] = previous
    if len(changed) != 11 or len(inherited) != 9 or len(copies) != 21:
        raise ValueError("Expected 11 source files, one compatibility alias, and 9 inherited cards")
    unexpected = {file for file in output.rglob("*") if file.is_file()} - {output / name for name in copies}
    if unexpected:
        raise ValueError(f"Unexpected files in V4 output: {sorted(unexpected)}")
    for name, original in copies.items():
        destination = output / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(original, destination)
    if preview_path:
        preview = Image.new("RGB", (1536, 808), "#e1d7c4")
        for index, card in enumerate(previews):
            x, y = index % 6 * 256 + (256 - card.width) // 2, index // 6 * 404 + 10
            preview.paste(card, (x, y))
        preview_path.parent.mkdir(parents=True, exist_ok=True)
        save_card(preview, preview_path)
    report = {"version": "v4", "source_directory": source.name, "base_version": "v3",
              "assets": assets, "total_bytes": sum(item["bytes"] for item in assets)}
    manifest_path.write_text(json.dumps(report, indent=2) + "\n")
    print(f'11 original PNGs, 1 compatibility alias, 9 unchanged: {report["total_bytes"]} bytes')


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", choices=("v2", "v3", "v4"), default="v2")
    parser.add_argument("--source", type=Path)
    parser.add_argument("--preview", type=Path)
    args = parser.parse_args()
    if args.version == "v3":
        if args.source is None or args.preview is None:
            parser.error("V3 requires --source and --preview")
        export_v3(args.source, args.preview)
    elif args.version == "v4":
        if args.source is None or not args.source.is_dir():
            parser.error("V4 requires --source pointing to the final PNG directory")
        export_v4(args.source, args.preview)
    else:
        main()
