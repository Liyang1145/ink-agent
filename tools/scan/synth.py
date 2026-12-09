#!/usr/bin/env python3
"""Synthetic test photos for v0.6.32 扫描化/裁剪: shaded grid paper with handwriting + print, perspective on a desk.
Writes into the given dir: syn_flat.jpg (+ syn_flat_gt.png ink mask), syn_desk.jpg (+ syn_desk_quad.json), syn_screen.png."""
import sys, json, math, random
import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageFilter

out = sys.argv[1] if len(sys.argv) > 1 else '.'
rnd = random.Random(7); rs = np.random.RandomState(7)
W, H = 1400, 1900
SERIF = '/usr/share/fonts/truetype/dejavu/DejaVuSerif.ttf'

def paper_and_ink():
    paper = Image.new('RGB', (W, H), (246, 243, 236))
    d = ImageDraw.Draw(paper)
    for x in range(30, W, 44): d.line([(x, 0), (x, H)], fill=(196, 214, 236), width=2)
    for y in range(30, H, 44): d.line([(0, y), (W, y)], fill=(196, 214, 236), width=2)
    d.line([(110, 0), (110, H)], fill=(236, 170, 170), width=2)  # margin line (faint red)
    ink = Image.new('L', (W, H), 0)          # ground-truth ink coverage
    col = Image.new('RGB', (W, H), (0, 0, 0))
    di = ImageDraw.Draw(ink); dc = ImageDraw.Draw(col)
    def stroke(pts, w, c):
        di.line(pts, fill=255, width=w, joint='curve'); dc.line(pts, fill=c, width=w, joint='curve')
        r = w // 2
        for p in (pts[0], pts[-1]):
            di.ellipse([p[0]-r, p[1]-r, p[0]+r, p[1]+r], fill=255); dc.ellipse([p[0]-r, p[1]-r, p[0]+r, p[1]+r], fill=c)
    # "handwriting": cursive-ish lines of loops
    for row in range(9):
        y0 = 200 + row * 150; x = 160
        colr = (28, 38, 120) if row % 3 else (20, 20, 24)
        w = 5 if row % 2 else 4
        while x < W - 200:
            n = rnd.randint(3, 7); pts = []
            for k in range(n * 12):
                t = k / 12.0
                pts.append((x + t * 22 + 8 * math.sin(t * 6.3), y0 + 26 * math.sin(t * 3.1 + row) * (0.6 + 0.4 * math.cos(t * 1.7))))
            stroke(pts, w, colr)
            x += n * 22 + rnd.randint(30, 60)
    # pencil strokes (faint grey)
    for k in range(5):
        y = 1560 + k * 18
        stroke([(180 + 40 * k, y), (600 + 40 * k, y - 60)], 3, (105, 105, 110))
    # printed text
    f = ImageFont.truetype(SERIF, 46)
    for (tx, ty, s) in [(160, 90, 'Theorem 1.  f(x) = sum a_n x^n'), (160, 1700, 'Proof:  |f\'(x)| <= |f(x)|  =>  f = 0.')]:
        di.text((tx, ty), s, font=f, fill=255); dc.text((tx, ty), s, font=f, fill=(15, 15, 15))
    stroke([(170, 1770), (900, 1770)], 4, (200, 30, 40))  # red underline
    a = np.asarray(ink, np.float32) / 255.0
    p = np.asarray(paper, np.float32); c = np.asarray(col, np.float32)
    img = p * (1 - a[..., None]) + c * a[..., None]
    return img, a

def shade(img):
    yy, xx = np.mgrid[0:img.shape[0], 0:img.shape[1]].astype(np.float32)
    h, w = img.shape[:2]
    g = 1.0 - 0.42 * (xx / w * 0.6 + yy / h * 0.4)                      # light falls off to the lower right
    blob = np.exp(-(((xx - 0.72 * w) / (0.22 * w)) ** 2 + ((yy - 0.35 * h) / (0.18 * h)) ** 2))
    g = g * (1 - 0.35 * blob)                                              # soft hand shadow
    g = g * (0.97 + 0.03 * np.sin(yy / 37.0))                              # slight banding
    out = img * g[..., None] * np.array([1.0, 0.98, 0.93], np.float32)     # warm light
    out += rs.normal(0, 4.0, out.shape)
    return np.clip(out, 0, 255).astype(np.uint8)

img, gt = paper_and_ink()
flat = Image.fromarray(shade(img)).filter(ImageFilter.GaussianBlur(0.8))
flat.save(f'{out}/syn_flat.jpg', quality=88)
Image.fromarray((gt * 255).astype(np.uint8)).save(f'{out}/syn_flat_gt.png')

# perspective onto a desk
DW, DH = 1500, 2000
desk = np.zeros((DH, DW, 3), np.float32)
yy, xx = np.mgrid[0:DH, 0:DW].astype(np.float32)
wood = 0.5 + 0.5 * np.sin(xx / 13.0 + 3 * np.sin(yy / 90.0))
desk[..., 0] = 105 + 30 * wood; desk[..., 1] = 72 + 20 * wood; desk[..., 2] = 48 + 12 * wood
# a real pinhole camera (principal point at the photo centre) looking at the page tilted in 3-D, so the
# perspective is physically consistent (the app recovers the page's aspect ratio from it)
def project_page():
    f = 1.15 * max(DW, DH)
    ax, ay, az = math.radians(24), math.radians(-12), math.radians(5)   # tilt about x (top away), y, and a small roll
    Rx = np.array([[1, 0, 0], [0, math.cos(ax), -math.sin(ax)], [0, math.sin(ax), math.cos(ax)]])
    Ry = np.array([[math.cos(ay), 0, math.sin(ay)], [0, 1, 0], [-math.sin(ay), 0, math.cos(ay)]])
    Rz = np.array([[math.cos(az), -math.sin(az), 0], [math.sin(az), math.cos(az), 0], [0, 0, 1]])
    R = Rz @ Ry @ Rx
    pw, ph = 1.0, H / W                                   # page in metres-ish
    corners = [(-pw / 2, -ph / 2), (pw / 2, -ph / 2), (pw / 2, ph / 2), (-pw / 2, ph / 2)]
    t = np.array([-0.03, 0.02, 2.05])
    out = []
    for x, y in corners:
        P = R @ np.array([x, y, 0.0]) + t
        out.append((round(DW / 2 + f * P[0] / P[2], 1), round(DH / 2 + f * P[1] / P[2], 1)))
    return out
quad = project_page()  # TL TR BR BL in desk px
def homography(src, dst):
    A = []
    for (x, y), (u, v) in zip(src, dst):
        A.append([x, y, 1, 0, 0, 0, -u * x, -u * y, -u]); A.append([0, 0, 0, x, y, 1, -v * x, -v * y, -v])
    _, _, vt = np.linalg.svd(np.array(A)); Hm = vt[-1].reshape(3, 3); return Hm / Hm[2, 2]
Hinv = homography(quad, [(0, 0), (W, 0), (W, H), (0, H)])  # desk -> paper
den = Hinv[2, 0] * xx + Hinv[2, 1] * yy + Hinv[2, 2]
u = (Hinv[0, 0] * xx + Hinv[0, 1] * yy + Hinv[0, 2]) / den
v = (Hinv[1, 0] * xx + Hinv[1, 1] * yy + Hinv[1, 2]) / den
inside = (u >= 0) & (u < W - 1) & (v >= 0) & (v < H - 1)
pf = img.astype(np.float32)
ui = np.clip(u, 0, W - 2); vi = np.clip(v, 0, H - 2); x0 = ui.astype(int); y0 = vi.astype(int); fx = (ui - x0)[..., None]; fy = (vi - y0)[..., None]
samp = (pf[y0, x0] * (1 - fx) * (1 - fy) + pf[y0, x0 + 1] * fx * (1 - fy) + pf[y0 + 1, x0] * (1 - fx) * fy + pf[y0 + 1, x0 + 1] * fx * fy)
comp = np.where(inside[..., None], samp, desk)
Image.fromarray(shade(comp)).filter(ImageFilter.GaussianBlur(0.9)).save(f'{out}/syn_desk.jpg', quality=88)
json.dump({'quad': quad, 'size': [DW, DH]}, open(f'{out}/syn_desk_quad.json', 'w'))

# screenshot: crisp UI text on white with a grey toolbar
sc = Image.new('RGB', (1280, 800), (255, 255, 255)); d = ImageDraw.Draw(sc)
d.rectangle([0, 0, 1280, 64], fill=(238, 240, 243)); d.rectangle([0, 64, 1280, 65], fill=(210, 212, 216))
f2 = ImageFont.truetype(SERIF, 30); f3 = ImageFont.truetype('/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf', 22)
d.text((24, 18), 'Notes  >  Analysis  >  Week 3', font=f3, fill=(90, 90, 96))
for i, s in enumerate(['Lemma 2.  If |f\'| <= |f| on [0,1] and f(0)=0,', 'then f vanishes identically.  Proof by Gronwall:', 'g(t) = e^{-t} |f(t)|  is non-increasing, g(0) = 0.']):
    d.text((60, 140 + 60 * i), s, font=f2, fill=(20, 20, 20))
d.text((60, 360), 'blue link text', font=f2, fill=(26, 100, 220))
d.rectangle([60, 430, 700, 680], outline=(180, 180, 186), width=2)
d.line([(80, 650), (300, 470), (500, 600), (680, 450)], fill=(220, 40, 40), width=4)
sc.save(f'{out}/syn_screen.png')
print('ok')
