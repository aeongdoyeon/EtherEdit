"""Baby tuxedo cat secretary: all animations as one sprite sheet (40x28 cells) + Kotlin index."""
import sys, json, math
from PIL import Image, ImageDraw, ImageFont

CW, CH = 40, 28
PAL = {
    'K': (40, 30, 30),      # outline
    'k': (46, 46, 58),      # black fur
    'x': (74, 74, 90),      # fur highlight
    'w': (255, 255, 255),   # white fur
    'c': (226, 226, 234),   # white shade
    'y': (255, 208, 60),    # eye
    'E': (25, 20, 20),      # pupil / line
    'e': (175, 178, 200),   # closed-eye line on black fur
    'H': (255, 255, 255),   # highlight (no outline)
    'P': (246, 150, 170),   # pink
    'R': (225, 70, 85),     # collar
    'g': (240, 196, 60),    # bell
    'G': (150, 156, 170),   # gray metal
    'D': (90, 96, 112),     # dark gray
    'S': (130, 215, 255),   # screen
    's': (235, 250, 255),   # screen light
    'B': (70, 140, 230),    # water / blue
    'b': (160, 205, 255),   # water light
    'F': (176, 112, 64),    # kibble / wood
    'f': (214, 160, 100),   # light wood / sand
    'n': (120, 80, 50),     # poop brown
    'T': (255, 255, 240),   # paper
    't': (200, 200, 190),   # paper line
    'V': (100, 190, 130),   # green
    'O': (250, 150, 60),    # orange (ball / feather)
    'M': (190, 140, 230),   # purple feather
    'Z': (150, 160, 210),   # zzz
    'Q': (255, 255, 255),   # bubble fill
    'q': (170, 175, 195),   # bubble edge
    'h': (255, 90, 120),    # heart
    'L': (255, 236, 120),   # sparkle
}
NO_OUTLINE = set('ZHqQhLEe')  # these never get the dark outline around them

def blank(): return [['.'] * CW for _ in range(CH)]
def put(g, x, y, c):
    x, y = int(round(x)), int(round(y))
    if 0 <= x < CW and 0 <= y < CH: g[y][x] = c
def ell(g, cx, cy, rx, ry, c):
    for y in range(CH):
        for x in range(CW):
            if ((x - cx + .5) / rx) ** 2 + ((y - cy + .5) / ry) ** 2 <= 1: g[y][x] = c
def rect(g, x0, y0, x1, y1, c):
    for y in range(int(y0), int(y1) + 1):
        for x in range(int(x0), int(x1) + 1): put(g, x, y, c)
def tri(g, pts, c):
    (ax, ay), (bx, by), (cx, cy) = pts
    def s(px, py, qx, qy, rx, ry): return (px - rx) * (qy - ry) - (qx - rx) * (py - ry)
    for y in range(CH):
        for x in range(CW):
            px, py = x + .5, y + .5
            d1, d2, d3 = s(px, py, ax, ay, bx, by), s(px, py, bx, by, cx, cy), s(px, py, cx, cy, ax, ay)
            if not ((d1 < 0 or d2 < 0 or d3 < 0) and (d1 > 0 or d2 > 0 or d3 > 0)): g[y][x] = c
def pix(g, x0, y0, rows, keep_dot=True):
    for j, r in enumerate(rows):
        for i, ch in enumerate(r):
            if ch != '.': put(g, x0 + i, y0 + j, ch)
def outline(g):
    out = [r[:] for r in g]
    for y in range(CH):
        for x in range(CW):
            if g[y][x] != '.': continue
            for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                xx, yy = x + dx, y + dy
                if 0 <= xx < CW and 0 <= yy < CH and g[yy][xx] not in '.K' and g[yy][xx] not in NO_OUTLINE:
                    out[y][x] = 'K'; break
    return out

# ───────────── cat: front view ─────────────
def front(g, cx=20, base=27, eyes='open', mouth='w', ears='norm', paws='down', tail=0, dy=0, squash=0, look=0):
    by = base + dy
    # tail
    tails = [[(cx + 5, by - 2), (cx + 6, by - 3), (cx + 7, by - 4), (cx + 7, by - 5)],
             [(cx + 5, by - 2), (cx + 6, by - 2), (cx + 7, by - 3), (cx + 8, by - 4)],
             [(cx + 5, by - 2), (cx + 6, by - 3), (cx + 6, by - 4), (cx + 6, by - 5)]]
    for x, y in tails[tail % 3]: put(g, x, y, 'k')
    # body
    ell(g, cx, by - 3.5, 4.6 + squash * .5, 3.6 - squash * .5, 'k')
    ell(g, cx, by - 3, 2, 2.6 - squash * .3, 'w')
    # head
    hy = by - 10 + squash
    if ears == 'perk':
        tri(g, [(cx - 6.5, hy - 1.5), (cx - 5, hy - 9), (cx - 1.5, hy - 4)], 'k'); tri(g, [(cx + 6.5, hy - 1.5), (cx + 5, hy - 9), (cx + 1.5, hy - 4)], 'k')
    elif ears == 'down':
        tri(g, [(cx - 7.5, hy - 0), (cx - 7, hy - 4), (cx - 2.5, hy - 3)], 'k'); tri(g, [(cx + 7.5, hy - 0), (cx + 7, hy - 4), (cx + 2.5, hy - 3)], 'k')
    else:
        tri(g, [(cx - 6.8, hy - 1), (cx - 5.2, hy - 7.8), (cx - 1.2, hy - 3.6)], 'k'); tri(g, [(cx + 6.8, hy - 1), (cx + 5.2, hy - 7.8), (cx + 1.2, hy - 3.6)], 'k')
    ell(g, cx, hy, 6.4, 4.9, 'k')
    pe = 1 if ears == 'perk' else 0
    put(g, cx - 5, hy - 4 - pe, 'P'); put(g, cx + 4, hy - 4 - pe, 'P'); put(g, cx - 5, hy - 3 - pe, 'P'); put(g, cx + 4, hy - 3 - pe, 'P')
    ell(g, cx, hy + 2.5, 3, 1.8, 'w')
    put(g, cx - 1, hy - 4, 'x'); put(g, cx, hy - 4, 'x')
    # eyes
    ex = [cx - 4 + look, cx + 2 + look]; ey = hy - 2
    eyes = {'open': 'closed', 'up': 'closed', 'wide': 'happy'}.get(eyes, eyes)   # 주인이 고른 얼굴: 늘 실눈(ㅡ ㅡ)
    for x in ex:
        if eyes in ('open', 'wide'):
            pix(g, x, ey - (1 if eyes == 'wide' else 0), ['Hyy', 'yEy', 'yyy'] if eyes == 'open' else ['Hyy', 'yEy', 'yEy', 'yyy'])
        elif eyes == 'up':
            pix(g, x, ey, ['yEy', 'Hyy', 'yyy'])
        elif eyes == 'happy':
            pix(g, x, ey + 1, ['.e.', 'e.e'])
        elif eyes in ('closed', 'blink'):
            pix(g, x, ey + 2, ['eee'])
        elif eyes == 'squint':
            pix(g, x, ey, ['e..', '.ee', 'e..'] if x == ex[0] else ['..e', 'ee.', '..e'])
    # nose & mouth
    put(g, cx, hy + 2, 'P')
    if mouth == 'w': put(g, cx - 1, hy + 3, 'E'); put(g, cx + 1, hy + 3, 'E')
    elif mouth == 'open': rect(g, cx - 1, hy + 3, cx + 1, hy + 4, 'E'); put(g, cx, hy + 4, 'P')
    elif mouth == 'o': put(g, cx, hy + 3, 'E'); put(g, cx, hy + 4, 'E')
    elif mouth == 'tongue': put(g, cx - 1, hy + 3, 'E'); put(g, cx + 1, hy + 3, 'E'); put(g, cx, hy + 4, 'P')
    elif mouth == 'flat': rect(g, cx - 1, hy + 3, cx + 1, hy + 3, 'E')
    # cheeks
    # collar + bell
    put(g, cx - 2, hy + 5, 'R'); put(g, cx + 2, hy + 5, 'R'); put(g, cx - 1, hy + 5, 'R'); put(g, cx + 1, hy + 5, 'R'); put(g, cx, hy + 5, 'g'); put(g, cx, hy + 6, 'g')
    # paws
    if paws == 'down':
        ell(g, cx - 2, by - 0.5, 1.6, 1, 'w'); ell(g, cx + 2, by - 0.5, 1.6, 1, 'w')
    elif paws in ('left_up', 'right_up', 'both_up', 'chin', 'tapL', 'tapR'):
        if paws in ('left_up', 'both_up'): ell(g, cx - 5, hy + 3, 1.5, 1.3, 'w')
        if paws in ('right_up', 'both_up'): ell(g, cx + 5, hy + 3, 1.5, 1.3, 'w')
        if paws == 'chin': ell(g, cx - 2.5, hy + 4.5, 1.5, 1.2, 'w')
        if paws == 'tapL': ell(g, cx - 3, by - 3.5, 1.5, 1.1, 'w'); ell(g, cx + 3, by - 2.5, 1.5, 1.1, 'w')
        if paws == 'tapR': ell(g, cx - 3, by - 2.5, 1.5, 1.1, 'w'); ell(g, cx + 3, by - 3.5, 1.5, 1.1, 'w')
        if paws not in ('both_up',): pass
        ell(g, cx - 2, by - 0.3, 1.5, 0.8, 'w') if paws not in ('tapL', 'tapR') else None
        ell(g, cx + 2, by - 0.3, 1.5, 0.8, 'w') if paws not in ('tapL', 'tapR') else None
    elif paws == 'hold':  # holding something in front of chest
        ell(g, cx - 3, by - 4, 1.4, 1.1, 'w'); ell(g, cx + 3, by - 4, 1.4, 1.1, 'w')
    return g

# ───────────── cat: side view (facing right) ─────────────
def side(g, cx=18, base=27, eyes='open', mouth='none', leg=0, head_dy=0, tail=0, ears='norm', crouch=0, butt=0, run=False):
    by = base
    bodyy = by - 4 + crouch
    # tail
    tails = [[(cx - 6, bodyy - 1), (cx - 7, bodyy - 2), (cx - 8, bodyy - 3), (cx - 8, bodyy - 4), (cx - 7, bodyy - 5)],
             [(cx - 6, bodyy - 1), (cx - 7, bodyy - 2), (cx - 8, bodyy - 2), (cx - 9, bodyy - 3), (cx - 9, bodyy - 4)],
             [(cx - 6, bodyy), (cx - 7, bodyy), (cx - 8, bodyy - 1), (cx - 9, bodyy - 1), (cx - 10, bodyy - 2)]]
    for x, y in tails[tail % 3]: put(g, x, y - butt, 'k')
    # legs (4): back x cx-4, cx-2 ; front x cx+2, cx+4
    if run:
        lp = [[(-5, 0), (-3, -1), (3, -1), (5, 0)], [(-6, -1), (-4, 0), (4, 0), (6, -1)], [(-4, -1), (-2, 0), (2, 0), (4, -1)], [(-5, 0), (-3, 0), (3, 0), (5, 0)]][leg % 4]
    else:
        lp = [[(-4, 0), (-2, -1), (2, 0), (4, -1)], [(-4, -1), (-2, 0), (2, -1), (4, 0)], [(-4, 0), (-2, 0), (2, 0), (4, 0)], [(-4, 0), (-2, 0), (2, 0), (4, 0)]][leg % 4]
    for i, (lx, ly) in enumerate(lp):
        top = bodyy + 1 - (butt if i < 2 else 0)
        rect(g, cx + lx, top, cx + lx, by - 1 + ly, 'k'); put(g, cx + lx, by - 1 + ly, 'w')
    # body
    ell(g, cx - 0.5, bodyy, 6, 3.2, 'k')
    if butt: ell(g, cx - 3.5, bodyy - butt, 3.5, 2.8, 'k')
    ell(g, cx + 3, bodyy + 1, 2, 1.8, 'w')
    # head
    hx, hy = cx + 6, by - 10 + head_dy + crouch
    if ears == 'perk':
        tri(g, [(hx - 5, hy - 1), (hx - 3.5, hy - 7.5), (hx - 0.5, hy - 3)], 'k'); tri(g, [(hx - 0.5, hy - 3), (hx + 2, hy - 7.5), (hx + 3.5, hy - 1.5)], 'k')
    else:
        tri(g, [(hx - 5, hy - 1), (hx - 3.8, hy - 7.5), (hx - 0.5, hy - 3.5)], 'k'); tri(g, [(hx - 0.8, hy - 3.5), (hx + 1.6, hy - 7.5), (hx + 3.8, hy - 1.5)], 'k')
    ell(g, hx, hy, 5.2, 4.6, 'k')
    ell(g, hx + 3, hy + 2, 2.2, 1.6, 'w')
    ex, ey = hx + 1, hy - 1
    if eyes == 'open': pix(g, ex, ey - 1, ['Hy', 'yE', 'yy'])
    elif eyes in ('closed', 'blink'): rect(g, ex, ey + 1, ex + 1, ey + 1, 'e')
    elif eyes == 'happy': put(g, ex, ey + 1, 'e'); put(g, ex + 1, ey, 'e'); put(g, ex + 2, ey + 1, 'e')
    elif eyes == 'down': pix(g, ex, ey - 1, ['yy', 'Hy', 'yE'])
    put(g, hx + 5, hy + 1, 'P')
    if mouth == 'tongue': put(g, hx + 5, hy + 3, 'P'); put(g, hx + 4, hy + 3, 'P')
    elif mouth == 'open': rect(g, hx + 3, hy + 3, hx + 4, hy + 3, 'E')
    elif mouth == 'chew': put(g, hx + 4, hy + 3, 'E')
    put(g, hx - 2, hy + 4, 'R'); put(g, hx - 1, hy + 4, 'g')
    return g

# ───────────── cat: sleeping loaf (front-ish, curled) ─────────────
def curled(g, cx=20, base=27, breath=0, tail=0):
    by = base
    ell(g, cx, by - 3, 8 + breath * .3, 3.6 + breath * .3, 'k')
    for x, y in ([(cx + 6, by - 1), (cx + 5, by), (cx + 3, by), (cx + 1, by), (cx - 1, by)] if tail == 0 else [(cx + 7, by - 2), (cx + 6, by), (cx + 4, by), (cx + 2, by), (cx, by)]):
        put(g, x, y, 'k')
    hx, hy = cx - 3, by - 5
    tri(g, [(hx - 5.5, hy), (hx - 4.5, hy - 5), (hx - 1, hy - 2.5)], 'k'); tri(g, [(hx + 5, hy), (hx + 4, hy - 5), (hx + 1, hy - 2.5)], 'k')
    ell(g, hx, hy, 5.5, 4, 'k')
    put(g, hx - 4, hy - 2, 'P'); put(g, hx + 3, hy - 2, 'P')
    ell(g, hx, hy + 2, 2.6, 1.5, 'w')
    rect(g, hx - 3, hy, hx - 1, hy, 'e'); rect(g, hx + 1, hy, hx + 3, hy, 'e')
    put(g, hx, hy + 1, 'P')
    ell(g, hx + 1, by - 0.5, 1.6, 0.9, 'w'); ell(g, hx + 4, by - 0.5, 1.6, 0.9, 'w')
    return g

# ───────────── props ─────────────
def zzz(g, x, y, big=False):
    rows = ['ZZZZZ', '...Z.', '..Z..', '.Z...', 'ZZZZZ'] if big else ['ZZZZ', '..Z.', '.Z..', 'ZZZZ']
    pix(g, x, y, rows)
def heart(g, x, y, big=False):
    pix(g, x, y, ['.h.h.', 'hhhhh', '.hhh.', '..h..'] if big else ['h.h', 'hhh', '.h.'])
def bubble(g, x, y, text):  # thought bubble 13x7 with content
    pix(g, x, y, ['..qqqqqqqqq..', '.qQQQQQQQQQq.', 'qQQQQQQQQQQQq', 'qQQQQQQQQQQQq', '.qQQQQQQQQQq.', '..qqqqqqqqq..'])
    put(g, x + 2, y + 6, 'q'); put(g, x + 1, y + 7, 'q')
    if text == '?': pix(g, x + 5, y + 1, ['EEE.', '...E', '.EE.', '....', '.E..'])
    elif text == '!': pix(g, x + 6, y + 1, ['E', 'E', 'E', '.', 'E'])
    elif text == 'heart': heart(g, x + 5, y + 1)
    else:
        for i in range(int(text)): rect(g, x + 3 + i * 3, y + 2, x + 4 + i * 3, y + 3, 'E')
def waves(g, x, y, n):  # sound waves (listening)
    arcs = [[(0, 1), (1, 0), (1, 2), (0, 3)], [(2, -1), (3, 0), (3, 1), (3, 2), (3, 3), (2, 4)]]
    for i in range(n):
        for dx, dy in arcs[i]: put(g, x + dx, y + dy, 'B')
def sparkle(g, x, y):
    put(g, x, y - 1, 'L'); put(g, x - 1, y, 'L'); put(g, x, y, 'L'); put(g, x + 1, y, 'L'); put(g, x, y + 1, 'L')
def laptop(g, x, y, scr=0):
    rect(g, x, y, x + 9, y + 5, 'G'); rect(g, x + 1, y + 1, x + 8, y + 4, 'D'); put(g, x + 4 + scr % 2, y + 2, 'V')
    rect(g, x - 1, y + 6, x + 10, y + 6, 'G')
def notepad(g, x, y, lines):
    rect(g, x, y, x + 7, y + 3, 'T')
    for i in range(lines): rect(g, x + 1, y + 1 + (i % 2) * 1.5, x + 2 + (i * 2) % 5, y + 1 + (i % 2) * 1.5, 't')
def pencil(g, x, y):
    for i in range(4): put(g, x + i, y - i, 'O')
    put(g, x - 1, y + 1, 'E'); put(g, x + 4, y - 4, 'P')
def magnifier(g, x, y):
    pix(g, x, y, ['.GGG.', 'GbbbG', 'GbsbG', 'GbbbG', '.GGG.'])
    put(g, x - 1, y + 5, 'F'); put(g, x - 2, y + 6, 'F'); put(g, x, y + 4, 'F')
def docbox(g, x, y):
    rect(g, x, y, x + 7, y + 4, 'f'); rect(g, x, y, x + 7, y, 'F'); rect(g, x + 1, y - 2, x + 6, y - 1, 'T'); rect(g, x + 2, y - 3, x + 5, y - 3, 'T')
def phone(g, x, y, flick=0):
    rect(g, x, y, x + 4, y + 6, 'D'); rect(g, x + 1, y + 1, x + 3, y + 5, 'S'); put(g, x + 1 + flick % 3, y + 2 + flick % 2, 's')
def stamp(g, x, y, down):
    rect(g, x, y + (3 if down else 0), x + 2, y + 1 + (3 if down else 0), 'F'); rect(g, x - 1, y + 2 + (3 if down else 0), x + 3, y + 3 + (3 if down else 0), 'R')
def papers(g, x, y, marked):
    rect(g, x, y, x + 8, y + 2, 'T'); rect(g, x + 1, y - 1, x + 7, y - 1, 't')
    if marked: rect(g, x + 3, y, x + 5, y + 1, 'R')
def bowl(g, x, y, kind, level=2):
    rect(g, x, y + 1, x + 6, y + 2, 'B' if kind == 'water' else 'R'); rect(g, x + 1, y + 3, x + 5, y + 3, 'B' if kind == 'water' else 'R')
    if kind == 'water': rect(g, x + 1, y + 1, x + 5, y + 1, 'b')
    else:
        for i in range(level): put(g, x + 1 + i * 2, y, 'F'); put(g, x + 2 + i * 2, y + 1, 'F')
def litter(g, x, y):
    rect(g, x, y, x + 13, y + 4, 'V'); rect(g, x + 1, y, x + 12, y + 1, 'f')
def poop(g, x, y):
    pix(g, x, y, ['.n.', 'nnn', 'nnnn'.ljust(3)[:3]])
def rod(g, tip_x, tip_y, fx, fy):
    # stick from top-left corner area to tip, string down to feather
    for i in range(6): put(g, tip_x - 6 + i, tip_y - 3 + i // 2, 'F')
    for yy in range(tip_y, fy): put(g, tip_x, yy, 't')
    pix(g, fx - 1, fy, ['.M.', 'MOM', '.M.', '.O.'])
def ball(g, x, y, r=0):
    pix(g, x, y, ['.OO.', 'OOLO' if r % 2 == 0 else 'OLOO', 'OOOO', '.OO.'])
def sweat(g, x, y): put(g, x, y, 'b'); put(g, x, y + 1, 'B')
def note(g, x, y): pix(g, x, y, ['.EE', '.E.', 'EE.'])

# ───────────── animations ─────────────
A = {}   # name -> (frames, ms, dx per frame (movement, facing right))
def anim(name, ms, dx=0):
    def deco(fn):
        frames = fn()
        A[name] = (frames, ms, dx)
        return fn
    return deco

def F(**kw):
    g = blank(); front(g, **kw); return outline(g)
def S(**kw):
    g = blank(); side(g, **kw); return outline(g)

@anim('sit', 420)
def _():
    return [F(), F(tail=1), F(), F(tail=2), F(), F(tail=1), F(eyes='blink'), F(tail=2)]

@anim('wait', 380)  # chat open, waiting for me: looks up at you, tail wag
def _():
    return [F(eyes='up', tail=0), F(eyes='up', tail=1), F(eyes='up', tail=2), F(eyes='up', tail=1, ears='perk'), F(eyes='blink', tail=0), F(eyes='up', tail=1)]

@anim('listen', 300)
def _():
    out = []
    for i in range(4):
        g = blank(); front(g, ears='perk', mouth='o' if i % 2 else 'w', eyes='wide' if i == 0 else 'open'); g = outline(g); waves(g, 28, 9, 1 + (i % 2))
        out.append(g)
    return out

@anim('think', 450)
def _():
    out = []
    seq = ['1', '2', '3', '3', '?', '?']
    for i, t in enumerate(seq):
        g = blank(); front(g, eyes='up', look=1, mouth='flat', paws='chin', tail=i % 3); g = outline(g); bubble(g, 26, 0, t); out.append(g)
    return out

@anim('talk', 170)
def _():
    return [F(mouth='open'), F(mouth='w'), F(mouth='open', ears='perk'), F(mouth='w', tail=1)]

@anim('sleep', 900)
def _():
    out = []
    for i in range(4):
        g = blank(); curled(g, breath=i % 2, tail=i // 2 % 2); g = outline(g)
        if i % 2 == 0: zzz(g, 24, 10)
        else: zzz(g, 24, 8); zzz(g, 30, 1, True)
        out.append(g)
    return out

@anim('pet', 220)
def _():
    out = []
    for i in range(6):
        g = blank(); front(g, eyes='happy', mouth='w', ears='down', squash=i % 2, tail=i % 3); g = outline(g)
        heart(g, 27 + (i % 2), 9 - i, i % 3 == 0); heart(g, 9, 11 - i // 2)
        out.append(g)
    return out

# ── work (various) ──
@anim('work_laptop', 160)
def _():
    out = []
    for i in range(6):
        g = blank(); front(g, eyes='open' if i % 5 else 'blink', look=0, mouth='flat', paws='tapL' if i % 2 else 'tapR', tail=i % 3); laptop(g, 15, 18, i)
        g = outline(g)
        if i in (2, 3): sparkle(g, 30, 8)
        out.append(g)
    return out

@anim('work_write', 260)
def _():
    out = []
    for i in range(6):
        g = blank(); front(g, eyes='open', look=1, mouth='tongue' if i % 3 == 0 else 'flat', paws='down', tail=i % 3)
        notepad(g, 22, 23, min(i + 1, 5)); g = outline(g); pencil(g, 23 + i % 3, 21); out.append(g)
    return out

@anim('work_search', 300)
def _():
    out = []
    for i in range(6):
        g = blank(); side(g, cx=16, eyes='open', leg=3, head_dy=1, tail=i % 3); g = outline(g); magnifier(g, 26 + (i % 3), 14 + (i % 2)); out.append(g)
    return out

@anim('work_carry', 160, 1)
def _():
    out = []
    for i in range(4):
        g = blank(); side(g, cx=16, leg=i, tail=i % 2, head_dy=1); docbox(g, 18, 9 + (i % 2)); out.append(outline(g))
    return out

@anim('work_phone', 200)
def _():
    out = []
    for i in range(4):
        g = blank(); front(g, eyes='open', look=0, mouth='flat', paws='hold', tail=i % 3); phone(g, 18, 18, i); g = outline(g)
        out.append(g)
    return out

@anim('work_stamp', 230)
def _():
    out = []
    for i in range(6):
        down = i % 3 == 2
        g = blank(); front(g, cx=16, eyes='squint' if down else 'open', mouth='o' if down else 'flat', paws='down', tail=i % 3)
        papers(g, 23, 24, i >= 2); stamp(g, 26, 16, down); g = outline(g)
        if down: sparkle(g, 31, 20)
        out.append(g)
    return out

def overlay(g, draw):   # 소품을 따로 그려 테두리를 둘러서 얹기
    p = blank(); draw(p); p = outline(p)
    for y in range(CH):
        for x in range(CW):
            if p[y][x] != '.': g[y][x] = p[y][x]
def plane(g, x, y):
    overlay(g, lambda p: pix(p, x, y, ['b....', 'bbb..', '.bbbb', 'bB...', 'B....']))
def envelope(g, x, y):
    overlay(g, lambda p: pix(p, x, y, ['TTTTTT', 'TtTTtT', 'TTttTT', 'TTTTTT']) or put(p, x + 2, y + 3, 'R') or put(p, x + 3, y + 3, 'R'))

@anim('send', 200)   # 비서가 카톡을 보냄: 편지를 들었다가 종이비행기로 슝
def _():
    out = []
    g = blank(); front(g, paws='both_up', mouth='w'); g = outline(g); envelope(g, 18, 6); out.append(g)
    g = blank(); front(g, paws='both_up', mouth='open', ears='perk'); g = outline(g); envelope(g, 18, 5); out.append(g)
    for i, (px_, py_) in enumerate([(24, 8), (28, 5), (32, 3), (35, 1)]):
        g = blank(); front(g, paws='right_up' if i < 2 else 'down', eyes='happy', mouth='open' if i < 2 else 'w', tail=i % 3); g = outline(g)
        plane(g, px_, py_)
        for k in range(i + 1): put(g, px_ - 2 - k * 2, py_ + 3 + k, 't')
        if i == 3: heart(g, 8, 9)
        out.append(g)
    return out

# ── idle life ──
@anim('walk', 150, 1)
def _():
    return [S(leg=i, tail=i % 2) for i in range(4)]

@anim('run', 90, 3)
def _():
    out = []
    for i in range(4):
        g = blank(); side(g, leg=i, run=True, tail=2, ears='perk', head_dy=-(i % 2)); out.append(outline(g))
    return out

@anim('drink', 260)
def _():
    out = []
    for i in range(6):
        g = blank(); side(g, cx=14, crouch=1, head_dy=4, eyes='closed', mouth='tongue' if i % 2 else 'none', tail=i % 3); bowl(g, 23, 23, 'water'); g = outline(g)
        if i % 2: put(g, 26, 22, 'b')
        out.append(g)
    return out

@anim('eat', 240)
def _():
    out = []
    for i in range(6):
        g = blank(); side(g, cx=14, crouch=1, head_dy=4, eyes='happy', mouth='chew' if i % 2 else 'none', tail=i % 3); bowl(g, 23, 23, 'food', 3 - i // 2); g = outline(g)
        if i % 2: put(g, 30, 25, 'F')
        out.append(g)
    return out

@anim('poop', 420)
def _():
    out = []
    # squat & concentrate (face)
    for i in range(4):
        g = blank(); litter(g, 13, 23); front(g, base=26, eyes='squint', mouth='flat', squash=1, tail=i % 2); g = outline(g)
        if i >= 1: sweat(g, 28, 12 + i % 2)
        out.append(g)
    # done: proud, scratch sand
    for i in range(4):
        g = blank(); litter(g, 13, 23); front(g, base=26, eyes='happy', mouth='w', paws='left_up' if i % 2 else 'down', tail=i % 3); g = outline(g)
        if i % 2: put(g, 12, 20, 'f'); put(g, 11, 19, 'f'); put(g, 13, 18, 'f')
        if i >= 2: sparkle(g, 30, 7)
        out.append(g)
    return out

@anim('fish', 200)
def _():
    out = []
    fy = [12, 9, 11, 7, 10, 8]
    for i in range(6):
        g = blank(); hit = i in (1, 3)
        front(g, cx=17, eyes='wide' if hit else 'up', look=1, mouth='open' if hit else 'w', paws='right_up' if hit else 'down', ears='perk', tail=i % 3)
        g = outline(g); rod(g, 24, 0, 24, fy[i]); out.append(g)
    return out

@anim('ball', 180, 1)
def _():
    out = []
    for i in range(4):
        g = blank(); side(g, cx=14, leg=i, tail=i % 2, head_dy=1, eyes='open'); g = outline(g); ball(g, 26 + (i % 2), 23, i); out.append(g)
    return out

@anim('groom', 330)
def _():
    out = []
    for i in range(4):
        g = blank(); front(g, eyes='closed', mouth='tongue' if i % 2 else 'w', paws='left_up', tail=i % 3); out.append(outline(g))
    return out

@anim('stretch', 500)
def _():
    return [outline(side(blank(), cx=17, crouch=2, butt=2, head_dy=2, eyes='closed', mouth='open', tail=1)),
            outline(side(blank(), cx=17, crouch=2, butt=3, head_dy=3, eyes='closed', mouth='open', tail=2)),
            S(cx=17, eyes='happy', tail=0, leg=3)]

@anim('jump', 120, 2)
def _():
    return [S(leg=3, crouch=1, tail=1), S(leg=0, run=True, head_dy=-1, tail=2), S(leg=1, run=True, head_dy=-2, tail=2), S(leg=2, run=True, tail=1)]

def side_fix(): pass

def kotlin(path):
    m = {}
    names = list(A.keys()); fi = 0
    with open(path, 'w') as f:
        f.write('package com.ourhome.ledger\n\n/** 아기 턱시도 비서 고양이 동작 목록 (res/drawable-nodpi/pet_tux.png 한 칸 40x28). assistant/pet/tux.py로 만듦 */\nobject PetAnims {\n')
        f.write('    class Anim(val frames: IntArray, val ms: Long, val dx: Int)\n    const val COLS = 12\n    const val CW = 40\n    const val CH = 28\n    val A: Map<String, Anim> = mapOf(\n')
        for n in names:
            fr, ms, dx = A[n]
            f.write(f'        "{n}" to Anim(intArrayOf({", ".join(str(i) for i in range(fi, fi + len(fr)))}), {ms}L, {dx}),\n')
            fi += len(fr)
        f.write('    )\n}\n')

if __name__ == '__main__':
    out = sys.argv[1]
    names = list(A.keys())
    frames = []; index = {}
    for n in names:
        fr, ms, dx = A[n]
        index[n] = {'f': list(range(len(frames), len(frames) + len(fr))), 'ms': ms, 'dx': dx}
        frames.extend(fr)
    cols = 12
    rows = (len(frames) + cols - 1) // cols
    sheet = Image.new('RGBA', (cols * CW, rows * CH), (0, 0, 0, 0)); px = sheet.load()
    for i, g in enumerate(frames):
        ox, oy = (i % cols) * CW, (i // cols) * CH
        for y in range(CH):
            for x in range(CW):
                if g[y][x] != '.': px[ox + x, oy + y] = PAL[g[y][x]] + (255,)
    sheet.save(out + '/pet_tux.png')
    json.dump({'cols': cols, 'cw': CW, 'ch': CH, 'anims': index}, open(out + '/pet_tux.json', 'w'))
    # preview: each anim row, scaled
    s = 5
    font = ImageFont.truetype('/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc', 22)
    maxf = max(len(A[n][0]) for n in names)
    pv = Image.new('RGBA', (160 + maxf * (CW * s + 8), len(names) * (CH * s + 8) + 8), (236, 239, 246, 255)); d = ImageDraw.Draw(pv)
    for r, n in enumerate(names):
        d.text((8, 8 + r * (CH * s + 8) + CH * s // 2 - 11), n, fill=(30, 30, 40), font=font)
        for c, fi in enumerate(index[n]['f']):
            tile = sheet.crop(((fi % cols) * CW, (fi // cols) * CH, (fi % cols + 1) * CW, (fi // cols + 1) * CH)).resize((CW * s, CH * s), Image.NEAREST)
            bx, byy = 160 + c * (CW * s + 8), 8 + r * (CH * s + 8)
            d.rectangle([bx, byy, bx + CW * s - 1, byy + CH * s - 1], fill=(255, 255, 255))
            pv.alpha_composite(tile, (bx, byy))
    pv.save(out + '/tux_preview.png')
    print(len(frames), 'frames', len(names), 'anims')
    kotlin(out + '/PetAnims.kt')

