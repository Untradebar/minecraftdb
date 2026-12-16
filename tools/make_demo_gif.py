"""Builds docs/images/demo.gif: curl PUT -> barrel -> book -> dashboard, about 10 s."""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

root = Path(__file__).resolve().parent.parent
img = root / "docs" / "images"
W, H = 720, 405
frames, durations = [], []
mono = ImageFont.truetype("consola.ttf", 19)
cap = ImageFont.truetype("consolab.ttf", 22)

def fit(name):
    im = Image.open(img / name).convert("RGB")
    s = max(W / im.width, H / im.height)
    im = im.resize((round(im.width * s), round(im.height * s)), Image.LANCZOS)
    x, y = (im.width - W) // 2, (im.height - H) // 2
    return im.crop((x, y, x + W, y + H))

def caption(im, text):
    im = im.copy(); d = ImageDraw.Draw(im, "RGBA")
    w = d.textlength(text, font=cap)
    d.rectangle((0, H - 46, W, H), fill=(0, 0, 0, 175))
    d.text(((W - w) / 2 + 2, H - 37), text, font=cap, fill=(0, 0, 0))
    d.text(((W - w) / 2, H - 39), text, font=cap, fill=(255, 214, 92))
    return im

def add(im, ms):
    frames.append(im); durations.append(ms)

def fade(a, b, steps=4, ms=50):
    for i in range(1, steps + 1):
        add(Image.blend(a, b, i / (steps + 1)), ms)

# 1) terminal: typing the request
cmd = ['$ curl -X PUT \\',
       '    localhost:8765/api/v1/tables/players/records/steve \\',
       '    -H "Authorization: Bearer $KEY" -d \'{"value":"64 diamonds"}\'']
resp = ['{"key":"steve","value":"64 diamonds","version":1}', '', '# ...where did it go?']
def term(lines):
    im = Image.new("RGB", (W, H), (18, 18, 22)); d = ImageDraw.Draw(im)
    d.rectangle((0, 0, W, 28), fill=(40, 40, 48))
    for i, c in enumerate([(237, 106, 94), (245, 191, 79), (98, 197, 84)]):
        d.ellipse((12 + i * 22, 8, 24 + i * 22, 20), fill=c)
    for i, (t, col) in enumerate(lines):
        d.text((18, 50 + i * 30), t, font=mono, fill=col)
    return im
typed = ""
full = "\n".join(cmd)
for n in range(0, len(full) + 1, 6):
    part = full[:n].split("\n")
    add(term([(l, (220, 220, 220)) for l in part]), 40)
done = [(l, (220, 220, 220)) for l in cmd]
add(term(done + [("", 0), (resp[0], (120, 220, 120))]), 900)
last = term(done + [("", 0), (resp[0], (120, 220, 120)), ("", 0), (resp[2], (140, 140, 160))])
add(last, 1100)

# 2) in-game story
story = [("library-hall.jpg", "every table is a room in a void library", 1500),
         ("barrel-books.jpg", "every row is a written book in a barrel", 1500),
         ("book-formatted.jpg", "your JSON, on real book pages", 1500),
         ("demo-viewer.jpg", "try the live demo in your browser", 1800)]
prev = last
for name, text, ms in story:
    raw = fit(name)
    fade(prev, raw)
    cur = caption(raw, text)
    add(cur, ms)
    prev = raw

pal = [f.quantize(colors=128, method=Image.Quantize.MEDIANCUT, dither=Image.Dither.NONE) for f in frames]
out = img / "demo.gif"
pal[0].save(out, save_all=True, append_images=pal[1:], duration=durations, loop=0, optimize=True, disposal=1)
print(out, round(out.stat().st_size / 1e6, 2), "MB", round(sum(durations) / 1000, 1), "s", len(frames), "frames")
