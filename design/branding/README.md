# 品牌素材

图标是一笔画成的字母 G，末端为实心节点，底色为“晨曦”渐变；含义、用法与色值见 [docs/01-product-design.md §9.2、§9.3](../../docs/01-product-design.md)。

| 文件 | 内容 |
|---|---|
| `export-icons.py` | 图形与渐变参数的唯一来源，生成下面两个 SVG 与各平台的图标 |
| `gorc-icon.svg` | 带渐变底的图标 |
| `gorc-mark.svg` | 没有底色的单色图形 |

改图标时只改脚本里的参数，然后重新运行（需要 Pillow），会覆盖 Android、iOS、鸿蒙、桌面与 Web 的图标文件：

```bash
python3 design/branding/export-icons.py
```

应用内的图标由 `shared` 的 `GoRcLogo` 绘制，参数写在代码里，改动时要一起改。
