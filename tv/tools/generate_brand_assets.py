"""生成众神短剧 TV 的品牌 LOGO / 启动图标 / TV Banner（可重复执行，纯 Pillow+numpy）。"""
from pathlib import Path
import math
import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = Path(__file__).resolve().parents[1]
RES = ROOT / "app" / "src" / "main" / "res"
MASTER = ROOT / "build" / "brand-master-1024.png"


def lerp(a, b, t):
    return tuple(int(round(a[i] + (b[i] - a[i]) * t)) for i in range(3))


def make_master(size=1024, round_icon=False):
    # 红果品牌色：亮珊瑚红 -> 深玫红渐变底，圆角方形
    top, bottom = (255, 80, 86), (218, 16, 60)
    y, x = np.mgrid[0:size, 0:size].astype(np.float32)
    t = np.clip((x * 0.35 + y * 0.65) / (size - 1), 0, 1)
    arr = np.zeros((size, size, 4), dtype=np.uint8)
    for i in range(3):
        arr[:, :, i] = np.clip(top[i] + (bottom[i] - top[i]) * t, 0, 255).astype(np.uint8)
    arr[:, :, 3] = 255
    base = Image.fromarray(arr, "RGBA")

    # 左上柔光 + 右下压暗，增加质感
    glow = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gd.ellipse((-size * 0.28, -size * 0.34, size * 0.72, size * 0.66), fill=(255, 220, 210, 58))
    glow = glow.filter(ImageFilter.GaussianBlur(size * 0.09))
    base = Image.alpha_composite(base, glow)

    # 圆角 / 圆形透明蒙版
    mask = Image.new("L", (size, size), 0)
    md = ImageDraw.Draw(mask)
    if round_icon:
        md.ellipse((0, 0, size - 1, size - 1), fill=255)
    else:
        radius = int(size * 0.225)
        md.rounded_rectangle((0, 0, size - 1, size - 1), radius=radius, fill=255)

    # 白色播放三角（带投影，所有顶点略微圆润）
    tri = [(size * 0.375, size * 0.270), (size * 0.375, size * 0.725), (size * 0.748, size * 0.4975)]
    shadow = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    sd = ImageDraw.Draw(shadow)
    rounded_triangle(sd, tri, size, (90, 0, 25, 120), offset=(0, size * 0.025))
    shadow = shadow.filter(ImageFilter.GaussianBlur(size * 0.028))
    base = Image.alpha_composite(base, shadow)

    fg = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    fd = ImageDraw.Draw(fg)
    rounded_triangle(fd, tri, size, (255, 255, 255, 255))
    # 金色四角星：短剧“高光/爆款”点缀
    star_color = (255, 233, 163, 255)
    draw_sparkle(fd, size * 0.748, size * 0.245, size * 0.062, size * 0.024, star_color)
    draw_sparkle(fd, size * 0.828, size * 0.325, size * 0.025, size * 0.010, star_color)
    base = Image.alpha_composite(base, fg)
    base.putalpha(mask)
    return base


def rounded_triangle(draw, tri, size, color, offset=(0, 0)):
    # 纯多边形播放键：干净利落，缩小到 48px 桌面图标也不会出现描边接缝
    pts = [(x + offset[0], y + offset[1]) for x, y in tri]
    draw.polygon(pts, fill=color)


def draw_sparkle(draw, cx, cy, outer, inner, color):
    pts = []
    for i in range(8):
        ang = -math.pi / 2 + i * math.pi / 4
        r = outer if i % 2 == 0 else inner
        pts.append((cx + math.cos(ang) * r, cy + math.sin(ang) * r))
    draw.polygon(pts, fill=color)


def make_banner(master):
    W, H = 1280, 720
    img = Image.new("RGBA", (W, H))
    arr = np.zeros((H, W, 4), dtype=np.uint8)
    for y in range(H):
        t = y / (H - 1)
        c = lerp((28, 32, 45), (11, 13, 19), t)
        arr[y, :, 0:3] = c
    arr[:, :, 3] = 255
    img = Image.fromarray(arr, "RGBA")
    # 左侧红色柔光，衬托 LOGO
    glow = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gd.ellipse((-220, 120, 650, 640), fill=(255, 46, 77, 72))
    glow = glow.filter(ImageFilter.GaussianBlur(110))
    img = Image.alpha_composite(img, glow)

    icon = master.resize((330, 330), Image.LANCZOS)
    img.alpha_composite(icon, (92, 195))

    d = ImageDraw.Draw(img)
    bold = "C:/Windows/Fonts/msyhbd.ttc"
    normal = "C:/Windows/Fonts/msyh.ttc"
    title_font = ImageFont.truetype(bold, 104)
    sub_font = ImageFont.truetype(normal, 42)
    # 标题与 TV 小徽标
    d.text((480, 204), "众神短剧", font=title_font, fill=(245, 247, 250, 255))
    bx, by = 480 + int(d.textlength("众神短剧", font=title_font)) + 26, 232
    d.rounded_rectangle((bx, by, bx + 150, by + 88), radius=28, fill=(255, 46, 77, 255))
    tv_font = ImageFont.truetype("C:/Windows/Fonts/segoeuib.ttf", 58)
    tw = d.textlength("TV", font=tv_font)
    d.text((bx + (150 - tw) / 2, by + 8), "TV", font=tv_font, fill=(255, 255, 255, 255))
    d.text((486, 376), "热门短剧  ·  超清畅看", font=sub_font, fill=(201, 207, 219, 255))
    # 底部点缀线
    d.rounded_rectangle((486, 472, 606, 480), radius=4, fill=(255, 46, 77, 255))
    d.rounded_rectangle((620, 472, 660, 480), radius=4, fill=(255, 160, 90, 255))
    return img.convert("RGB")


def main():
    master = make_master(1024, False)
    MASTER.parent.mkdir(parents=True, exist_ok=True)
    master.save(MASTER)
    round_master = make_master(1024, True)
    sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for density, px in sizes.items():
        folder = RES / f"mipmap-{density}"
        folder.mkdir(parents=True, exist_ok=True)
        master.resize((px, px), Image.LANCZOS).save(folder / "ic_launcher.png")
        round_master.resize((px, px), Image.LANCZOS).save(folder / "ic_launcher_round.png")
    # 应用内大图占位/关于可复用
    drawable = RES / "drawable-nodpi"
    drawable.mkdir(parents=True, exist_ok=True)
    master.resize((512, 512), Image.LANCZOS).save(drawable / "brand_logo.png")
    banner = make_banner(master)
    banner.save(drawable / "tv_banner.png")
    banner.resize((640, 360), Image.LANCZOS).save(ROOT / "build" / "brand-banner-preview.png")
    master.resize((512, 512), Image.LANCZOS).save(ROOT / "build" / "brand-icon-preview.png")
    print("generated icon mipmaps", sizes, "banner", banner.size)


if __name__ == "__main__":
    main()
