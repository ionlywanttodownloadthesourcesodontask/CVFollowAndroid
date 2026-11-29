#!/usr/bin/env python3
"""Make a print-ready PDF of AprilTags at an exact physical size.

Tags are drawn as vector squares (no image scaling or blurring), using the tag patterns from the
vendored AprilTag source, laid out the same way as AprilTag's own apriltag_to_image().

Examples:
    python tools/make_tag_pdf.py --ids 0 --size-cm 15
    python tools/make_tag_pdf.py --ids 1-4 --size-cm 8 --paper a4

Print at 100% / "Actual size" (not "Fit to page"), then check the 10 cm scale bar with a ruler
and measure the printed black square: that measurement is the tag size to enter in the app.
"""

import argparse
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_FAMILY = ROOT / "app/src/main/cpp/apriltag/tag36h11.c"
PAPERS_CM = {"letter": (21.59, 27.94), "a4": (21.0, 29.7)}
PT_PER_CM = 72 / 2.54


def load_family(path):
    """Reads codes and bit layout from an AprilTag family .c file."""
    src = Path(path).read_text()

    def num(name):
        return int(re.search(rf"tf->{name}\s*=\s*(\d+)", src).group(1))

    table = re.search(r"codedata\[\d+\]\s*=\s*\{(.*?)\};", src, re.S).group(1)
    codes = [int(v, 16) for v in re.findall(r"0x([0-9a-fA-F]+)", table)]
    nbits = num("nbits")
    bit_x = [int(re.search(rf"tf->bit_x\[{i}\]\s*=\s*(-?\d+)", src).group(1)) for i in range(nbits)]
    bit_y = [int(re.search(rf"tf->bit_y\[{i}\]\s*=\s*(-?\d+)", src).group(1)) for i in range(nbits)]
    reversed_border = re.search(r"tf->reversed_border\s*=\s*(\w+)", src).group(1) == "true"
    name = re.search(r'tf->name\s*=\s*strdup\("(\w+)"\)', src).group(1)
    return dict(name=name, codes=codes, nbits=nbits, bit_x=bit_x, bit_y=bit_y,
                total_width=num("total_width"), width_at_border=num("width_at_border"),
                reversed_border=reversed_border)


def tag_cells(fam, tag_id):
    """Grid of 0 (black) / 1 (white) cells, exactly as apriltag_to_image() builds it."""
    tw, wab = fam["total_width"], fam["width_at_border"]
    im = [[0] * tw for _ in range(tw)]
    wbw = wab + (0 if fam["reversed_border"] else 2)
    wbs = (tw - wbw) // 2
    for i in range(wbw - 1):
        im[wbs][wbs + i] = 1
        im[wbs + i][tw - 1 - wbs] = 1
        im[tw - 1 - wbs][wbs + i + 1] = 1
        im[wbs + 1 + i][wbs] = 1
    bs = (tw - wab) // 2
    code = fam["codes"][tag_id]
    for i in range(fam["nbits"]):
        if code & (1 << (fam["nbits"] - i - 1)):
            im[fam["bit_y"][i] + bs][fam["bit_x"][i] + bs] = 1
    return im


def parse_ids(text):
    ids = []
    for part in text.split(","):
        a, _, b = part.partition("-")
        ids += list(range(int(a), int(b or a) + 1))
    return ids


class Pdf:
    """Just enough PDF to draw filled rectangles, lines and Helvetica text."""

    def __init__(self, width_pt, height_pt):
        self.w, self.h = width_pt, height_pt
        self.pages = []

    def add_page(self, ops):
        self.pages.append("\n".join(ops))

    def save(self, path):
        objs = ["<< /Type /Catalog /Pages 2 0 R >>", None,
                "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
        kids = []
        for content in self.pages:
            data = content.encode("latin-1")
            objs.append(f"<< /Length {len(data)} >>\nstream\n{content}\nendstream")
            objs.append(f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 {self.w:.2f} {self.h:.2f}] "
                        f"/Resources << /Font << /F1 3 0 R >> >> /Contents {len(objs)} 0 R >>")
            kids.append(f"{len(objs)} 0 R")
        objs[1] = f"<< /Type /Pages /Kids [{' '.join(kids)}] /Count {len(kids)} >>"
        out = bytearray(b"%PDF-1.4\n")
        offsets = []
        for i, o in enumerate(objs, start=1):
            offsets.append(len(out))
            out += f"{i} 0 obj\n{o}\nendobj\n".encode("latin-1")
        xref = len(out)
        out += f"xref\n0 {len(objs) + 1}\n0000000000 65535 f \n".encode()
        out += "".join(f"{o:010d} 00000 n \n" for o in offsets).encode()
        out += f"trailer\n<< /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
        Path(path).write_bytes(bytes(out))


def text(x, y, size, s):
    s = s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
    return f"BT /F1 {size} Tf {x:.2f} {y:.2f} Td ({s}) Tj ET"


def make_pdf(fam, ids, size_cm, paper, out):
    pw_cm, ph_cm = PAPERS_CM[paper]
    pdf = Pdf(pw_cm * PT_PER_CM, ph_cm * PT_PER_CM)
    cell_cm = size_cm / fam["width_at_border"]
    tag_cm = cell_cm * fam["total_width"]  # includes the white quiet zone
    margin, gap, label_h, footer_h = 1.2, 1.0, 0.9, 2.5
    cols = max(1, int((pw_cm - 2 * margin + gap) // (tag_cm + gap)))
    rows = max(1, int((ph_cm - 2 * margin - footer_h + gap) // (tag_cm + label_h + gap)))
    if tag_cm > pw_cm - 2 * margin or tag_cm + label_h > ph_cm - 2 * margin - footer_h:
        raise SystemExit(f"A {size_cm} cm tag doesn't fit on {paper} paper with margins.")
    pt = PT_PER_CM

    for start in range(0, len(ids), cols * rows):
        ops = []
        for n, tag_id in enumerate(ids[start:start + cols * rows]):
            r, c = divmod(n, cols)
            x0 = margin + c * (tag_cm + gap)
            top = ph_cm - margin - r * (tag_cm + label_h + gap)  # cm from bottom
            cells = tag_cells(fam, tag_id)
            ops.append("0 g")
            for y, row in enumerate(cells):
                for x, v in enumerate(row):
                    if v == 0:  # black cell; paper is the white
                        ops.append(f"{(x0 + x * cell_cm) * pt:.3f} {(top - (y + 1) * cell_cm) * pt:.3f} "
                                   f"{cell_cm * pt + 0.05:.3f} {cell_cm * pt + 0.05:.3f} re f")
            # Light cut guide around the white quiet zone.
            ops.append(f"0.75 G 0.5 w {x0 * pt:.2f} {(top - tag_cm) * pt:.2f} {tag_cm * pt:.2f} {tag_cm * pt:.2f} re S")
            ops.append("0 g " + text(x0 * pt, (top - tag_cm - 0.6) * pt, 10,
                                     f"{fam['name']}  ID {tag_id}  -  black square {size_cm:g} cm"))
        # 10 cm scale bar to check the printer didn't rescale.
        y = margin + 1.2
        ops.append(f"0 G 1.5 w {margin * pt:.2f} {y * pt:.2f} m {(margin + 10) * pt:.2f} {y * pt:.2f} l S")
        for k in range(11):
            tick = 0.4 if k % 5 == 0 else 0.2
            ops.append(f"0.75 w {(margin + k) * pt:.2f} {y * pt:.2f} m {(margin + k) * pt:.2f} {(y + tick) * pt:.2f} l S")
        ops.append(text(margin * pt, (y - 0.6) * pt, 9,
                        "This bar must measure exactly 10.0 cm. If not, print at 100% / Actual size (not Fit to page)."))
        ops.append(text(margin * pt, (y - 1.05) * pt, 9,
                        "Measure the printed black square edge to edge and enter that as the tag size in the app."))
        pdf.add_page(ops)
    pdf.save(out)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--ids", default="0", help="tag IDs, e.g. 0 or 0-3 or 0,5,7")
    ap.add_argument("--size-cm", type=float, default=15.0, help="edge length of the black square")
    ap.add_argument("--paper", choices=PAPERS_CM, default="letter")
    ap.add_argument("--family", default=str(DEFAULT_FAMILY), help="AprilTag family .c file")
    ap.add_argument("--out", help="output PDF path")
    a = ap.parse_args()
    fam = load_family(a.family)
    ids = parse_ids(a.ids)
    bad = [i for i in ids if not 0 <= i < len(fam["codes"])]
    if bad:
        raise SystemExit(f"IDs out of range for {fam['name']} (0-{len(fam['codes']) - 1}): {bad}")
    out = a.out or ROOT / f"print/{fam['name']}_id{a.ids.replace(',', '_')}_{a.size_cm:g}cm_{a.paper}.pdf"
    Path(out).parent.mkdir(parents=True, exist_ok=True)
    make_pdf(fam, ids, a.size_cm, a.paper, out)
    print(f"Wrote {out}")


if __name__ == "__main__":
    main()
