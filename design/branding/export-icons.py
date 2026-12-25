"""导出 Go远程 的图标（docs/01 §9.2）：一笔画成的字母 G，末端是一个实心节点，底色为“晨曦”渐变。

图形与渐变的参数只写在这里，SVG、Android 矢量图与各平台 PNG / ICNS / ICO 都由它生成，改图标只改参数再重新运行：

    python3 design/branding/export-icons.py        # 需要 Pillow（pip install pillow）

不用现成的 SVG 渲染器：本机与 CI 不一定装有，而图形只有一段圆弧、一条横线和一个圆，直接画更省事，也不受渲染器差异影响。
"""
import math
import os

from PIL import Image, ImageChops, ImageDraw

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

# 画布 52×52。圆弧从右上起笔，逆时针绕到右侧中点，再沿横线收到中心的节点。
CANVAS = 52.0
CENTER = 26.0
RADIUS = 12.6
STROKE = 5.0
START = (35.4, 17.6)
BAR_END = 28.0
NODE = (26.5, 26.0, 5.3)
CORNER = 13.0

# 渐变（docs/01 §9.3）：起点、终点为画布比例。
GRADIENT = [(0.0, (0x30, 0x54, 0xF2)), (0.55, (0x76, 0x50, 0xEE)), (1.0, (0xD6, 0x5B, 0xB4))]
GRADIENT_FROM = (0.0, 0.1)
GRADIENT_TO = (1.0, 1.0)

SUPERSAMPLE = 4


def mark_path(scale=1.0, dx=0.0, dy=0.0):
    def p(x, y):
        return f"{x * scale + dx:.3f},{y * scale + dy:.3f}"

    r = f"{RADIUS * scale:.3f}"
    return f"M{p(*START)}A{r},{r} 0 1 0 {p(CENTER + RADIUS, CENTER)}L{p(BAR_END, CENTER)}"


def circle_path(scale=1.0, dx=0.0, dy=0.0):
    x, y, r = (NODE[0] * scale + dx, NODE[1] * scale + dy, NODE[2] * scale)
    return f"M{x - r:.3f},{y:.3f}a{r:.3f},{r:.3f} 0 1 0 {2 * r:.3f},0a{r:.3f},{r:.3f} 0 1 0 {-2 * r:.3f},0z"


def hex_color(color):
    return "#%02X%02X%02X" % color


def svg(tile=True, color="#FFFFFF"):
    stops = "".join(f'<stop offset="{o}" stop-color="{hex_color(c)}"/>' for o, c in GRADIENT)
    background = (
        f'<defs><linearGradient id="g" x1="{GRADIENT_FROM[0]}" y1="{GRADIENT_FROM[1]}" x2="{GRADIENT_TO[0]}" y2="{GRADIENT_TO[1]}">'
        f'{stops}</linearGradient></defs><rect width="52" height="52" rx="{CORNER:g}" fill="url(#g)"/>'
        if tile
        else ""
    )
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 52 52">{background}'
        f'<path d="{mark_path()}" fill="none" stroke="{color}" stroke-width="{STROKE:g}" stroke-linecap="round" stroke-linejoin="round"/>'
        f'<path d="{circle_path()}" fill="{color}"/></svg>\n'
    )


def gradient(size):
    """在小图上逐像素算渐变再放大：颜色变化平缓，看不出差别，省去 numpy 依赖。"""
    small = 256
    image = Image.new("RGB", (small, small))
    ax, ay = GRADIENT_FROM
    dx, dy = GRADIENT_TO[0] - ax, GRADIENT_TO[1] - ay
    length = dx * dx + dy * dy
    pixels = image.load()
    for y in range(small):
        for x in range(small):
            t = ((x + 0.5) / small - ax) * dx + ((y + 0.5) / small - ay) * dy
            t = min(1.0, max(0.0, t / length))
            for (o0, c0), (o1, c1) in zip(GRADIENT, GRADIENT[1:]):
                if t <= o1:
                    k = (t - o0) / (o1 - o0)
                    pixels[x, y] = tuple(round(a + (b - a) * k) for a, b in zip(c0, c1))
                    break
    return image.resize((size, size), Image.BICUBIC)


def mark_mask(size, scale):
    """[scale] 为一个画布单位对应的像素数，图形居中。"""
    s = SUPERSAMPLE
    mask = Image.new("L", (size * s, size * s), 0)
    draw = ImageDraw.Draw(mask)
    k = scale * s
    origin = size * s / 2 - CENTER * k

    def at(x, y):
        return origin + x * k, origin + y * k

    def dot(x, y, r):
        cx, cy = at(x, y)
        draw.ellipse([cx - r * k, cy - r * k, cx + r * k, cy + r * k], fill=255)

    outer, inner = RADIUS + STROKE / 2, RADIUS - STROKE / 2
    begin = math.degrees(math.atan2(CENTER - START[1], START[0] - CENTER))
    x0, y0 = at(CENTER - outer, CENTER - outer)
    x1, y1 = at(CENTER + outer, CENTER + outer)
    # Pillow 的角度从 3 点钟方向起顺时针增加：弧从 0° 经下、左、上到起笔处。
    draw.arc([x0, y0, x1, y1], 0, 360 - begin, fill=255, width=round((outer - inner) * k))
    dot(*START, STROKE / 2)
    dot(CENTER + RADIUS, CENTER, STROKE / 2)
    left, top = at(BAR_END, CENTER - STROKE / 2)
    right, bottom = at(CENTER + RADIUS, CENTER + STROKE / 2)
    draw.rectangle([left, top, right, bottom], fill=255)
    dot(*NODE)
    return mask.resize((size, size), Image.LANCZOS)


def rounded_mask(size, inset, radius):
    s = SUPERSAMPLE
    mask = Image.new("L", (size * s, size * s), 0)
    ImageDraw.Draw(mask).rounded_rectangle(
        [inset * s, inset * s, (size - inset) * s - 1, (size - inset) * s - 1], radius=radius * s, fill=255
    )
    return mask.resize((size, size), Image.LANCZOS)


def tile(size, inset=0.0, radius=None):
    """渐变底加白色图形；[radius] 为 None 时是铺满的方形（圆角由系统裁）。"""
    side = size - 2 * inset
    image = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    square = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    square.paste(gradient(round(side)), (round(inset), round(inset)))
    image.paste(square, (0, 0), rounded_mask(size, inset, radius) if radius else None)
    image.paste((255, 255, 255, 255), (0, 0), mark_mask(size, side / CANVAS))
    if radius:
        # 贴白色图形时圆角外仍要透明。
        image.putalpha(ImageChops.multiply(image.getchannel("A"), rounded_mask(size, inset, radius)))
    return image


def write(path, text):
    path = os.path.join(REPO, path)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as file:
        file.write(text)
    print(os.path.relpath(path, REPO))


def save(path, image, **options):
    path = os.path.join(REPO, path)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    image.save(path, **options)
    print(os.path.relpath(path, REPO))


GENERATED = "由 design/branding/export-icons.py 生成，请勿手改。"


def android():
    # 自适应图标画布 108，可见区域 72：图形按 72 对应一块 52 的图标缩放。
    scale = 72 / CANVAS
    offset = 54 - CENTER * scale
    size = 108
    colors = "".join(f'\n                <item android:offset="{o}" android:color="{hex_color(c)}" />' for o, c in GRADIENT)
    start = tuple(18 + 72 * v for v in GRADIENT_FROM)
    end = tuple(18 + 72 * v for v in GRADIENT_TO)
    write(
        "androidApp/src/main/res/drawable/ic_launcher_background.xml",
        f"""<?xml version="1.0" encoding="utf-8"?>
<!-- {GENERATED} -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="{size}dp"
    android:height="{size}dp"
    android:viewportWidth="{size}"
    android:viewportHeight="{size}">
    <path android:pathData="M0,0h{size}v{size}h-{size}z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="{start[0]:g}"
                android:startY="{start[1]:g}"
                android:endX="{end[0]:g}"
                android:endY="{end[1]:g}">{colors}
            </gradient>
        </aapt:attr>
    </path>
</vector>
""",
    )

    def vector(name, comment, width, viewport, k, d, color):
        write(
            f"androidApp/src/main/res/drawable/{name}.xml",
            f"""<?xml version="1.0" encoding="utf-8"?>
<!-- {comment}{GENERATED} -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="{width}dp"
    android:height="{width}dp"
    android:viewportWidth="{viewport}"
    android:viewportHeight="{viewport}">
    <path
        android:pathData="{mark_path(k, d, d)}"
        android:strokeWidth="{STROKE * k:.3f}"
        android:strokeColor="{color}"
        android:strokeLineCap="round"
        android:strokeLineJoin="round" />
    <path
        android:fillColor="{color}"
        android:pathData="{circle_path(k, d, d)}" />
</vector>
""",
        )

    vector("ic_launcher_foreground", "", size, size, scale, offset, "#FFFFFFFF")
    # 通知图标 24 画布，四周留 2；系统只取透明度。
    k = 20 / (2 * RADIUS + STROKE)
    vector("ic_notification", "通知图标，系统只取透明度。", 24, 24, k, 12 - CENTER * k, "#FFFFFFFF")


def main():
    write("design/branding/gorc-icon.svg", svg())
    write("design/branding/gorc-mark.svg", svg(tile=False, color="#3054F2"))
    android()
    save("iosApp/iosApp/Assets.xcassets/AppIcon.appiconset/AppIcon.png", tile(1024).convert("RGB"), optimize=True)
    # 鸿蒙分层图标：背景与前景各 1024，系统裁圆角。
    foreground = Image.new("RGBA", (1024, 1024), (255, 255, 255, 0))
    foreground.putalpha(mark_mask(1024, 1024 / CANVAS))
    for module in ("harmonyApp/AppScope", "harmonyApp/entry/src/main"):
        save(f"{module}/resources/base/media/background.png", gradient(1024), optimize=True)
        save(f"{module}/resources/base/media/foreground.png", foreground, optimize=True)
    save("harmonyApp/entry/src/main/resources/base/media/startIcon.png", tile(256, radius=64), optimize=True)
    # macOS：1024 画布里图标占 824，圆角约 185（系统模板的比例）；Windows 铺满画布。
    save("desktopApp/icons/gorc.icns", tile(1024, inset=100, radius=185))
    sizes = [16, 20, 24, 32, 40, 48, 64, 128, 256]
    windows = [tile(size, radius=size * CORNER / CANVAS) for size in sizes]
    save("desktopApp/icons/gorc.ico", windows[-1], sizes=[(s, s) for s in sizes], append_images=windows[:-1])
    # 窗口图标（任务栏、开发运行时的程序坞）从类路径读取。
    save("desktopApp/src/main/resources/gorc-icon.png", tile(256, radius=256 * CORNER / CANVAS), optimize=True)
    write("webApp/src/wasmJsMain/resources/favicon.svg", svg())
    save("webApp/src/wasmJsMain/resources/apple-touch-icon.png", tile(180).convert("RGB"), optimize=True)


if __name__ == "__main__":
    main()
