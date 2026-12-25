#!/usr/bin/env python3
#
#  Copyright © 2026 Manhhao.
#  SPDX-License-Identifier: GPL-3.0-or-later
#
"""Reference for the on-device OCR pipeline (features/pdf/ocr), from the Hoshi Reader iOS port.

Uses the same models, params.json and processing with onnxruntime, so it catches channel order,
normalization and geometry bugs in the Kotlin code. Keep the two in sync.

Needs numpy, onnxruntime, pillow and pypdfium2. A pack directory holds det.onnx, rec.onnx, dict.txt
and params.json.

  ocr-reference.py render FIXTURES_DIR IMAGES_DIR     <name>.pdf -> <name>.p<N>.png, 2048 px long side
  ocr-reference.py run PACK_DIR IMAGES_DIR OUT_DIR    <name>.png -> <name>.json
  ocr-reference.py compare ANDROID_DIR REFERENCE_DIR [--truth FIXTURES_DIR]

OcrDeviceTest writes ANDROID_DIR from the same images.
"""

import argparse
import json
import math
import sys
import time
from collections import deque
from pathlib import Path

import numpy as np
import onnxruntime as ort
from PIL import Image

RENDER_LONG_SIDE = 2048
REC_MAX_BATCH_WIDTH = 1280
REC_END_PADDING = 128


class Pack:
    def __init__(self, directory, overrides=()):
        directory = Path(directory)
        self.params = json.loads((directory / "params.json").read_text(encoding="utf-8"))
        for override in overrides:  # e.g. det.unclipRatio=1.8, for tuning
            key, value = override.split("=", 1)
            section, name = key.split(".", 1)
            self.params[section][name] = json.loads(value)
        data = (directory / "dict.txt").read_bytes()
        self.characters = [line.decode("utf-8") for line in data.split(b"\n")[:-1]]
        options = ort.SessionOptions()
        options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        options.intra_op_num_threads = 2
        self.det = ort.InferenceSession(str(directory / "det.onnx"), options, providers=["CPUExecutionProvider"])
        self.rec = ort.InferenceSession(str(directory / "rec.onnx"), options, providers=["CPUExecutionProvider"])


def resize(image, width, height):
    """Bilinear with OpenCV's INTER_LINEAR sampling (no antialiasing), like PaddleOCR. Same as PixelImage.resized."""
    if image.size == (width, height):
        return image
    pixels = np.asarray(image, dtype=np.float32)
    src_h, src_w = pixels.shape[:2]

    def samples(count, source):
        position = np.clip((np.arange(count) + 0.5) * (source / count) - 0.5, 0, source - 1)
        lower = position.astype(np.int64)
        return lower, np.minimum(lower + 1, source - 1), (position - lower).astype(np.float32)

    x0, x1, wx = samples(width, src_w)
    y0, y1, wy = samples(height, src_h)
    wx = wx[None, :, None]
    wy = wy[:, None, None]
    top = pixels[y0][:, x0] * (1 - wx) + pixels[y0][:, x1] * wx
    bottom = pixels[y1][:, x0] * (1 - wx) + pixels[y1][:, x1] * wx
    return Image.fromarray(np.floor(top * (1 - wy) + bottom * wy + 0.5).astype(np.uint8))


def to_tensor(image, order, scale, mean, std):
    """RGB uint8 HxWx3 -> float32 3xHxW in the model's channel order."""
    pixels = np.asarray(image, dtype=np.float32)
    channels = [2, 1, 0] if order == "BGR" else [0, 1, 2]
    out = np.empty((3,) + pixels.shape[:2], np.float32)
    for c, source in enumerate(channels):
        out[c] = (pixels[:, :, source] * scale - mean[c]) / std[c]
    return out


# detection

def detect(pack, image):
    p = pack.params["det"]
    width, height = image.size
    ratio = min(1.0, p["limitSideLen"] / max(width, height))
    resized_w = max(32, int(round(width * ratio / 32)) * 32)
    resized_h = max(32, int(round(height * ratio / 32)) * 32)
    resized = resize(image, resized_w, resized_h)
    x = to_tensor(resized, p["channelOrder"], p["scale"], p["mean"], p["std"])[None]
    prob = pack.det.run(None, {pack.det.get_inputs()[0].name: x})[0][0, 0]
    return db_boxes(prob, p, width / resized_w, height / resized_h, width, height)


def db_boxes(prob, p, scale_x, scale_y, width, height):
    map_h, map_w = prob.shape
    bitmap = prob > p["thresh"]
    seen = np.zeros_like(bitmap)
    boxes = []
    ys, xs = np.nonzero(bitmap)
    for start_y, start_x in zip(ys, xs):  # row-major, same discovery order as Swift
        if seen[start_y, start_x]:
            continue
        seen[start_y, start_x] = True
        queue = deque([(start_y, start_x)])
        min_x = max_x = start_x
        min_y = max_y = start_y
        while queue:
            y, x = queue.popleft()
            min_x, max_x = min(min_x, x), max(max_x, x)
            min_y, max_y = min(min_y, y), max(max_y, y)
            for dy in (-1, 0, 1):
                for dx in (-1, 0, 1):
                    ny, nx = y + dy, x + dx
                    if 0 <= ny < map_h and 0 <= nx < map_w and bitmap[ny, nx] and not seen[ny, nx]:
                        seen[ny, nx] = True
                        queue.append((ny, nx))
        w = max_x - min_x + 1
        h = max_y - min_y + 1
        if min(w, h) < p["minSize"]:
            continue
        score = float(prob[min_y:max_y + 1, min_x:max_x + 1].mean())
        if score < p["boxThresh"]:
            continue
        d = w * h * p["unclipRatio"] / (2 * (w + h))
        if min(w, h) + 2 * d < p["minSize"] + 2:
            continue
        x0 = max(0.0, (min_x - d) * scale_x)
        y0 = max(0.0, (min_y - d) * scale_y)
        x1 = min(float(width), (max_x + 1 + d) * scale_x)
        y1 = min(float(height), (max_y + 1 + d) * scale_y)
        boxes.append((x0, y0, x1, y1, score))
        if len(boxes) >= p["maxCandidates"]:
            break
    return boxes


# recognition

def recognize(pack, image, boxes):
    p = pack.params["rec"]
    rec_h = p["imageHeight"]
    crops = []
    for box in boxes:
        x0, y0 = math.floor(box[0]), math.floor(box[1])
        x1, y1 = math.ceil(box[2]), math.ceil(box[3])
        if x1 - x0 < 1 or y1 - y0 < 1:
            continue
        crop = image.crop((x0, y0, x1, y1))
        vertical = (y1 - y0) >= 1.5 * (x1 - x0)
        strip = crop.transpose(Image.Transpose.ROTATE_90) if vertical else crop  # counter-clockwise
        resized_w = max(1, min(math.ceil(rec_h * strip.width / strip.height), p["maxWidth"]))
        crops.append({"rect": (x0, y0, x1, y1), "vertical": vertical, "strip": strip, "resized_w": resized_w})

    order = sorted(range(len(crops)), key=lambda i: crops[i]["strip"].width / crops[i]["strip"].height)
    lines = [None] * len(crops)

    def padded_width(widths):
        return min(max(p["minWidth"], (max(widths) + REC_END_PADDING + 7) // 8 * 8), p["maxWidth"])

    batches, current = [], []
    for i in order:
        widths = [crops[j]["resized_w"] for j in current + [i]]
        if current and (len(current) == p["batchSize"] or len(widths) * padded_width(widths) > REC_MAX_BATCH_WIDTH):
            batches.append(current)
            current = []
        current.append(i)
    if current:
        batches.append(current)

    for batch in batches:
        padded_w = padded_width([crops[i]["resized_w"] for i in batch])
        x = np.zeros((len(batch), 3, rec_h, padded_w), np.float32)
        for row, i in enumerate(batch):
            resized = resize(crops[i]["strip"], crops[i]["resized_w"], rec_h)
            x[row, :, :, :crops[i]["resized_w"]] = to_tensor(resized, p["channelOrder"], p["scale"], p["mean"], p["std"])
        out = pack.rec.run(None, {pack.rec.get_inputs()[0].name: x})[0]
        for row, i in enumerate(batch):
            lines[i] = decode_line(pack, out[row], padded_w, crops[i])
    return [line for line in lines if line is not None]


def ctc_decode(probs, valid_t, characters, use_space):
    """Greedy CTC. Returns [(character, t_start, t_end, prob_at_start)]."""
    best = probs[:valid_t].argmax(-1)
    best_p = probs[:valid_t].max(-1)
    space_index = probs.shape[-1] - 1 if use_space else -1
    result = []
    previous = 0
    for t, k in enumerate(best):
        k = int(k)
        if k != 0 and k == previous and result:
            result[-1][2] = t
        elif k != 0:
            character = " " if k == space_index else characters[k - 1] if k - 1 < len(characters) else ""
            result.append([character, t, t, float(best_p[t])])
        previous = k
    return [tuple(r) for r in result if r[0]]


def is_fullwidth(character):
    code = ord(character[0])
    if 0xFF61 <= code <= 0xFF9F:
        return False
    return code >= 0x2E80 or 0x3000 <= code <= 0x30FF


def glyph_spans(chars, stride, valid_w):
    """Strip x-ranges for each decoded character."""
    centers = [(start + end + 1) / 2 * stride for _, start, end, _ in chars]
    n = len(centers)
    if n == 1:
        return [(0.0, float(valid_w))]
    spacing = float(np.median(np.diff(centers)))
    first = max(0.0, centers[0] - spacing / 2)
    last = min(float(valid_w), centers[-1] + spacing / 2)
    if all(is_fullwidth(c[0]) for c in chars):
        cell = (last - first) / n
        return [(first + i * cell, first + (i + 1) * cell) for i in range(n)]
    bounds = [first] + [(centers[i] + centers[i + 1]) / 2 for i in range(n - 1)] + [last]
    return [(bounds[i], bounds[i + 1]) for i in range(n)]


def round_half_up(value):
    return math.floor(value + 0.5)


def ink_mask(pixels):
    """Otsu-thresholded text pixels of an HxWx3 strip, inverted for light text."""
    p = pixels.astype(np.int64)
    luminance = (p[..., 0] * 299 + p[..., 1] * 587 + p[..., 2] * 114) // 1000
    histogram = np.bincount(luminance.ravel(), minlength=256)
    below = np.cumsum(histogram)
    below_sum = np.cumsum(histogram * np.arange(256))
    above = below[-1] - below
    with np.errstate(divide="ignore", invalid="ignore"):
        variance = below * 1.0 * above * (below_sum / below - (below_sum[-1] - below_sum) / above) ** 2
    variance[(below == 0) | (above == 0)] = -1
    threshold = min(int(variance.argmax()) + 1 if variance.max() > -1 else 128, 160)
    dark = luminance < threshold
    h, w = dark.shape
    border = np.concatenate([dark[0], dark[-1], dark[1:-1, 0], dark[1:-1, -1]])
    return ~dark if 2 * border.sum() > border.size else dark


def main_band(ink, pitch):
    """[start, end) rows of the main text, without furigana."""
    profile = ink.sum(1)
    h = len(profile)
    start = h // 4
    peak = start + int(profile[start:max(start + 1, h - h // 4)].argmax())
    maximum = int(profile[peak])
    if maximum < 2:
        return None
    edge = max(2, int(0.06 * maximum))
    core = max(edge, int(0.2 * maximum))
    lower = upper = peak
    while lower > 0 and profile[lower - 1] >= core:
        lower -= 1
    while upper < h - 1 and profile[upper + 1] >= core:
        upper += 1
    limit = h if pitch is None else int(1.15 * pitch)
    while upper - lower + 1 < limit:
        above = profile[lower - 1] if lower > 0 else -1
        below = profile[upper + 1] if upper < h - 1 else -1
        if max(above, below) < edge:
            break
        if above >= below:
            lower -= 1
        else:
            upper += 1
    return lower, upper + 1


def median_pitch(centers):
    gaps = sorted(g for g in np.diff(centers) if g > 0) if len(centers) >= 3 else []
    return gaps[len(gaps) // 2] if gaps else None


def fitted_pitch(centers, thickness):
    lowest, highest = 0.8 * thickness, 2 * thickness
    pitch = min(max(median_pitch(centers) or thickness, lowest), highest)
    if len(centers) < 3:
        return pitch
    for _ in range(3):
        cells = np.cumsum([0] + [max(1, round_half_up(g / pitch)) for g in np.diff(centers)])
        slope = np.polyfit(cells, centers, 1)[0]
        pitch = min(max(slope, lowest), highest)
    return pitch


def align_grid(columns, first, last, estimate):
    if estimate < 2:
        return max(estimate, 1), first
    padded = np.pad(columns, (1, 2))
    smoothed = padded[:-2] + padded[1:-1] + padded[2:]
    best = (math.inf, estimate, first)
    for step in range(-20, 21):
        cell = estimate * (1 + step * 0.0025)
        offset = 0.0
        while offset < cell:
            boundary = offset + (math.floor((first - offset) / cell) + 1) * cell
            scores = []
            while boundary < last:
                scores.append(smoothed[round_half_up(boundary)])
                boundary += cell
            score = (sum(scores) / len(scores) if scores else 0) + abs(step) * 0.01
            if score < best[0]:
                best = (score, cell, offset)
            offset += 0.5
    return best[1:]


def ink_layout(strip, centers, fullwidth):
    """((cross start, cross end), [character spans]) in strip pixels, or None without usable ink."""
    pixels = np.asarray(strip)
    height, width = pixels.shape[:2]
    if width < 2 or height < 2:
        return None
    ink = ink_mask(pixels)
    band = main_band(ink, median_pitch(centers))
    if band is None:
        return None
    thickness = band[1] - band[0]
    columns = ink[band[0]:band[1]].sum(0)
    inked = np.pad(columns >= max(1, thickness // 20), 1)
    solid = np.nonzero(inked[1:-1] & (inked[:-2] | inked[2:]))[0]
    if len(solid) < 2:
        return None
    first, last = float(solid[0]), float(solid[-1] + 1)
    half = 0.56 * thickness
    if fullwidth:
        cell, offset = align_grid(columns, first, last, fitted_pitch(centers, thickness))
        half = max(half, 0.5 * min(cell, 1.2 * thickness))
        spans, previous = [], -math.inf
        for center in centers:
            previous = max(math.floor((center - offset) / cell), previous + 1)
            spans.append((offset + previous * cell, offset + (previous + 1) * cell))
    else:
        inside = [min(max(c, first), last) for c in centers]
        bounds = [first]
        for a, b in zip(inside, inside[1:]):
            bounds.append(min(max((a + b) / 2, bounds[-1]), last))
        bounds.append(last)
        spans = list(zip(bounds, bounds[1:]))
    middle = sum(band) / 2
    return (max(0.0, middle - half), min(float(height), middle + half)), spans


def decode_line(pack, probs, padded_w, crop):
    p = pack.params["rec"]
    steps = probs.shape[0]
    valid_t = min(steps, math.ceil(steps * crop["resized_w"] / padded_w))
    chars = ctc_decode(probs, valid_t, pack.characters, p["useSpaceChar"])
    if not chars:
        return None
    confidence = float(np.mean([c[3] for c in chars]))
    text = "".join(c[0] for c in chars)
    if confidence < 0.5 or not text.strip():
        return None
    stride = padded_w / steps
    strip = crop["strip"]
    factor = strip.width / crop["resized_w"]
    centers = [(start + end + 1) / 2 * stride * factor for _, start, end, _ in chars]
    layout = ink_layout(strip, centers, all(c[0] == " " or is_fullwidth(c[0]) for c in chars))
    if layout is None:
        spans = [(a * factor, b * factor) for a, b in glyph_spans(chars, stride, crop["resized_w"])]
        layout = (0.0, float(strip.height)), spans
    (c0, c1), spans = layout
    x0, y0, x1, y1 = crop["rect"]
    glyphs = []
    for (character, _, _, _), (s0, s1) in zip(chars, spans):
        if character == " ":
            continue
        rect = [x1 - c1, y0 + s0, x1 - c0, y0 + s1] if crop["vertical"] else [x0 + s0, y0 + c0, x0 + s1, y0 + c1]
        glyphs.append({"c": character, "r": [float(v) for v in rect]})
    rects = np.array([g["r"] for g in glyphs])
    box = [*rects[:, :2].min(0).tolist(), *rects[:, 2:].max(0).tolist()]
    return {"box": box, "vertical": bool(crop["vertical"]), "text": text, "confidence": confidence, "glyphs": glyphs}


def reading_order_text(result):
    """Minimal port of LayoutAnalyzer for evaluation: drop ruby, order tiers and columns."""
    lines = result["lines"]
    if not lines:
        return ""

    def thickness(line):
        x0, y0, x1, y1 = line["box"]
        return (x1 - x0) if line["vertical"] else (y1 - y0)

    vertical_count = sum(len(l["text"]) for l in lines if l["vertical"])
    vertical = vertical_count * 2 > sum(len(l["text"]) for l in lines)
    # weighted by glyph count, so pages with many short ruby lines still find the body text size
    thick = sorted((thickness(l), len(l["text"])) for l in lines if len(l["text"]) >= 3)
    half = sum(count for _, count in thick) / 2
    median = 0
    for value, count in thick:
        median = value
        half -= count
        if half <= 0:
            break
    main = [l for l in lines if thickness(l) >= 0.6 * median]

    parent = list(range(len(main)))

    def find(i):
        while parent[i] != i:
            i = parent[i]
        return i

    for i in range(len(main)):
        for j in range(i + 1, len(main)):
            a, b = main[i]["box"], main[j]["box"]
            if vertical:
                overlap = min(a[3], b[3]) - max(a[1], b[1])
                shorter = min(a[3] - a[1], b[3] - b[1])
            else:
                overlap = min(a[2], b[2]) - max(a[0], b[0])
                shorter = min(a[2] - a[0], b[2] - b[0])
            if overlap > 0.5 * shorter:
                parent[find(i)] = find(j)
    groups = {}
    for i in range(len(main)):
        groups.setdefault(find(i), []).append(main[i])

    def center(line, axis):
        return (line["box"][axis] + line["box"][axis + 2]) / 2

    ordered = sorted(groups.values(), key=lambda g: min(center(l, 1) for l in g) if vertical else min(center(l, 0) for l in g))
    text = ""
    for group in ordered:
        group.sort(key=lambda l: -center(l, 0) if vertical else center(l, 1))
        text += "".join(l["text"] for l in group)
    return text


def edit_distance(a, b):
    previous = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        current = [i]
        for j, cb in enumerate(b, 1):
            current.append(min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + (ca != cb)))
        previous = current
    return previous[-1]


def recognize_image(pack, image):
    start = time.perf_counter()
    boxes = detect(pack, image)
    detected = time.perf_counter()
    lines = recognize(pack, image, boxes)
    timings = {"det": round((detected - start) * 1000), "rec": round((time.perf_counter() - detected) * 1000)}
    return {"width": image.width, "height": image.height, "timings": timings, "lines": lines}


def iou(a, b):
    ix = max(0, min(a[2], b[2]) - max(a[0], b[0]))
    iy = max(0, min(a[3], b[3]) - max(a[1], b[1]))
    union = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - ix * iy
    return ix * iy / union if union > 0 else 0


def command_render(args):
    import pypdfium2
    args.images.mkdir(parents=True, exist_ok=True)
    for path in sorted(args.fixtures.glob("*.pdf")):
        for number, page in enumerate(pypdfium2.PdfDocument(str(path)), 1):
            image = page.render(scale=RENDER_LONG_SIDE / max(page.get_size())).to_pil().convert("RGB")
            image.save(args.images / f"{path.stem}.p{number}.png")


def command_run(args):
    pack = Pack(args.pack, args.set)
    args.out.mkdir(parents=True, exist_ok=True)
    for path in sorted(args.images.glob("*.png")):
        result = recognize_image(pack, Image.open(path).convert("RGB"))
        (args.out / f"{path.stem}.json").write_text(json.dumps(result, ensure_ascii=False, indent=1), encoding="utf-8")
        print(path.stem, len(result["lines"]), "lines", result["timings"])


def command_compare(args):
    all_errors = all_length = 0
    all_deltas = []
    truth_errors = {"android": 0, "reference": 0}
    truth_length = 0
    for path in sorted(args.reference.glob("*.json")):
        android = json.loads((args.android / path.name).read_text(encoding="utf-8"))
        reference = json.loads(path.read_text(encoding="utf-8"))
        errors = length = unmatched = 0
        deltas = []
        free = list(android["lines"])
        for line in reference["lines"]:
            length += len(line["text"])
            best = max(free, key=lambda other: iou(other["box"], line["box"]), default=None)
            if best is None or iou(best["box"], line["box"]) < 0.5:
                unmatched += 1
                errors += len(line["text"])
                print(f"  {path.stem}: unmatched {line['text']}")
                continue
            free.remove(best)
            errors += edit_distance(best["text"], line["text"])
            if best["text"] != line["text"]:
                print(f"  {path.stem}: {best['text']} != {line['text']}")
            if [g["c"] for g in best["glyphs"]] == [g["c"] for g in line["glyphs"]]:
                deltas += [max(abs(a - b) for a, b in zip(x["r"], y["r"])) for x, y in zip(best["glyphs"], line["glyphs"])]
        errors += sum(len(line["text"]) for line in free)
        report = f"{path.stem}: agreement {100 * (1 - errors / max(length, 1)):.2f}% of {length}, unmatched {unmatched}+{len(free)}"
        if deltas:
            report += f", glyph edge delta p50 {np.median(deltas):.3f} p99 {np.percentile(deltas, 99):.3f} max {max(deltas):.3f} px"
        truth_path = args.truth / f"{path.stem}.txt" if args.truth else None
        if truth_path and truth_path.exists():
            truth = "".join(truth_path.read_text(encoding="utf-8").split())
            truth_length += len(truth)
            for name, result in (("android", android), ("reference", reference)):
                distance = edit_distance("".join(reading_order_text(result).split()), truth)
                truth_errors[name] += distance
                report += f", {name} vs truth {100 * (1 - distance / len(truth)):.1f}%"
        print(report)
        all_errors += errors
        all_length += length
        all_deltas += deltas
    print(f"overall agreement {100 * (1 - all_errors / max(all_length, 1)):.2f}% of {all_length}, max glyph delta {max(all_deltas, default=0):.3f} px")
    if truth_length:
        print(", ".join(f"{name} vs truth {100 * (1 - e / truth_length):.1f}%" for name, e in truth_errors.items()))


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    ort.set_default_logger_severity(3)
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(required=True)
    render = commands.add_parser("render")
    render.add_argument("fixtures", type=Path)
    render.add_argument("images", type=Path)
    render.set_defaults(run=command_render)
    run = commands.add_parser("run")
    run.add_argument("pack", type=Path)
    run.add_argument("images", type=Path)
    run.add_argument("out", type=Path)
    run.add_argument("--set", action="append", default=[], help="override a params.json value, e.g. det.limitSideLen=1280")
    run.set_defaults(run=command_run)
    compare = commands.add_parser("compare")
    compare.add_argument("android", type=Path)
    compare.add_argument("reference", type=Path)
    compare.add_argument("--truth", type=Path)
    compare.set_defaults(run=command_compare)
    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
