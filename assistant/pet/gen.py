"""Pixel cat secretary: procedural sprite frames -> preview PNG + Kotlin strings."""
import sys
from PIL import Image

W, H = 32, 32
PAL = {
    'K': (59, 42, 32),     # outline
    'O': (240, 160, 75),   # orange fur
    'o': (214, 128, 50),   # stripes / shade
    'W': (255, 243, 224),  # cream
    'P': (244, 150, 165),  # pink
    'E': (40, 30, 25),     # eyes
    'G': (60, 60, 70),     # glasses frame
    'L': (205, 232, 255),  # lens
    'N': (58, 82, 120),    # vest
    'n': (42, 60, 92),     # vest shade
    'B': (45, 45, 55),     # phone body
    'S': (120, 210, 255),  # phone screen
    's': (230, 250, 255),  # screen sparkle
    'Z': (150, 160, 200),  # zzz
    'H': (255, 255, 255),  # highlight
}

def blank():
    return [['.'] * W for _ in range(H)]

def put(g, x, y, c):
    if 0 <= x < W and 0 <= y < H:
        g[y][x] = c

def ellipse(g, cx, cy, rx, ry, c):
    for y in range(H):
        for x in range(W):
            if ((x - cx + .5) / rx) ** 2 + ((y - cy + .5) / ry) ** 2 <= 1:
                g[y][x] = c

def rect(g, x0, y0, x1, y1, c):
    for y in range(y0, y1 + 1):
        for x in range(x0, x1 + 1):
            put(g, x, y, c)

def tri(g, pts, c):
    (ax, ay), (bx, by), (cx, cy) = pts
    def s(px, py, qx, qy, rx, ry): return (px - rx) * (qy - ry) - (qx - rx) * (py - ry)
    for y in range(H):
        for x in range(W):
            px, py = x + .5, y + .5
            d1 = s(px, py, ax, ay, bx, by); d2 = s(px, py, bx, by, cx, cy); d3 = s(px, py, cx, cy, ax, ay)
            if not ((d1 < 0 or d2 < 0 or d3 < 0) and (d1 > 0 or d2 > 0 or d3 > 0)):
                g[y][x] = c

def outline(g):
    out = [r[:] for r in g]
    for y in range(H):
        for x in range(W):
            if g[y][x] != '.':
                continue
            for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                xx, yy = x + dx, y + dy
                if 0 <= xx < W and 0 <= yy < H and g[yy][xx] not in '.KZ':
                    out[y][x] = 'K'; break
    return out

def cat(eyes='open', mouth='smile', phone=False, tap=0, tail=0, dy=0, zz=0, ear=0):
    g = blank()
    # tail (behind body)
    tx = 24
    if tail == 0:
        for i, (x, y) in enumerate([(23, 27), (24, 26), (25, 25), (26, 24), (26, 23), (26, 22), (25, 21)]):
            rect(g, x, y, x + 1, y + 1, 'O')
        rect(g, 25, 20, 26, 21, 'o')
    else:
        for x, y in [(23, 27), (24, 27), (25, 26), (26, 25), (27, 24), (27, 23), (27, 22)]:
            rect(g, x, y, x + 1, y + 1, 'O')
        rect(g, 27, 21, 28, 22, 'o')
    # body
    ellipse(g, 16, 25 + dy, 8, 6, 'O')
    # vest
    for y in range(22 + dy, 31):
        for x in range(9, 24):
            if g[y][x] == 'O' and not (14 <= x <= 17 and y < 26 + dy):
                g[y][x] = 'N'
    rect(g, 15, 22 + dy, 16, 30, 'W')  # shirt
    put(g, 15, 24 + dy, 'n'); put(g, 16, 26 + dy, 'n')  # buttons
    # back paws
    ellipse(g, 11, 30, 3, 1.6, 'W'); ellipse(g, 21, 30, 3, 1.6, 'W')
    # ears
    hy = 12 + dy
    tri(g, [(7, hy - 1), (9 - ear, hy - 10), (14, hy - 5)], 'O')
    tri(g, [(25, hy - 1), (23 + ear, hy - 10), (18, hy - 5)], 'O')
    tri(g, [(9, hy - 3), (10 - ear, hy - 8), (13, hy - 5)], 'P')
    tri(g, [(23, hy - 3), (22 + ear, hy - 8), (19, hy - 5)], 'P')
    # head
    ellipse(g, 16, hy + 1, 9.5, 7, 'O')
    # stripes
    for x in (14, 16, 18):
        rect(g, x, hy - 5, x, hy - 4, 'o')
    put(g, 7, hy + 1, 'o'); put(g, 7, hy + 3, 'o'); put(g, 25, hy + 1, 'o'); put(g, 25, hy + 3, 'o')
    # muzzle
    ellipse(g, 16, hy + 4, 4.2, 2.6, 'W')
    # glasses + eyes
    for ex in (9, 18):
        rect(g, ex, hy - 1, ex + 4, hy + 3, 'G')
        rect(g, ex + 1, hy, ex + 3, hy + 2, 'L')
        if eyes == 'open':
            rect(g, ex + 2, hy, ex + 2, hy + 1, 'E'); put(g, ex + 1, hy, 'H')
        elif eyes in ('blink', 'closed'):
            rect(g, ex + 1, hy + 1, ex + 3, hy + 1, 'E')
        elif eyes == 'look':
            rect(g, ex + 2, hy + 1, ex + 2, hy + 2, 'E')
    rect(g, 14, hy, 17, hy, 'G')  # bridge
    put(g, 8, hy, 'G'); put(g, 23, hy, 'G')  # temples
    # cheeks
    put(g, 9, hy + 4, 'P'); put(g, 23, hy + 4, 'P')
    # nose & mouth
    rect(g, 15, hy + 3, 16, hy + 3, 'P')
    if mouth == 'smile':
        put(g, 14, hy + 5, 'E'); put(g, 15, hy + 6, 'E'); put(g, 16, hy + 6, 'E'); put(g, 17, hy + 5, 'E')
    elif mouth == 'open':
        rect(g, 15, hy + 5, 16, hy + 6, 'E'); put(g, 15, hy + 6, 'P'); put(g, 16, hy + 6, 'P')
    elif mouth == 'flat':
        rect(g, 15, hy + 5, 16, hy + 5, 'E')
    # front paws / phone
    if phone:
        rect(g, 12, 21 + dy, 19, 28 + dy, 'B')
        rect(g, 13, 22 + dy, 18, 27 + dy, 'S')
        sx = 13 + (tap * 2) % 6
        put(g, sx, 23 + dy, 's'); put(g, 14, 25 + dy, 's'); put(g, 16, 25 + dy, 's')
        lp = 1 if tap % 2 == 0 else 0
        ellipse(g, 11.5, 25 + dy - lp, 2, 1.6, 'W'); ellipse(g, 20.5, 25 + dy - (1 - lp), 2, 1.6, 'W')
    else:
        ellipse(g, 13, 27 + dy, 2, 1.6, 'W'); ellipse(g, 19, 27 + dy, 2, 1.6, 'W')
    g = outline(g)
    # zzz (no outline)
    if zz:
        def z(x0, y0):
            for x, y in [(0, 0), (1, 0), (2, 0), (3, 0), (2, 1), (1, 2), (0, 3), (1, 3), (2, 3), (3, 3)]:
                put(g, x0 + x, y0 + y, 'Z')
        z(25, 5) if zz == 1 else z(24, 4)
        if zz == 2:
            z(28, 0)
    return g

FRAMES = {
    'idle':  [cat(), cat(tail=1), cat(), cat(eyes='blink', tail=1)],
    'work':  [cat(eyes='look', mouth='flat', phone=True, tap=t, tail=t % 2) for t in range(4)],
    'talk':  [cat(mouth='open', ear=1), cat(mouth='smile'), cat(mouth='open', tail=1), cat(mouth='smile', tail=1)],
    'listen': [cat(mouth='flat', ear=1), cat(mouth='flat', ear=1, tail=1)],
    'sleep': [cat(eyes='closed', mouth='flat', dy=1, zz=1), cat(eyes='closed', mouth='flat', dy=1, zz=2)],
}

def img(g, s=8):
    im = Image.new('RGBA', (W * s, H * s), (0, 0, 0, 0))
    px = im.load()
    for y in range(H):
        for x in range(W):
            c = g[y][x]
            if c != '.':
                for yy in range(s):
                    for xx in range(s):
                        px[x * s + xx, y * s + yy] = PAL[c] + (255,)
    return im

if __name__ == '__main__':
    out = sys.argv[1]
    rows = list(FRAMES.items())
    cols = max(len(v) for _, v in rows)
    sheet = Image.new('RGBA', (cols * 32 * 8 + (cols + 1) * 16, len(rows) * (32 * 8 + 16) + 16), (235, 238, 245, 255))
    for r, (_, fr) in enumerate(rows):
        for c, g in enumerate(fr):
            sheet.alpha_composite(img(g), (16 + c * (32 * 8 + 16), 16 + r * (32 * 8 + 16)))
    sheet.save(out + '/preview.png')
    # Kotlin
    with open(out + '/PetSprites.kt', 'w') as f:
        f.write('package com.ourhome.ledger\n\n/** 비서 고양이 도트 그림 (32x32, 코드로 생성: scratchpad gen.py) */\nobject PetSprites {\n')
        f.write('    val PAL = mapOf(' + ', '.join(f"'{k}' to 0xFF{r:02X}{g:02X}{b:02X}.toInt()" for k, (r, g, b) in PAL.items()) + ')\n')
        f.write('    val FRAMES: Map<String, List<List<String>>> = mapOf(\n')
        for name, fr in FRAMES.items():
            f.write(f'        "{name}" to listOf(\n')
            for g in fr:
                f.write('            listOf(' + ', '.join('"' + ''.join(r) + '"' for r in g) + '),\n')
            f.write('        ),\n')
        f.write('    )\n}\n')
