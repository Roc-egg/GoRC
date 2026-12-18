"""生成 Web 端随应用打包的中文字体（docs/02 §3.6）。

Compose for Web 遇到自带字体里没有的字，会从 fonts.gstatic.com 按需下载 Noto 字体分片：国内可能连不上，也是一个
对外请求，而且个别字缺字形。所以 Web 端自带一份 Noto Sans SC 子集：GB2312 全部字符、常用标点与符号，以及界面文案
（字符串资源与 shared 里的 Kotlin 字符串）用到的每一个字符。只取常规字重（400），约 2.3 MB；中等字重的文字按常规
显示。

用法（需要 fonttools：python3 -m venv .venv && .venv/bin/pip install fonttools）：
    python3 tools/fonts/subset-noto-sans-sc.py <NotoSansSC[wght].ttf> shared/src/wasmJsMain/composeResources/font/noto_sans_sc_regular.ttf
源字体取自 https://github.com/google/fonts/tree/main/ofl/notosanssc（SIL OFL 1.1）。界面文案改动后重新生成，
脚本会列出字体里没有的界面字符。
"""
import glob
import os
import re
import sys

from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

REPO = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def ui_characters():
    """界面文案用到的字符：字符串资源全文，以及 shared 的 Kotlin 源码里的字符串字面量。"""
    found = set()
    paths = glob.glob(os.path.join(REPO, 'shared/src/**/composeResources/values*/*.xml'), recursive=True)
    paths += glob.glob(os.path.join(REPO, 'shared/src/commonMain/kotlin/**/*.kt'), recursive=True)
    for path in paths:
        with open(path, encoding='utf-8') as source:
            text = source.read()
        if path.endswith('.kt'):
            text = ''.join(re.findall(r'"([^"\\]*(?:\\.[^"\\]*)*)"', text))
        found.update(ch for ch in text if ord(ch) >= 0x20)
    return found


def main():
    source, target = sys.argv[1], sys.argv[2]
    chars = set()
    for high in range(0xA1, 0xF8):
        for low in range(0xA1, 0xFF):
            try:
                chars.add(bytes([high, low]).decode('gb2312'))
            except UnicodeDecodeError:
                pass
    # ASCII、拉丁补充、通用标点、箭头、数学符号、技术符号（⌘ 等）、几何图形、中文标点、全角字符。
    for start, end in [(0x20, 0x7E), (0xA0, 0xFF), (0x2000, 0x206F), (0x2190, 0x21FF), (0x2200, 0x22FF),
                       (0x2300, 0x23FF), (0x25A0, 0x25FF), (0x3000, 0x303F), (0xFF00, 0xFFEF)]:
        chars.update(chr(code) for code in range(start, end + 1))
    ui = ui_characters()
    chars |= ui

    font = instancer.instantiateVariableFont(TTFont(source), {'wght': 400}, updateFontNames=True)
    cmap = font.getBestCmap()
    missing = sorted(ch for ch in ui if ord(ch) not in cmap and not ch.isspace())
    if missing:
        print('字体里没有的界面字符（Web 上会走 Compose 的在线回退）：', ''.join(missing))

    options = subset.Options()
    options.layout_features = ['kern', 'liga', 'locl', 'vert', 'vrt2', 'halt', 'palt']
    options.hinting = False
    # 保留 name 表全部条目：版权与 OFL 许可声明随字体分发（OFL 第 2 条）。
    options.name_IDs = ['*']
    options.notdef_outline = True
    subsetter = subset.Subsetter(options=options)
    subsetter.populate(unicodes=sorted(ord(ch) for ch in chars if ord(ch) in cmap))
    subsetter.subset(font)
    font.save(target)
    print(f'{target}：{os.path.getsize(target) // 1024} KiB')


if __name__ == '__main__':
    main()
