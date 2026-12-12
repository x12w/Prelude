#!/usr/bin/env python3
"""生成应用图标：蓝色渐变底 + 白色键盘，键盘下半部是一根正在振动的弦。
用法：python3 tools/make_icon.py res   （输出各密度 mipmap 与 512px 预览）"""
import math, os, sys
from PIL import Image, ImageDraw, ImageFilter

S = 2048  # 4x 超采样后缩小


def lerp(a, b, t):
    return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3))


def icon(round_shape=False):
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    # 渐变底
    grad = Image.new("RGB", (S, S))
    gp = grad.load()
    c1, c2 = (76, 141, 255), (29, 64, 175)
    for y in range(S):
        for x in range(0, S, 4):
            t = min(1, max(0, (x * 0.45 + y * 0.9) / (S * 1.35)))
            col = lerp(c1, c2, t)
            for k in range(4):
                gp[x + k, y] = col
    mask = Image.new("L", (S, S), 0)
    md = ImageDraw.Draw(mask)
    if round_shape:
        md.ellipse([0, 0, S - 1, S - 1], fill=255)
    else:
        md.rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * 0.23), fill=255)
    img.paste(grad, (0, 0), mask)

    d = ImageDraw.Draw(img)
    # 键盘主体（带柔和投影）
    kx0, ky0, kx1, ky1 = int(S * 0.17), int(S * 0.28), int(S * 0.83), int(S * 0.74)
    shadow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(shadow).rounded_rectangle([kx0, ky0 + 40, kx1, ky1 + 40], radius=int(S * 0.07), fill=(10, 30, 90, 110))
    img.alpha_composite(shadow.filter(ImageFilter.GaussianBlur(40)))
    d.rounded_rectangle([kx0, ky0, kx1, ky1], radius=int(S * 0.07), fill=(255, 255, 255, 255))

    # 两排按键
    key = (220, 231, 251, 255)
    pad = int(S * 0.035)
    cols = 6
    kw = (kx1 - kx0 - pad * (cols + 1)) / cols
    kh = int(S * 0.075)
    for r in range(2):
        y = ky0 + pad + r * (kh + pad * 0.8)
        off = 0 if r == 0 else kw * 0.5
        n = cols if r == 0 else cols - 1
        for i in range(n):
            x = kx0 + pad + off + i * (kw + pad)
            d.rounded_rectangle([x, y, x + kw, y + kh], radius=int(kh * 0.3), fill=key)

    # 弦：两端弦枕 + 振动的弦（主线 + 两道淡残影）
    sy = ky0 + pad + 2 * (kh + pad * 0.8) + int(S * 0.075)
    lx, rx = kx0 + int(S * 0.08), kx1 - int(S * 0.08)
    amp = S * 0.045

    def wave(phase, a):
        pts = []
        for i in range(201):
            t = i / 200
            x = lx + (rx - lx) * t
            y = sy + a * math.sin(math.pi * t) * math.sin(2 * math.pi * 1.5 * t + phase)
            pts.append((x, y))
        return pts

    for a, col, w in [(amp, (147, 190, 255, 140), 22), (-amp * 0.7, (147, 190, 255, 110), 18)]:
        d.line(wave(0, a), fill=col, width=w, joint="curve")
    d.line(wave(0.0, amp * 0.55), fill=(37, 99, 235, 255), width=34, joint="curve")
    for x in (lx, rx):
        d.ellipse([x - 34, sy - 34, x + 34, sy + 34], fill=(29, 64, 175, 255))
    return img


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "res"
    sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    sq, rd = icon(False), icon(True)
    for name, px in sizes.items():
        dd = os.path.join(out, f"mipmap-{name}")
        os.makedirs(dd, exist_ok=True)
        sq.resize((px, px), Image.LANCZOS).save(os.path.join(dd, "ic_launcher.png"))
        # roundIcon 需要 API 25 的 android.jar，暂不生成
    sq.resize((512, 512), Image.LANCZOS).save(os.path.join(out, "..", "icon_preview.png"))


if __name__ == "__main__":
    main()
