# 官方基础规范摘录 · 2026-12-27

每项链接指向实际核对的页面。数列为布局起点或间距值，除注明外使用 px。六组所查页面均未确立全局圆角硬限制。字号示例不是全局上限。未列出的值须另查官方页面。

- Apple [布局](https://developer.apple.com/design/human-interface-guidelines/layout) · [排版](https://developer.apple.com/design/human-interface-guidelines/typography)。按安全区、布局边距及横纵 compact/regular 适配，相关内容对齐，留出系统控件空间。无跨平台统一基数、间距表、列数或 Web 断点。动态字体区分层级，iOS/iPadOS 推荐默认 17pt、最小 11pt。
- Google M3 [间距](https://m3.material.io/styles/spacing/tokens) · [栅格](https://m3.material.io/foundations/layout/grids-spacing/grids) · [分组](https://m3.material.io/foundations/layout/grids-spacing/spacing) · [断点](https://m3.material.io/foundations/layout/breakpoints/overview) · [字号](https://m3.material.io/styles/typography/type-scale-tokens)。8dp 基数，0/2/4/6/8/10/12/14/16/20/24/32/36/40/48/56/64/72dp。600/840/1200/1600dp 分五档，列数随可用空间变化。相近项收紧，重点增白，按文字角色选字号。
- Microsoft Fluent 2 [布局](https://fluent2.microsoft.design/layout) · [排版](https://fluent2.microsoft.design/typography)。4 基数，0/2/4/6/8/10/12/16/20/24/28/32/36/40/48/52/56。320/480/640/1024/1366/1920。列、沟槽、外边距组织区域，沟槽取基数倍数。Body 1 为 14/20，结合字重和间隔区分主次。
- IBM Carbon [间距](https://carbondesignsystem.com/elements/spacing/overview/) · [栅格](https://carbondesignsystem.com/elements/2x-grid/overview/) · [排版](https://carbondesignsystem.com/elements/typography/type-sets/)。8 微单元，2/4/8/12/16/24/32/40/48/64/80/96/160。320/672/1056/1312/1584 对应 4/8/16/16/16 列。文字沿内边缘对齐，重点留白，生产型正文基准 14，展示型 16。
- Atlassian [间距](https://atlassian.design/foundations/spacing/) · [栅格](https://atlassian.design/foundations/grid/) · [排版](https://atlassian.design/foundations/typography/)。8 基数，非负 0/2/4/6/8/12/16/20/24/32/40/48/64/80。320/480/768/1024/1440/1768 对应 2/6/6/12/12/12 列。小控件紧凑、区域间放宽，标题、正文、代码使用各自 rem 样式。
- Ant Design [布局](https://ant.design/docs/spec/layout) · [栅格断点](https://ant.design/components/grid/) · [字体](https://ant.design/docs/spec/font)。8 基数，24 列，推荐沟槽 16+8n，未列完整间距表。576/768/992/1200/1600/1920（末档自 6.3.0）。按分栏与沟槽分组，正文建议 14/22，克制使用字重。
