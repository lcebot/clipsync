"""
ClipSync - writes clipsync.ico, the Windows icon, from the Android launcher icon.

    python gen_icon.py

Needs Pillow, which only this script uses. The colour and the glyph are read from the Android
resources, ic_launcher_background and ic_launcher_foreground, so the two platforms show one icon;
run this again after either changes.

The Android icon is an adaptive icon: a 108-unit canvas of which the launcher shows the middle 72,
masked to its own shape. Here the mask is a rounded rectangle, and the shape fills the canvas but
for a small margin, which is how Windows icons are drawn.
"""
import os
import re

from PIL import Image, ImageChops, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
RES = os.path.join(HERE, '..', 'android', 'app', 'src', 'main', 'res')
SIZES = [16, 20, 24, 32, 40, 48, 64, 128, 256]
MARGIN = 0.06           # of the icon's side, on each edge
RADIUS = 0.23           # corner radius, of the shape's side
SUPERSAMPLE = 1024      # rendered at this size and scaled down, for smooth edges at every size


def colour() -> tuple:
    text = open(os.path.join(RES, 'values', 'colors.xml'), encoding='utf-8').read()
    argb = re.search(r'name="ic_launcher_background">#([0-9A-Fa-f]{8})<', text).group(1)
    return tuple(int(argb[i:i + 2], 16) for i in (2, 4, 6, 0))


def glyph():
    """The foreground vector: its path data and the group transform that places it on the canvas."""
    text = open(os.path.join(RES, 'drawable', 'ic_launcher_foreground.xml'), encoding='utf-8').read()
    number = lambda name: float(re.search(r'android:%s="([-\d.]+)"' % name, text).group(1))
    path = re.search(r'android:pathData="([^"]+)"', text, re.S).group(1)
    return path, number('scaleX'), number('translateX'), number('translateY')


def subpaths(data: str, steps: int = 24):
    """
    SVG path data flattened to polygons, one per subpath. Covers the commands Material Symbols use:
    M, L, H, V, Q, T and Z, absolute and relative.
    """
    tokens = re.findall(r'[MLHVQTZmlhvqtz]|-?(?:\d+\.?\d*|\.\d+)', data)
    i, cmd = 0, None
    x = y = 0.0
    control = None
    polygons, current = [], []

    def take(n):
        nonlocal i
        values = [float(v) for v in tokens[i:i + n]]
        i += n
        return values

    def quad(x0, y0, cx, cy, x1, y1):
        for k in range(1, steps + 1):
            u = k / steps
            current.append(((1 - u) ** 2 * x0 + 2 * (1 - u) * u * cx + u * u * x1,
                            (1 - u) ** 2 * y0 + 2 * (1 - u) * u * cy + u * u * y1))

    while i < len(tokens):
        if re.fullmatch(r'[A-Za-z]', tokens[i]):
            cmd = tokens[i]
            i += 1
        rel = cmd.islower()
        c = cmd.upper()
        if c == 'Z':
            if current:
                polygons.append(current)
            current = []
            control = None
            continue
        if c == 'M':
            dx, dy = take(2)
            x, y = (x + dx, y + dy) if rel else (dx, dy)
            if current:
                polygons.append(current)
            current = [(x, y)]
            cmd = 'l' if rel else 'L'         # further pairs after a moveto are linetos
            control = None
        elif c == 'L':
            dx, dy = take(2)
            x, y = (x + dx, y + dy) if rel else (dx, dy)
            current.append((x, y))
            control = None
        elif c == 'H':
            (v,) = take(1)
            x = x + v if rel else v
            current.append((x, y))
            control = None
        elif c == 'V':
            (v,) = take(1)
            y = y + v if rel else v
            current.append((x, y))
            control = None
        elif c == 'Q':
            cx, cy, ex, ey = take(4)
            if rel:
                cx, cy, ex, ey = x + cx, y + cy, x + ex, y + ey
            quad(x, y, cx, cy, ex, ey)
            control, x, y = (cx, cy), ex, ey
        elif c == 'T':
            ex, ey = take(2)
            if rel:
                ex, ey = x + ex, y + ey
            cx, cy = (2 * x - control[0], 2 * y - control[1]) if control else (x, y)
            quad(x, y, cx, cy, ex, ey)
            control, x, y = (cx, cy), ex, ey
    if current:
        polygons.append(current)
    return polygons


def render(size: int) -> Image.Image:
    n = SUPERSAMPLE
    body = n * (1 - 2 * MARGIN)
    left = n * MARGIN
    shape = Image.new('L', (n, n), 0)
    ImageDraw.Draw(shape).rounded_rectangle((left, left, left + body, left + body), radius=body * RADIUS, fill=255)

    # The visible 72 of the 108-unit canvas spans the shape, so one unit is body / 72 pixels and
    # the canvas starts 18 units before the shape does.
    path, scale, tx, ty = glyph()
    unit = body / 72
    ink = Image.new('L', (n, n), 0)
    for polygon in subpaths(path):
        layer = Image.new('L', (n, n), 0)
        points = [(left + (tx + px * scale - 18) * unit, left + (ty + py * scale - 18) * unit) for px, py in polygon]
        ImageDraw.Draw(layer).polygon(points, fill=255)
        ink = ImageChops.logical_xor(ink.convert('1'), layer.convert('1')).convert('L')   # even-odd: holes stay holes

    background = Image.new('RGBA', (n, n), colour())
    white = Image.new('RGBA', (n, n), (255, 255, 255, 255))
    icon = Image.composite(white, background, ink)
    icon.putalpha(shape)
    return icon.resize((size, size), Image.LANCZOS)


def main():
    images = [render(size) for size in SIZES]
    out = os.path.join(HERE, 'clipsync.ico')
    images[-1].save(out, format='ICO', sizes=[(s, s) for s in SIZES], append_images=images[:-1])
    print(out, os.path.getsize(out), 'bytes')


if __name__ == '__main__':
    main()
