"""生成界面显示数字用的字体（docs/01 §9.6）：Geist 的基本拉丁字符子集，常规（400）与中等（500）两个字重，每个约 20 KB。

设备码、地址、延迟等数字在六端要长得一样，而各系统自带字体的数字宽度、字形都不同；中文仍用系统字体（Web 用
Noto Sans SC 子集，见 subset-noto-sans-sc.py）。等宽数字（tnum）烘焙进默认字形：不是每个平台的文字引擎都支持字体特性开关。

用法（需要 fonttools：python3 -m venv .venv && .venv/bin/pip install fonttools）：
    python3 tools/fonts/subset-geist.py <Geist[wght].ttf> shared/src/commonMain/composeResources/font
源字体取自 https://github.com/google/fonts/tree/main/ofl/geist（SIL OFL 1.1）。
"""
import os
import sys

from fontTools import subset
from fontTools.ttLib import TTFont
from fontTools.varLib import instancer

CHARACTERS = "".join(chr(code) for code in range(0x20, 0x7F)) + "×·•–—…"
WEIGHTS = {"regular": 400, "medium": 500}


def tabular_digits(font):
    """把 tnum 特性替换出的等宽数字直接映射给数字字符。"""
    gsub = font["GSUB"].table
    mapping = {}
    for record in gsub.FeatureList.FeatureRecord:
        if record.FeatureTag != "tnum":
            continue
        for index in record.Feature.LookupListIndex:
            for table in gsub.LookupList.Lookup[index].SubTable:
                mapping.update(getattr(getattr(table, "ExtSubTable", table), "mapping", {}))
    for table in font["cmap"].tables:
        for code in range(ord("0"), ord("9") + 1):
            if code in table.cmap:
                table.cmap[code] = mapping.get(table.cmap[code], table.cmap[code])


def main(source, target):
    for name, weight in WEIGHTS.items():
        font = instancer.instantiateVariableFont(TTFont(source), {"wght": weight})
        tabular_digits(font)
        options = subset.Options()
        options.layout_features = ["kern", "mark"]
        options.name_IDs = ["*"]
        options.notdef_outline = True
        subsetter = subset.Subsetter(options)
        subsetter.populate(text=CHARACTERS)
        subsetter.subset(font)
        advance = {font["hmtx"][font.getBestCmap()[ord(digit)]][0] for digit in "0123456789"}
        if len(advance) != 1:
            sys.exit(f"数字不等宽：{sorted(advance)}")
        path = os.path.join(target, f"geist_{name}.ttf")
        font.save(path)
        print(path, os.path.getsize(path))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
