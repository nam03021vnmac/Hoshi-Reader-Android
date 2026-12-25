#!/usr/bin/env python3
"""Prepares the page upscaler's model from Real-ESRGAN animevideov3 and checks its output.

The network (BSD-3-Clause, xinntao/Real-ESRGAN) enlarges 4x, then a bilinear step halves the
result. That step averages 2x2 pixels, which is linear, so it is folded into the last convolution.
The app also only needs brightness, because it takes colours from the page itself, and that sum is
folded in as well. The result matches the original up to rounding.

    python tools/upscale-model.py export WORK_DIR [--assets app/src/main/assets/upscale]
    python tools/upscale-model.py compare WORK_DIR/reference.png ACTUAL.png

Both need numpy and pillow, and `export` also needs torch. It downloads the pinned weights and
writes the two assets, and `page.png` with the original network's `reference.png` to WORK_DIR for
UpscaleDeviceTest.
"""

import argparse
import hashlib
import sys
import urllib.request
from pathlib import Path

import numpy as np

WEIGHTS_URL = "https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesr-animevideov3.pth"
WEIGHTS_SHA256 = "b8a8376811077954d82ca3fcf476f1ac3da3e8a68a4f4d71363008000a18b75d"
BODY_CONVOLUTIONS = 16
FEATURES = 64
PADDING = 18
TEST_TILE = 64
# The integer weights of the app's brightness formula.
LUMA = np.array([77, 150, 29], dtype=np.float32) / 256


def fetch_weights(directory: Path) -> Path:
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / "realesr-animevideov3.pth"
    if not path.exists():
        urllib.request.urlretrieve(WEIGHTS_URL, path)
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    if digest != WEIGHTS_SHA256:
        path.unlink()
        sys.exit(f"Checksum mismatch: {digest}")
    return path


def load_parameters(weights: Path) -> dict:
    import torch

    checkpoint = torch.load(weights, map_location="cpu", weights_only=True)
    return checkpoint.get("params_ema", checkpoint.get("params"))


def build_network(parameters: dict, folded: bool):
    import torch
    from torch import nn
    from torch.nn import functional

    class Network(nn.Module):
        def __init__(self) -> None:
            super().__init__()
            layers = [nn.Conv2d(3, FEATURES, 3, 1, 1), nn.PReLU(FEATURES)]
            for _ in range(BODY_CONVOLUTIONS):
                layers += [nn.Conv2d(FEATURES, FEATURES, 3, 1, 1), nn.PReLU(FEATURES)]
            layers.append(nn.Conv2d(FEATURES, 48, 3, 1, 1))
            self.body = nn.Sequential(*layers)
            self.load_state_dict(parameters, strict=True)
            if folded:
                # Channels are colour * 16 + row * 4 + column of the 4x4 block each pixel becomes.
                fold = torch.zeros(4, 48)
                for channel in range(48):
                    color, row, column = channel // 16, channel % 16 // 4, channel % 4
                    fold[row // 2 * 2 + column // 2, channel] = float(LUMA[color]) / 4
                last = self.body[-1]
                self.body[-1] = nn.Conv2d(FEATURES, 4, 3, 1, 1)
                self.body[-1].weight.data = torch.einsum("oi,ifhw->ofhw", fold, last.weight.data)
                self.body[-1].bias.data = fold @ last.bias.data

        def forward(self, image):
            if not folded:
                enlarged = functional.pixel_shuffle(self.body(image), 4) + functional.interpolate(image, scale_factor=4, mode="nearest")
                return functional.interpolate(enlarged, scale_factor=0.5, mode="bilinear", align_corners=False)
            brightness = torch.einsum("c,bchw->bhw", torch.from_numpy(LUMA), image)[:, None]
            return functional.pixel_shuffle(self.body(image), 2) + functional.interpolate(brightness, scale_factor=2, mode="nearest")

    return Network().eval()


def weight_bytes(network) -> bytes:
    """Half floats in the order of cpp/upscale/convolution.comp.

    Per convolution: 4x4 matrices by output group, input group and kernel position, whose columns
    belong to one input each, then the biases and the PReLU slopes, zero where there are none.
    """
    parts = []
    modules = list(network.body)
    for index in range(0, len(modules), 2):
        kernel = modules[index].weight.detach().numpy()
        outputs, inputs = kernel.shape[:2]
        kernel = np.pad(kernel, ((0, 0), (0, -inputs % 4), (0, 0), (0, 0)))
        kernel = kernel.reshape(outputs // 4, 4, -1, 4, 3, 3).transpose(0, 2, 4, 5, 3, 1)
        slopes = modules[index + 1].weight.detach().numpy() if index + 1 < len(modules) else np.zeros(outputs, np.float32)
        parts += [kernel.ravel(), modules[index].bias.detach().numpy(), slopes]
    return np.concatenate(parts).astype("<f2").tobytes()


def synthetic_page(width: int, height: int) -> np.ndarray:
    """Grey line art, a gradient and two screentones, reproducible from the seed."""
    rng = np.random.default_rng(20261107)
    y, x = np.mgrid[0:height, 0:width]
    page = np.full((height, width), 255.0)
    page[(x + y) % 6 < 2] = 170.0
    page[:, width // 2:] = 255.0
    dots = (np.hypot(x % 5 - 2, y % 5 - 2) < 1.6) & (x > width * 3 // 4)
    page[dots] = 60.0
    band = (y > height * 3 // 4) & (x < width // 2)
    page[band] = (x * 510 / width)[band]
    for offset in range(-height, width, 64):
        page[np.abs(y - x + offset) < 3] = 0.0
        page[np.abs(y + x - height - offset) < 2] = 40.0
    page += rng.normal(0, 4, page.shape)
    return np.clip(page, 0, 255).astype(np.uint8)


def run(network, page: np.ndarray) -> np.ndarray:
    """Returns the brightness of the whole page at twice its size, from 0 to 255. The edges are mirrored like in the app."""
    import torch

    padded = np.pad(page, PADDING, mode="reflect").astype(np.float32) / 255
    with torch.no_grad():
        output = network(torch.from_numpy(np.repeat(padded[None, None], 3, axis=1))).numpy()[0]
    if output.shape[0] == 3:
        output = np.einsum("c,chw->hw", LUMA, output)
    margin = PADDING * 2
    return np.clip(output.squeeze()[margin:-margin, margin:-margin] * 255, 0, 255)


def to_bytes(values: np.ndarray) -> np.ndarray:
    return (values + 0.5).astype(np.uint8)


def report(name: str, expected: np.ndarray, actual: np.ndarray) -> float:
    error = np.abs(expected.astype(np.float64) - actual.astype(np.float64))
    mse = np.mean(error ** 2)
    psnr = 10 * np.log10(255 ** 2 / mse) if mse else float("inf")
    print(f"{name}: mean difference {error.mean():.4f}, 99.9% within {np.percentile(error, 99.9):.2f}, max {error.max():.2f}, PSNR {psnr:.1f} dB")
    return psnr


def export(work: Path, assets: Path) -> None:
    from PIL import Image

    parameters = load_parameters(fetch_weights(work))
    original = build_network(parameters, folded=False)
    network = build_network(parameters, folded=True)
    page = synthetic_page(620, 450)
    expected = run(original, page)
    report("Folded network against the original", expected, run(network, page))
    Image.fromarray(page).save(work / "page.png")
    Image.fromarray(to_bytes(expected)).save(work / "reference.png")

    tile = synthetic_page(TEST_TILE, TEST_TILE)
    assets.mkdir(parents=True, exist_ok=True)
    (assets / "animevideov3-luma.f16").write_bytes(weight_bytes(network))
    (assets / "animevideov3-test.gray").write_bytes(tile.tobytes() + to_bytes(run(original, tile)).tobytes())
    for path in sorted(assets.iterdir()):
        print(hashlib.sha256(path.read_bytes()).hexdigest(), path.stat().st_size, path.name)


def compare(expected: Path, actual: Path) -> None:
    from PIL import Image

    images = [np.asarray(Image.open(path).convert("L")) for path in (expected, actual)]
    if images[0].shape != images[1].shape:
        sys.exit(f"Sizes differ: {images[0].shape} and {images[1].shape}")
    # Half floats alone cost a little precision. Seams or misplaced tiles fall far below this.
    if report("Brightness", *images) < 50:
        sys.exit("The images differ too much")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    command = commands.add_parser("export")
    command.add_argument("work", type=Path)
    command.add_argument("--assets", type=Path, default=Path(__file__).resolve().parents[1] / "app/src/main/assets/upscale")
    command = commands.add_parser("compare")
    command.add_argument("reference", type=Path)
    command.add_argument("actual", type=Path)
    args = parser.parse_args()
    if args.command == "export":
        export(args.work, args.assets)
    else:
        compare(args.reference, args.actual)


if __name__ == "__main__":
    main()
