"""10 small cute chibi cats: different shapes, sizes, coats, poses."""
import sys
from PIL import Image, ImageDraw, ImageFont
import gen
from gen import blank, put, ellipse, rect, tri, outline

gen.PAL.update({
    'w': (255, 255, 255), 'c': (238, 232, 226),            # white cat / shade
    'O': (245, 168, 80), 'o': (222, 132, 52),               # cheese
    'k': (52, 50, 60), 'x': (78, 76, 90),                  # black
    'C': (247, 236, 218), 'm': (118, 88, 70),               # cream / siamese mask
    'r': (110, 112, 125), 'R': (225, 70, 85),              # gray stripe / red
    'u': (170, 175, 190), 'U': (140, 146, 165),             # gray / darker gray
    'v': (160, 178, 205), 'V': (130, 150, 180),             # blue-gray
    'Y': (250, 205, 60),
    'b': (110, 170, 240), 'y': (255, 214, 70),              # blue / yellow eye
    'n': (90, 70, 60), 'f': (240, 140, 160),               # calico brown / bow pink
    'g': (210, 175, 70),                                    # bell gold
})

def eyes(g, xs, y, kind, iris='E'):
    for x in xs:
        if kind == 'dot':
            rect(g, x, y, x, y + 1, 'E')
        elif kind == 'big':
            rect(g, x, y, x + 1, y + 1, iris); put(g, x, y, 'H')
            if iris != 'E': put(g, x + 1, y + 1, 'E')
        elif kind == 'happy':
            put(g, x, y + 1, 'E'); put(g, x + 1, y, 'E'); put(g, x + 2, y + 1, 'E')
        elif kind == 'line':
            rect(g, x, y + 1, x + 1, y + 1, 'E')

def face(g, cx, y, cheeks=True, mouth=True, nose='P'):
    put(g, cx, y, nose)
    if mouth:
        put(g, cx - 1, y + 1, 'E'); put(g, cx + 1, y + 1, 'E')
    if cheeks:
        put(g, cx - 4, y, 'P'); put(g, cx + 4, y, 'P')

def ears(g, cx, top, half, fur, inner='P', fold=False):
    if fold:
        tri(g, [(cx - half - 2, top + 2), (cx - half + 3, top + 1), (cx - half, top + 5)], fur)
        tri(g, [(cx + half + 2, top + 2), (cx + half - 3, top + 1), (cx + half, top + 5)], fur)
        return
    tri(g, [(cx - half - 1.5, top + 6), (cx - half + 0.5, top - 0.5), (cx - half + 4, top + 5)], fur)
    tri(g, [(cx + half + 1.5, top + 6), (cx + half - 0.5, top - 0.5), (cx + half - 4, top + 5)], fur)
    put(g, cx - half, top + 3, inner); put(g, cx + half - 1, top + 3, inner); put(g, cx - half + 1, top + 4, inner); put(g, cx + half - 2, top + 4, inner)

def mochi():  # 1 white mochi blob
    g = blank()
    ears(g, 16, 15, 5, 'w')
    ellipse(g, 16, 24, 9, 7, 'w')
    ellipse(g, 16, 29.5, 7, 1.5, 'c')
    eyes(g, (12, 19), 22, 'dot'); face(g, 16, 25)
    put(g, 11, 29, 'c'); put(g, 21, 29, 'c')
    return outline(g)

def loaf():  # 2 cheese loaf, happy eyes
    g = blank()
    for x, y in [(25, 27), (26, 26), (27, 25)]: rect(g, x, y, x + 1, y + 1, 'O')
    ellipse(g, 16, 25.5, 9, 5, 'O')
    ears(g, 16, 13, 5, 'O')
    ellipse(g, 16, 20, 7, 5.5, 'O')
    for x in (14, 16, 18): put(g, x, 16, 'o')
    for x in (10, 13, 19, 22): rect(g, x, 25, x, 27, 'o')
    eyes(g, (11, 18), 19, 'happy'); face(g, 16, 21)
    ellipse(g, 12.5, 29.5, 2, 1, 'C'); ellipse(g, 19.5, 29.5, 2, 1, 'C')
    return outline(g)

def tux_kitten():  # 3 tiny tuxedo kitten, bell
    g = blank()
    ellipse(g, 16, 27, 4.5, 3.5, 'k'); ellipse(g, 16, 27.5, 2, 2.5, 'w')
    ears(g, 16, 14, 5, 'k')
    ellipse(g, 16, 20, 6.5, 5, 'k')
    ellipse(g, 16, 22.5, 3, 1.8, 'w')
    eyes(g, (12, 18), 19, 'big', 'y'); face(g, 16, 22, cheeks=True)
    put(g, 15, 24, 'g'); put(g, 16, 24, 'g'); put(g, 14, 24, 'R'); put(g, 17, 24, 'R')
    ellipse(g, 14, 30, 1.5, 1, 'w'); ellipse(g, 18, 30, 1.5, 1, 'w')
    for x, y in [(21, 29), (22, 28), (23, 27), (23, 26)]: put(g, x, y, 'k')
    return outline(g)

def calico():  # 4 calico with bow
    g = blank()
    for x, y in [(22, 29), (23, 28), (24, 27), (24, 26), (23, 25)]: rect(g, x, y, x + 1, y, 'n')
    ellipse(g, 16, 26, 6, 4.5, 'w')
    ears(g, 16, 11, 6, 'w')
    ellipse(g, 16, 18, 8, 6, 'w')
    ellipse(g, 11, 15.5, 3, 2.5, 'O'); ellipse(g, 21, 15, 2.5, 2.2, 'n'); ellipse(g, 13, 26, 2.5, 2, 'n'); ellipse(g, 19, 27, 2, 1.6, 'O')
    tri(g, [(9, 16), (10, 11), (14, 14)], 'O'); put(g, 10, 13, 'P')
    eyes(g, (11, 18), 17, 'big'); face(g, 15, 20)
    # bow on right ear
    rect(g, 20, 10, 21, 11, 'f'); rect(g, 23, 10, 24, 11, 'f'); put(g, 22, 10, 'R'); put(g, 22, 11, 'R')
    ellipse(g, 13.5, 30, 1.8, 1, 'w'); ellipse(g, 18.5, 30, 1.8, 1, 'w')
    return outline(g)

def gray_stand():  # 5 gray tabby standing with tiny phone
    g = blank()
    for x, y in [(20, 28), (21, 27), (22, 26), (22, 25)]: put(g, x, y, 'u')
    ellipse(g, 16, 26, 4, 3.5, 'u')
    rect(g, 13, 28, 14, 30, 'u'); rect(g, 17, 28, 18, 30, 'u')
    ears(g, 16, 10, 5, 'u')
    ellipse(g, 16, 17, 7.5, 6, 'u')
    for x in (14, 16, 18): rect(g, x, 12, x, 13, 'r')
    put(g, 9, 17, 'r'); put(g, 23, 17, 'r')
    eyes(g, (12, 18), 16, 'big'); face(g, 16, 19)
    rect(g, 14, 23, 17, 27, 'B'); rect(g, 15, 24, 16, 26, 'S')
    ellipse(g, 13, 25, 1.3, 1.2, 'C'); ellipse(g, 19, 24, 1.3, 1.2, 'C')
    return outline(g)

def siamese():  # 6 siamese, blue eyes, sitting tall
    g = blank()
    for x, y in [(21, 29), (22, 28), (23, 27), (24, 26), (24, 25), (24, 24)]: put(g, x, y, 'm')
    ellipse(g, 16, 25.5, 5, 5, 'C')
    ears(g, 16, 9, 5, 'm', inner='m')
    ellipse(g, 16, 16, 7, 5.5, 'C')
    ellipse(g, 16, 18, 4, 2.8, 'm')
    eyes(g, (12, 18), 15, 'big', 'b')
    put(g, 16, 18, 'E'); put(g, 15, 19, 'E'); put(g, 17, 19, 'E')
    ellipse(g, 13.5, 30, 1.8, 1, 'm'); ellipse(g, 18.5, 30, 1.8, 1, 'm')
    return outline(g)

def scottish():  # 7 round folded-ear blue-gray
    g = blank()
    ellipse(g, 16, 26.5, 7, 4.5, 'v')
    ellipse(g, 16, 18, 9, 7, 'v')
    ears(g, 16, 11, 5, 'V', fold=True)
    eyes(g, (11, 19), 17, 'big'); face(g, 16, 21)
    ellipse(g, 16, 27, 3, 2.5, 'C')
    ellipse(g, 12, 30, 2, 1, 'C'); ellipse(g, 20, 30, 2, 1, 'C')
    return outline(g)

def black_ball():  # 8 tiny black ball, yellow eyes
    g = blank()
    ears(g, 16, 17, 4, 'k', inner='x')
    ellipse(g, 16, 25, 7, 6, 'k')
    eyes(g, (12, 18), 23, 'big', 'y')
    put(g, 16, 26, 'P')
    ellipse(g, 13, 30.5, 1.5, 0.8, 'k'); ellipse(g, 19, 30.5, 1.5, 0.8, 'k')
    for x, y in [(23, 28), (24, 27), (25, 26), (25, 25)]: put(g, x, y, 'k')
    return outline(g)

def lying():  # 9 mackerel tabby lying flat
    g = blank()
    ellipse(g, 19, 27, 9, 3.5, 'u')
    for x in (15, 18, 21, 24): rect(g, x, 24, x, 26, 'r')
    for x, y in [(27, 29), (28, 29), (29, 28), (30, 27)]: put(g, x, y, 'u')
    ears(g, 10, 16, 4, 'u')
    ellipse(g, 10, 23, 6.5, 5, 'u')
    for x in (9, 11): rect(g, x, 19, x, 20, 'r')
    eyes(g, (6, 12), 22, 'line'); face(g, 9, 25, cheeks=False)
    put(g, 5, 25, 'P'); put(g, 13, 25, 'P')
    ellipse(g, 6, 29.5, 2.5, 1, 'C'); ellipse(g, 13, 29.5, 2, 1, 'C')
    return outline(g)

def mini_glasses():  # 10 current cheese secretary, chibi mini
    g = blank()
    for x, y in [(21, 28), (22, 27), (23, 26), (23, 25)]: put(g, x, y, 'O')
    ellipse(g, 16, 26.5, 4.5, 3.5, 'O')
    rect(g, 14, 24, 17, 29, 'N'); rect(g, 15, 24, 16, 28, 'w')
    ears(g, 16, 12, 5, 'O')
    ellipse(g, 16, 19, 7.5, 5.5, 'O')
    for x in (14, 16, 18): put(g, x, 14, 'o')
    for ex in (11, 17):
        rect(g, ex, 17, ex + 3, 20, 'G'); rect(g, ex + 1, 18, ex + 2, 19, 'L'); put(g, ex + 1, 18, 'E'); put(g, ex + 1, 19, 'E')
    rect(g, 15, 18, 16, 18, 'G')
    put(g, 16, 21, 'P'); put(g, 15, 22, 'E'); put(g, 17, 22, 'E')
    ellipse(g, 13.5, 30, 1.6, 1, 'C'); ellipse(g, 18.5, 30, 1.6, 1, 'C')
    return outline(g)

CATS = [
    ('1 찹쌀떡 흰냥', mochi()), ('2 식빵 치즈냥', loaf()), ('3 아기 턱시도', tux_kitten()),
    ('4 리본 삼색이', calico()), ('5 폰 든 회색냥', gray_stand()), ('6 샴 꼬물이', siamese()),
    ('7 접힌귀 동글이', scottish()), ('8 까만 콩떡', black_ball()), ('9 누운 고등어', lying()),
    ('10 미니 안경 치즈', mini_glasses()),
]

if __name__ == '__main__':
    s = 7; cell = 32 * s
    font = ImageFont.truetype('/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc', 26)
    sheet = Image.new('RGBA', (5 * (cell + 24) + 24, 2 * (cell + 70) + 24), (236, 239, 246, 255))
    d = ImageDraw.Draw(sheet)
    for i, (name, g) in enumerate(CATS):
        cx, cy = 24 + (i % 5) * (cell + 24), 24 + (i // 5) * (cell + 70)
        d.rounded_rectangle([cx - 6, cy - 6, cx + cell + 6, cy + cell + 6], 18, fill=(255, 255, 255, 255))
        sheet.alpha_composite(gen.img(g, s), (cx, cy))
        d.text((cx + 4, cy + cell + 12), name, fill=(40, 40, 50, 255), font=font)
    sheet.save(sys.argv[1])
