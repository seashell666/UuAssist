import os
from PIL import Image

SRC = r"C:\Users\Administrator\Doubao\chats\2026-11-26\new-chat\UU远程助手\UU远程助手-图标-白底1024.png"
RES = r"C:\windows软件编译\UuAssist\app\src\main\res"

SIZES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}

img = Image.open(SRC).convert("RGBA")
for density, size in SIZES.items():
    d = os.path.join(RES, f"mipmap-{density}")
    os.makedirs(d, exist_ok=True)
    icon = img.resize((size, size), Image.LANCZOS)
    icon.save(os.path.join(d, "ic_launcher.png"))
    icon.save(os.path.join(d, "ic_launcher_round.png"))
    print(density, size)
print("done")
